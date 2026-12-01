package com.callagent.gateway

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.telecom.TelecomManager
import android.util.TypedValue
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.callagent.gateway.service.GatewayConfigManager
import com.callagent.gateway.service.GatewayLog
import com.callagent.gateway.service.GatewayService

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
      GatewayLog.i(TAG, "Boot launch completed; moving service Activity to background")
      moveTaskToBack(true)
      return
    }

    requestEssentialPermissionsIfMissing()
    requestDefaultDialerRoleSafely()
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
    runCatching {
      startService(Intent(this, GatewayService::class.java).apply {
        action = GatewayService.ACTION_STATUS
      })
    }
  }

  override fun onPause() {
    if (receiverRegistered) {
      runCatching { unregisterReceiver(statusReceiver) }
      receiverRegistered = false
    }
    super.onPause()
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
    val regLabel = if (registered) "REGISTERED" else "NOT REGISTERED"
    tvStatus.text = buildString {
      append("Stack:        ").append(stackName).append('\n')
      append("Bridge state: ").append(bridgeState).append('\n')
      append("SIP status:   ").append(regLabel).append('\n')
      if (info.isNotBlank()) {
        append("Detail:       ").append(info)
      }
    }
    tvConfig.text = buildString {
      append("Config state: ").append(configState)
      if (configError.isNotBlank()) {
        append("\nConfig error: ").append(configError)
      }
    }
    tvPaths.text = buildString {
      append("INI file (0600):\n  ").append(configPath).append("\n\n")
      append("Rotating logs (0600):\n  ").append(logsDir.ifBlank { "<init>" }).append("\n\n")
      append("Read-only service Activity (headless mode).\n")
      append("Edit gateway.ini via tools/push-config.sh for atomic reload.")
    }
  }

  private fun requestEssentialPermissionsIfMissing() {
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
      runCatching {
        requestPermissions(missing.toTypedArray(), REQ_PERMS)
      }
    }
  }

  private fun requestDefaultDialerRoleSafely() {
    val tm = getSystemService(Context.TELECOM_SERVICE) as? TelecomManager ?: return
    if (packageName == tm.defaultDialerPackage) return
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val rm = getSystemService(Context.ROLE_SERVICE) as? RoleManager ?: return
        if (rm.isRoleAvailable(RoleManager.ROLE_DIALER) && !rm.isRoleHeld(RoleManager.ROLE_DIALER)) {
          @Suppress("DEPRECATION")
          startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_DIALER), REQ_DEFAULT_DIALER)
        }
      }
    } catch (e: Exception) {
      // Magisk hides PermissionController on Qualcomm builds; GatewayService self-heals via root.
      GatewayLog.w(TAG, "Default dialer prompt unavailable (${e.message}); service will self-heal via root")
    }
  }

  private fun dp(value: Int): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

  companion object {
    private const val TAG = "ServiceMainActivity"
    private const val REQ_PERMS = 100
    private const val REQ_DEFAULT_DIALER = 101
  }
}
