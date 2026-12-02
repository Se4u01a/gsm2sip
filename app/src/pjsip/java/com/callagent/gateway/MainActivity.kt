package com.callagent.gateway

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.telecom.TelecomManager
import android.util.TypedValue
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.callagent.gateway.service.DefaultDialerHelper
import com.callagent.gateway.service.GatewayConfigManager
import com.callagent.gateway.service.GatewayLog
import com.callagent.gateway.service.GatewayService
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Minimal headless / read-only service Activity for `pjsip` flavor (TZ §4.4).
 *
 * Kept strictly for two Android platform requirements:
 *  1. `BOOT_COMPLETED` -> root `am start -n com.callagent.gateway/.MainActivity` starts
 *     [GatewayService] while the process is TOP, granting
 *     `PROCESS_CAPABILITY_FOREGROUND_MICROPHONE` for `targetSdk = 34` on Android 12+/15.
 *  2. Default Dialer (`ROLE_DIALER`) eligibility requires an Activity handling `ACTION_DIAL`.
 *
 * Contains NO regular GUI: no manual dialer, no USSD, no mute, no Snoop, no call history,
 * and no interactive settings editor. All configuration is managed exclusively via
 * `/data/user/0/com.callagent.gateway/files/config/gateway.ini`.
 */
class MainActivity : Activity() {

  private lateinit var tvHeader: TextView
  private lateinit var tvStatus: TextView
  private lateinit var tvConfig: TextView
  private lateinit var tvPaths: TextView

  private var receiverRegistered: Boolean = false
  private var bootLaunchBackgrounding: Boolean = false
  private var pendingDialerCheckAfterPerms: Boolean = false
  private var dialerPromptLaunched: Boolean = false
  private var dialerPromptInFlight: Boolean = false
  private var dialerFallbackDialog: AlertDialog? = null
  private val dialerAutoAttemptRunning = AtomicBoolean(false)

  private var lastBridgeState: String = "STARTING"
  private var lastInfo: String = "Querying GatewayService..."
  private var lastRegistered: Boolean = false
  private var lastConfigState: String = "LOADING"
  private var lastConfigError: String = ""
  private var lastConfigPath: String = ""
  private var lastLogsDir: String = ""
  private var lastStackName: String = "pjsip-2.18"

  private val statusReceiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
      if (intent?.action != GatewayService.STATUS_ACTION) return
      renderStatus(
        bridgeState = intent.getStringExtra("state") ?: "UNKNOWN",
        info = intent.getStringExtra("info") ?: "",
        registered = intent.getBooleanExtra("registered", false),
        configState = intent.getStringExtra("config_state") ?: "UNKNOWN",
        configError = intent.getStringExtra("config_error") ?: "",
        configPath = intent.getStringExtra("config_path")
          ?: GatewayConfigManager.defaultConfigPath(this@MainActivity),
        logsDir = intent.getStringExtra("logs_dir").orEmpty().ifEmpty { GatewayLog.logsDirPath },
        stackName = intent.getStringExtra("stack_name") ?: "pjsip-2.18"
      )
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    GatewayLog.init(this)
    buildReadOnlyView()

    val bootLaunch = intent?.getBooleanExtra(GatewayService.EXTRA_BOOT_LAUNCH, false) == true

    // Start foreground service immediately while Activity is TOP so Android grants
    // PROCESS_CAPABILITY_FOREGROUND_MICROPHONE for the lifetime of GatewayService.
    GatewayService.startFromConfig(this, bootLaunch = bootLaunch)

    if (bootLaunch) {
      bootLaunchBackgrounding = true
      GatewayLog.i(TAG, "Boot launch completed; moving service Activity to background")
      moveTaskToBack(true)
      return
    }

