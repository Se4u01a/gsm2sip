package com.callagent.gateway.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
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
 * Also pre-grants RECORD_AUDIO permission at the earliest possible moment
 * (before GatewayService starts) so the permission is settled by the time
 * the first call arrives.
 */
class BootReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    if (intent.action == Intent.ACTION_BOOT_COMPLETED ||
      intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
    ) {
      GatewayLog.init(context)
      GatewayLog.i(TAG, "Boot/update received (${intent.action}), checking config...")

      // Pre-grant RECORD_AUDIO at earliest boot moment.
      // GatewayService.startGateway() also grants it, but doing it
      // here gives extra lead time on cold boot before any call arrives.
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
   * Grant RECORD_AUDIO as early as possible on boot.  Uses a background
   * thread since RootShell.exec() blocks (Magisk su takes 4+ seconds on
   * first cold-boot invocation).  BroadcastReceiver.onReceive() must
   * return quickly to avoid ANR.
   */
  private fun earlyPermissionSetup(context: Context) {
    Thread({
      try {
        RootShell.init()
        val pkg = context.packageName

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
      } catch (e: Exception) {
        Log.w(TAG, "Early permission setup failed: ${e.message}")
      }
    }, "boot-perms").start()
  }

  companion object {
    private const val TAG = "BootReceiver"
  }
}
