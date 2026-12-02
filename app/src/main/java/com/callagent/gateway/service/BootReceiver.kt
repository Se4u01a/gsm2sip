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
 * Auto-starts the gateway service on device boot or package update.
 *
 * Uses [goAsync] so all file I/O (migration + INI parsing), bounded root permission/dialer
 * setup, and root `am start` run off the main thread while keeping the process alive until
 * finished, without holding a 90-second detached thread inside the receiver.
 *
 * Honours `[sip].autoconnect = false`, and otherwise launches the minimal service
 * `.MainActivity` via root `am start` so Android 12+/15 grants
 * `PROCESS_CAPABILITY_FOREGROUND_MICROPHONE` (even when waiting for a valid INI).
 */
class BootReceiver : BroadcastReceiver() {

  override fun onReceive(context: Context, intent: Intent) {
    val action = intent.action
    if (action != Intent.ACTION_BOOT_COMPLETED &&
      action != Intent.ACTION_MY_PACKAGE_REPLACED
    ) {
      return
    }

    val appCtx = context.applicationContext ?: context
    val pendingResult = goAsync()
    workerLauncher {
      try {
        handleBootOrUpdate(appCtx, action)
      } catch (e: Exception) {
        Log.w(TAG, "BootReceiver background handling failed: ${e.message}")
      } finally {
        pendingResult?.finish()
      }
    }
  }

  private fun handleBootOrUpdate(appCtx: Context, action: String) {
    GatewayLog.init(appCtx)
    GatewayLog.i(TAG, "Boot/update received ($action), checking config...")

    val cfgMgr = GatewayConfigManager(appCtx)
    cfgMgr.ensureMigratedOnce()
    val autoconnectDisabled = isAutoconnectDisabled(cfgMgr)

    // Quick bounded one-shot permission & default-dialer setup. GatewayService.startGateway()
    // and magisk/service.sh also enforce both (with retries on cold boot), so keep this fast
    // enough to stay well within BroadcastReceiver.goAsync() limits.
    earlyPermissionSetupOnce(appCtx)

    if (autoconnectDisabled) {
      GatewayLog.i(TAG, "autoconnect=false in gateway.ini, skipping boot start")
      return
    }

    GatewayLog.i(TAG, "Launching headless service Activity via root for INI-managed gateway")
    startViaActivityForIni(appCtx)
  }

  private fun isAutoconnectDisabled(cfgMgr: GatewayConfigManager): Boolean {
    if (!cfgMgr.configFile.isFile) return false
    val parsed = runCatching {
      GatewayIniValidator.parseAndValidate(cfgMgr.configFile.readText(Charsets.UTF_8))
    }.getOrNull()
    return parsed is GatewayIniValidator.Result.Valid && !parsed.config.sip.autoconnect
  }

  private fun startViaActivityForIni(context: Context) {
    val launched = try {
      rootExec(
        "am start -n ${context.packageName}/.MainActivity --ez ${GatewayService.EXTRA_BOOT_LAUNCH} true",
        LAUNCH_TIMEOUT_MS
      ) == 0
    } catch (e: Exception) {
      GatewayLog.w(TAG, "Root activity launch failed: ${e.message}")
      false
    }
    if (launched) {
      GatewayLog.i(TAG, "Service MainActivity launched via root — it will start GatewayService")
    } else {
      GatewayLog.w(TAG, "Could not launch service Activity; starting GatewayService directly")
      fallbackServiceStarter(context)
    }
  }

  private fun earlyPermissionSetupOnce(appCtx: Context) {
    try {
      val pkg = appCtx.packageName
      val uidFlag = if (Build.VERSION.SDK_INT >= 29) "--uid " else ""
      val autoRevoke = if (Build.VERSION.SDK_INT >= 30) {
        "appops set $pkg AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore 2>&1; "
      } else {
        ""
      }
      val t0 = System.currentTimeMillis()
      val result = rootExecForOutput(
        "killall com.google.android.permissioncontroller 2>/dev/null; " +
          "killall com.android.permissioncontroller 2>/dev/null; " +
          "pm grant $pkg android.permission.RECORD_AUDIO 2>&1; " +
          autoRevoke +
          "appops set ${uidFlag}$pkg RECORD_AUDIO allow 2>&1; " +
          "appops set $pkg RECORD_AUDIO allow 2>&1; " +
          "appops get ${uidFlag}$pkg RECORD_AUDIO 2>&1",
        PERM_SETUP_TIMEOUT_MS
      )
      val elapsed = System.currentTimeMillis() - t0
      val allowed = result.contains("allow", ignoreCase = true)
      Log.i(TAG, "Early RECORD_AUDIO: [$result] ok=$allowed (${elapsed}ms)")

      if (!allowed && result.isNotBlank() && !result.contains("Can't find service", ignoreCase = true)) {
        val fb = rootExecForOutput(
          "cmd appops set ${uidFlag}$pkg RECORD_AUDIO allow 2>&1; " +
            "cmd appops set $pkg RECORD_AUDIO allow 2>&1; " +
            "cmd appops get ${uidFlag}$pkg RECORD_AUDIO 2>&1",
          PERM_SETUP_TIMEOUT_MS
        )
        Log.w(TAG, "Early RECORD_AUDIO fallback: [$fb]")
      }

      val tm = appCtx.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
      if (tm != null) {
        when (val outcome = DefaultDialerHelper.ensureDefaultDialer(
          packageName = pkg,
          sdkInt = Build.VERSION.SDK_INT,
          currentHolder = { tm.defaultDialerPackage },
          execRoot = { cmd -> rootExecForOutput(cmd, DIALER_SETUP_TIMEOUT_MS) },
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
  }

  companion object {
    private const val TAG = "BootReceiver"
    private const val PERM_SETUP_TIMEOUT_MS = 3_000L
    private const val DIALER_SETUP_TIMEOUT_MS = 4_000L
    private const val LAUNCH_TIMEOUT_MS = 5_000L

    @Volatile
    internal var rootExec: (cmd: String, timeoutMs: Long) -> Int = { cmd, timeoutMs ->
      RootShell.exec(cmd, timeoutMs)
    }

    @Volatile
    internal var rootExecForOutput: (cmd: String, timeoutMs: Long) -> String = { cmd, timeoutMs ->
      RootShell.init()
      RootShell.execForOutput(cmd, timeoutMs)
    }

    @Volatile
    internal var fallbackServiceStarter: (Context) -> Unit = { ctx ->
      GatewayService.startFromConfig(ctx, bootLaunch = true)
    }

    @Volatile
    internal var workerLauncher: (Runnable) -> Unit = { task ->
      Thread(task, "boot-receiver").start()
    }

    internal fun resetForTesting() {
      rootExec = { cmd, timeoutMs -> RootShell.exec(cmd, timeoutMs) }
      rootExecForOutput = { cmd, timeoutMs ->
        RootShell.init()
        RootShell.execForOutput(cmd, timeoutMs)
      }
      fallbackServiceStarter = { ctx -> GatewayService.startFromConfig(ctx, bootLaunch = true) }
      workerLauncher = { task -> Thread(task, "boot-receiver").start() }
    }
  }
}