    // Never stack two system permission/role dialogs in one onCreate() transaction:
    // on Android 12-15 the ROLE_DIALER prompt gets dropped when launched simultaneously
    // with requestPermissions(). If permissions are missing, prompt for default dialer
    // right after onRequestPermissionsResult().
    if (requestEssentialPermissionsIfMissing()) {
      pendingDialerCheckAfterPerms = true
    } else {
      ensureOrPromptDefaultDialer(forcePrompt = false)
    }
  }

  override fun onNewIntent(intent: Intent?) {
    super.onNewIntent(intent)
    if (intent != null) setIntent(intent)
    val bootLaunch = intent?.getBooleanExtra(GatewayService.EXTRA_BOOT_LAUNCH, false) == true
    if (bootLaunch) {
      bootLaunchBackgrounding = true
      GatewayService.startFromConfig(this, bootLaunch = true)
      moveTaskToBack(true)
      return
    }
    bootLaunchBackgrounding = false
    if (!isDefaultDialer()) {
      dialerPromptLaunched = false
      if (!pendingDialerCheckAfterPerms) {
        ensureOrPromptDefaultDialer(forcePrompt = false)
      }
    }
  }

  @SuppressLint("UnspecifiedRegisterReceiverFlag")
  override fun onResume() {
    super.onResume()
    if (!receiverRegistered) {
      val filter = IntentFilter(GatewayService.STATUS_ACTION)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        registerReceiver(statusReceiver, filter, RECEIVER_NOT_EXPORTED)
      } else {
        registerReceiver(statusReceiver, filter)
      }
      receiverRegistered = true
    }
    refreshStatusText()
    runCatching {
      startService(Intent(this, GatewayService::class.java).apply {
        action = GatewayService.ACTION_STATUS
      })
    }

    // Covers returning interactively to an Activity that was originally created via
    // boot_launch=true (which exited onCreate() early) or reopened from Recents.
    if (!bootLaunchBackgrounding && !pendingDialerCheckAfterPerms && !dialerPromptLaunched && !dialerPromptInFlight) {
      if (isDefaultDialer()) {
        dismissDefaultDialerFallbackDialog()
      } else {
        ensureOrPromptDefaultDialer(forcePrompt = false)
      }
    }
  }

  override fun onPause() {
    if (receiverRegistered) {
      runCatching { unregisterReceiver(statusReceiver) }
      receiverRegistered = false
    }
    super.onPause()
  }

  override fun onStop() {
    bootLaunchBackgrounding = false
    // When the user leaves the Activity without granting default dialer and later
    // reopens it, re-check and prompt again.
    if (!dialerPromptInFlight && dialerFallbackDialog?.isShowing != true) {
      dialerPromptLaunched = false
    }
    super.onStop()
  }

  override fun onDestroy() {
    dismissDefaultDialerFallbackDialog()
    super.onDestroy()
  }

  override fun onRequestPermissionsResult(
    requestCode: Int,
    permissions: Array<out String>,
    grantResults: IntArray
  ) {
    super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    if (requestCode == REQ_PERMS && pendingDialerCheckAfterPerms) {
      pendingDialerCheckAfterPerms = false
      ensureOrPromptDefaultDialer(forcePrompt = false)
    }
  }

  @Deprecated("Uses Activity.onActivityResult to stay free of AndroidX AppCompat overhead")
  @Suppress("DEPRECATION")
  override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
    super.onActivityResult(requestCode, resultCode, data)
    if (requestCode == REQ_DEFAULT_DIALER) {
      dialerPromptInFlight = false
      val held = isDefaultDialer()
      GatewayLog.i(
        TAG,
        "Default dialer prompt finished: resultCode=$resultCode, held=$held, current=${currentDefaultDialerPackage() ?: "none"}"
      )
      refreshStatusText()
      if (held) {
        dismissDefaultDialerFallbackDialog()
      } else if (!isFinishing && !isDestroyed) {
        // On Android 10-15 with PermissionController disabled/hidden by Magisk, system
        // RoleManager / ChangeDefaultDialerDialog intents can silently return RESULT_CANCELED
        // without showing any UI. Always surface a visible dialog so the user sees the requirement.
        showDefaultDialerFallbackDialog()
      }
    }
  }

  private fun buildReadOnlyView() {
    val pad = dp(20)
    val root = ScrollView(this).apply {
      setBackgroundColor(Color.parseColor("#0F172A"))
      isFillViewport = true
    }
    val container = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(pad, pad, pad, pad)
    }

    tvHeader = TextView(this).apply {
      text = "gsm2sip Headless Gateway\nv${BuildConfig.VERSION_NAME} (${BuildConfig.SIP_STACK})"
      setTextColor(Color.parseColor("#F8FAFC"))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
      typeface = Typeface.DEFAULT_BOLD
      setPadding(0, 0, 0, dp(16))
    }

    tvStatus = TextView(this).apply {
      setTextColor(Color.parseColor("#E2E8F0"))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
      typeface = Typeface.MONOSPACE
      setPadding(0, 0, 0, dp(12))
      setOnClickListener {
        if (!isDefaultDialer()) {
          ensureOrPromptDefaultDialer(forcePrompt = true)
        }
      }
    }

    tvConfig = TextView(this).apply {
      setTextColor(Color.parseColor("#CBD5E1"))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
      typeface = Typeface.MONOSPACE
      setPadding(0, 0, 0, dp(12))
    }

    tvPaths = TextView(this).apply {
      setTextColor(Color.parseColor("#94A3B8"))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
      typeface = Typeface.MONOSPACE
    }

    container.addView(tvHeader)
    container.addView(tvStatus)
    container.addView(tvConfig)
    container.addView(tvPaths)
    root.addView(container)
    setContentView(root)

    renderStatus(
      bridgeState = "STARTING",
      info = "Querying GatewayService...",
      registered = false,
      configState = "LOADING",
      configError = "",
      configPath = GatewayConfigManager.defaultConfigPath(this),
      logsDir = GatewayLog.logsDirPath,
      stackName = "pjsip-2.18"
    )
  }

  private fun renderStatus(
    bridgeState: String,
    info: String,
    registered: Boolean,
    configState: String,
    configError: String,
    configPath: String,
    logsDir: String,
    stackName: String
  ) {
    lastBridgeState = bridgeState
    lastInfo = info
    lastRegistered = registered
    lastConfigState = configState
    lastConfigError = configError
    lastConfigPath = configPath
    lastLogsDir = logsDir
    lastStackName = stackName
    refreshStatusText()
  }

  private fun refreshStatusText() {
    if (!::tvStatus.isInitialized) return
    val regLabel = if (lastRegistered) "REGISTERED" else "NOT REGISTERED"
    val holder = currentDefaultDialerPackage()
    val dialerLabel = if (holder == packageName) {
      "YES"
    } else {
      "NO (current: ${holder ?: "none"} — tap to set)"
    }
    tvStatus.text = buildString {
      append("Stack:        ").append(lastStackName).append('\n')
      append("Bridge state: ").append(lastBridgeState).append('\n')
      append("SIP status:   ").append(regLabel).append('\n')
      append("Default dialer: ").append(dialerLabel)
      if (lastInfo.isNotBlank()) {
        append('\n').append("Detail:       ").append(lastInfo)
      }
    }
    tvConfig.text = buildString {
      append("Config state: ").append(lastConfigState)
      if (lastConfigError.isNotBlank()) {
        append("\nConfig error: ").append(lastConfigError)
      }
    }
    tvPaths.text = buildString {
      append("INI file (0600):\n  ").append(lastConfigPath).append("\n\n")
      append("Rotating logs (0600):\n  ").append(lastLogsDir.ifBlank { "<init>" }).append("\n\n")
      append("Read-only service Activity (headless mode).\n")
      append("Edit gateway.ini via tools/push-config.sh for atomic reload.")
    }
  }

  private fun requestEssentialPermissionsIfMissing(): Boolean {
    val perms = mutableListOf(
      Manifest.permission.RECORD_AUDIO,
      Manifest.permission.READ_PHONE_STATE,
      Manifest.permission.CALL_PHONE,
      Manifest.permission.ANSWER_PHONE_CALLS,
      Manifest.permission.READ_CALL_LOG
    )
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      perms += Manifest.permission.READ_PHONE_NUMBERS
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      perms += Manifest.permission.POST_NOTIFICATIONS
    }
    val missing = perms.filter {
      checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
    }
    if (missing.isNotEmpty()) {
      return runCatching {
        requestPermissions(missing.toTypedArray(), REQ_PERMS)
        true
      }.getOrDefault(false)
    }
    return false
  }

  private fun currentDefaultDialerPackage(): String? =
    runCatching {
      (getSystemService(Context.TELECOM_SERVICE) as? TelecomManager)?.defaultDialerPackage
    }.getOrNull()

  private fun isDefaultDialer(): Boolean = currentDefaultDialerPackage() == packageName

  /**
   * Ensures the gateway holds the default-dialer role on interactive launch:
   *  1. If already held, updates status and returns.
   *  2. Attempts automatic root self-heal in the background so rooted Magisk gateways
   *     never need manual clicks (even before gateway.ini exists or when PermissionController
   *     is hidden/disabled).
   *  3. If root is unavailable or failed, necessarily launches the system default-dialer
   *     prompt (RoleManager -> ACTION_CHANGE_DEFAULT_DIALER -> Default Apps settings)
   *     and surfaces a visible AlertDialog if the system prompt cannot be shown or returns
   *     without granting the role.
   */
  private fun ensureOrPromptDefaultDialer(forcePrompt: Boolean) {
    if (isDefaultDialer()) {
      dismissDefaultDialerFallbackDialog()
      refreshStatusText()
      return
    }
    if (!forcePrompt && dialerPromptLaunched) {
      refreshStatusText()
      return
    }
    if (!dialerAutoAttemptRunning.compareAndSet(false, true)) return

    defaultDialerAutoResolver(this) { outcome ->
      dialerAutoAttemptRunning.set(false)
      if (isFinishing || isDestroyed) return@defaultDialerAutoResolver
      refreshStatusText()
      if (outcome is DefaultDialerHelper.Outcome.AlreadyHeld ||
        outcome is DefaultDialerHelper.Outcome.SelfHealed ||
        isDefaultDialer()
      ) {
        dismissDefaultDialerFallbackDialog()
        GatewayLog.i(TAG, "Default dialer active automatically ($outcome)")
        return@defaultDialerAutoResolver
      }
      dialerPromptLaunched = true
      launchDefaultDialerPrompt()
    }
  }

  @Suppress("DEPRECATION")
  private fun launchDefaultDialerPrompt() {
    if (isDefaultDialer()) {
      dismissDefaultDialerFallbackDialog()
      refreshStatusText()
      return
    }

    // 1. Android 10+ canonical RoleManager prompt.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      try {
        val rm = getSystemService(Context.ROLE_SERVICE) as? RoleManager
        if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_DIALER) && !rm.isRoleHeld(RoleManager.ROLE_DIALER)) {
          val roleIntent = rm.createRequestRoleIntent(RoleManager.ROLE_DIALER)
          dialerPromptInFlight = true
          startActivityForResult(roleIntent, REQ_DEFAULT_DIALER)
          GatewayLog.i(TAG, "Launched RoleManager ROLE_DIALER prompt")
          return
        }
      } catch (e: Exception) {
        dialerPromptInFlight = false
        GatewayLog.w(TAG, "RoleManager prompt unavailable (${e.message}); trying TelecomManager fallback")
      }
    }

    // 2. TelecomManager fallback (required on API 26-28 and fallback when RoleManager fails).
    try {
      val telecomIntent = Intent(TelecomManager.ACTION_CHANGE_DEFAULT_DIALER).apply {
        putExtra(TelecomManager.EXTRA_CHANGE_DEFAULT_DIALER_PACKAGE_NAME, packageName)
      }
      dialerPromptInFlight = true
      startActivityForResult(telecomIntent, REQ_DEFAULT_DIALER)
      GatewayLog.i(TAG, "Launched TelecomManager ACTION_CHANGE_DEFAULT_DIALER prompt")
      return
    } catch (e: Exception) {
      dialerPromptInFlight = false
      GatewayLog.w(TAG, "TelecomManager dialer prompt unavailable (${e.message}); showing dialog fallback")
    }

    // 3. System dialogs unavailable (e.g. PermissionController hidden/disabled): show visible prompt.
    showDefaultDialerFallbackDialog()
  }

  private fun showDefaultDialerFallbackDialog() {
    if (isFinishing || isDestroyed || isDefaultDialer()) return
    if (dialerFallbackDialog?.isShowing == true) return
    val holder = currentDefaultDialerPackage() ?: "не назначено"
    dialerFallbackDialog = AlertDialog.Builder(this)
      .setTitle("Приложение для звонков по умолчанию")
      .setMessage(
        "gsm2sip сейчас не является приложением для звонков по умолчанию (текущее: $holder).\n\n" +
          "Без этой роли Android Telecom не передаёт GSM-звонки в шлюз."
      )
      .setPositiveButton("Сделать по умолчанию") { dialog, _ ->
        dialog.dismiss()
        ensureOrPromptDefaultDialer(forcePrompt = true)
      }
      .setNeutralButton("Настройки") { dialog, _ ->
        dialog.dismiss()
        openDefaultAppsSettings()
      }
      .setNegativeButton("Позже") { dialog, _ ->
        dialog.dismiss()
      }
      .setOnDismissListener {
        dialerFallbackDialog = null
      }
      .show()
  }

  private fun dismissDefaultDialerFallbackDialog() {
    runCatching { dialerFallbackDialog?.dismiss() }
    dialerFallbackDialog = null
  }

  private fun openDefaultAppsSettings() {
    try {
      startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
      GatewayLog.i(TAG, "Opened Android Default Apps settings screen")
      return
    } catch (e: Exception) {
      GatewayLog.w(TAG, "Could not open Default Apps settings (${e.message}); trying app details")
    }
    try {
      startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
          data = Uri.fromParts("package", packageName, null)
        }
      )
    } catch (e: Exception) {
      GatewayLog.w(TAG, "Could not open application details settings (${e.message})")
    }
  }

  private fun dp(value: Int): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

  companion object {
    private const val TAG = "ServiceMainActivity"
    private const val REQ_PERMS = 100
    private const val REQ_DEFAULT_DIALER = 101

    internal val DEFAULT_ROOT_DIALER_RESOLVER:
        (MainActivity, (DefaultDialerHelper.Outcome) -> Unit) -> Unit = { activity, onDone ->
      val appCtx = activity.applicationContext ?: activity
      val pkg = activity.packageName
      Thread({
        val outcome = try {
          val tm = appCtx.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
          if (tm == null) {
            DefaultDialerHelper.Outcome.Failed(null)
          } else {
            DefaultDialerHelper.ensureDefaultDialer(
              packageName = pkg,
              sdkInt = Build.VERSION.SDK_INT,
              currentHolder = { tm.defaultDialerPackage },
              execRoot = { cmd -> RootShell.execForOutput(cmd, 15_000L) },
              log = { msg -> GatewayLog.i(TAG, msg) }
            )
          }
        } catch (e: Exception) {
          GatewayLog.w(TAG, "Automatic root default-dialer attempt failed: ${e.message}")
          DefaultDialerHelper.Outcome.Failed(null)
        }
        activity.runOnUiThread { onDone(outcome) }
      }, "dialer-auto").start()
    }

    /** Test seam to control automatic root default-dialer resolution deterministically. */
    @Volatile
    internal var defaultDialerAutoResolver:
        (MainActivity, (DefaultDialerHelper.Outcome) -> Unit) -> Unit = DEFAULT_ROOT_DIALER_RESOLVER
  }
}
