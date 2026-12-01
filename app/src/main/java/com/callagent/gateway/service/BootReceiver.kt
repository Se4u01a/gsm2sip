package com.callagent.gateway.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.telecom.TelecomManager
import android.util.Log
import com.callagent.gateway.RootShell
import com.callagent.gateway.config.GatewayIniValidator

/**
 * Auto-starts the gateway service on device boot.
 *
 * In `pjsip` flavor (INI-driven), ensures one-time migration from SharedPreferences,
 * honours `[sip].autoconnect = false`, and otherwise launches the minimal service
 * `.MainActivity` via root `am start` so Android 12+/15 grants
 * `PROCESS_CAPABILITY_FOREGROUND_MICROPHONE` (even when waiting for a valid INI).
 *
 * Also pre-grants RECORD_AUDIO and self-heals the default-dialer role at the earliest
 * possible moment (on boot and on package update) so Telecom binds GsmCallService even
 * before `gateway.ini` is configured.
 */
class BootReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    if (intent.action == Intent.ACTION_BOOT_COMPLETED ||
      intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
    ) {
      GatewayLog.init(context)
      GatewayLog.i(TAG, "Boot/update received (${intent.action}), checking config...")

      // Pre-grant RECORD_AUDIO and default-dialer role at earliest boot/update moment.
      // GatewayService.startGateway() also ensures both, but doing it here covers
      // fresh installs/updates and cold boots even while waiting for gateway.ini.
      earlyPermissionSetup(context)

      val cfgMgr = GatewayConfigManager(context)
      cfgMgr.ensureMigratedOnce()
      if (cfgMgr.configFile.isFile) {
        val parsed = runCatching {
          GatewayIniValidator.parseAndValidate(cfgMgr.configFile.readText(Charsets.UTF_8))
        }.getOrNull()
        if (parsed is GatewayIniValidator.Result.Valid && !parsed.config.sip.autoconnect) {
          GatewayLog.i(TAG, "autoconnect=false in gateway.ini, skipping boot start")
          return
        }
      }
      GatewayLog.i(TAG, "Launching headless service Activity via root for INI-managed gateway")
      startViaActivityForIni(context)
    }
  }

  private fun startViaActivityForIni(context: Context) {
    Thread({
      val launched = try {
        RootShell.exec(
          "am start -n ${context.packageName}/.MainActivity --ez ${GatewayService.EXTRA_BOOT_LAUNCH} true",
          timeoutMs = 10_000
        ) == 0
      } catch (e: Exception) {
        GatewayLog.w(TAG, "Root activity launch failed: ${e.message}")
        false
      }
      if (launched) {
        GatewayLog.i(TAG, "Service MainActivity launched via root — it will start GatewayService")
      } else {
        GatewayLog.w(TAG, "Could not launch service Activity; starting GatewayService directly")
        GatewayService.startFromConfig(context, bootLaunch = true)
      }
    }, "boot-launch").start()
  }


  /**
   * Grant RECORD_AUDIO and ensure default-dialer role as early as possible on boot/update.
   * Uses a background thread since RootShell.exec() blocks (Magisk su takes 4+ seconds on
   * first cold-boot invocation). BroadcastReceiver.onReceive() must return quickly to avoid ANR.
   */
  private fun earlyPermissionSetup(context: Context) {
    val appCtx = context.applicationContext ?: context
    Thread({
      try {
        RootShell.init()
        val pkg = appCtx.packageName

        val maxWaitMs = 90_000L
        val pollMs = 3_000L
        val waitStart = System.currentTimeMillis()
        val uidFlag = if (Build.VERSION.SDK_INT >= 29) "--uid " else ""
        while (System.currentTimeMillis() - waitStart < maxWaitMs) {
          val probe = RootShell.execForOutput(
            "appops get ${uidFlag}$pkg RECORD_AUDIO 2>&1"
          )
          if (!probe.contains("Can't find service", ignoreCase = true)) {
            Log.i(TAG, "appops service ready after ${System.currentTimeMillis() - waitStart}ms")
            break
          }
          Log.d(TAG, "appops service not ready (${(System.currentTimeMillis() - waitStart) / 1000}s)")
          Thread.sleep(pollMs)
        }

        val t0 = System.currentTimeMillis()
        val autoRevoke = if (Build.VERSION.SDK_INT >= 30)
          "appops set $pkg AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore 2>&1; " else ""
        val result = RootShell.execForOutput(
          "killall com.google.android.permissioncontroller 2>/dev/null; " +
            "killall com.android.permissioncontroller 2>/dev/null; " +
            "pm grant $pkg android.permission.RECORD_AUDIO 2>&1; " +
            autoRevoke +
            "appops set ${uidFlag}$pkg RECORD_AUDIO allow 2>&1; " +
            "appops set $pkg RECORD_AUDIO allow 2>&1; " +
            "killall com.google.android.permissioncontroller 2>/dev/null; " +
            "killall com.android.permissioncontroller 2>/dev/null; " +
            "appops get ${uidFlag}$pkg RECORD_AUDIO 2>&1"
        )
        val elapsed = System.currentTimeMillis() - t0
        val allowed = result.contains("allow", ignoreCase = true)
        Log.i(TAG, "Early RECORD_AUDIO: [$result] ok=$allowed (${elapsed}ms)")

        if (!allowed) {
          val fb = RootShell.execForOutput(
            "cmd appops set ${uidFlag}$pkg RECORD_AUDIO allow 2>&1; " +
              "cmd appops set $pkg RECORD_AUDIO allow 2>&1; " +
              "cmd appops get ${uidFlag}$pkg RECORD_AUDIO 2>&1"
          )
          Log.w(TAG, "Early RECORD_AUDIO fallback: [$fb]")
        } else {
          Log.d(TAG, "Early RECORD_AUDIO verified: allow")
        }

        val tm = appCtx.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
        if (tm != null) {
          when (val outcome = DefaultDialerHelper.ensureDefaultDialer(
            packageName = pkg,
            sdkInt = Build.VERSION.SDK_INT,
            currentHolder = { tm.defaultDialerPackage },
            execRoot = { cmd -> RootShell.execForOutput(cmd, 15_000L) },
            log = { msg -> GatewayLog.i(TAG, msg) }
          )) {
            is DefaultDialerHelper.Outcome.AlreadyHeld ->
              GatewayLog.d(TAG, "Early default dialer: already held")

            is DefaultDialerHelper.Outcome.SelfHealed ->
              GatewayLog.i(TAG, "Early default dialer: self-healed via root")

            is DefaultDialerHelper.Outcome.Failed ->
              GatewayLog.w(TAG, "Early default dialer: still ${outcome.currentHolder ?: "none"}")
          }
        }
      } catch (e: Exception) {
        Log.w(TAG, "Early permission setup failed: ${e.message}")
      }
    }, "boot-perms").start()
  }

  companion object {
    private const val TAG = "BootReceiver"
  }
}
