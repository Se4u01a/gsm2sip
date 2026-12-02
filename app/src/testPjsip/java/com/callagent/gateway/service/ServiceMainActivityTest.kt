package com.callagent.gateway.service

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Looper
import android.telecom.TelecomManager
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import com.callagent.gateway.MainActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

/**
 * Verifies the minimal headless/read-only service MainActivity in `pjsip` flavor (TZ §4.4),
 * including automatic root default-dialer resolution, interactive resume checks after boot launch,
 * and guaranteed visible prompt when system RoleManager/Telecom dialogs fail silently.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class ServiceMainActivityTest {

  private val essentialPerms = arrayOf(
    Manifest.permission.RECORD_AUDIO,
    Manifest.permission.READ_PHONE_STATE,
    Manifest.permission.CALL_PHONE,
    Manifest.permission.ANSWER_PHONE_CALLS,
    Manifest.permission.READ_CALL_LOG,
    Manifest.permission.READ_PHONE_NUMBERS,
    Manifest.permission.POST_NOTIFICATIONS
  )

  @Suppress("DEPRECATION")
  private fun setTestDefaultDialer(tm: TelecomManager, pkg: String) {
    shadowOf(tm).setDefaultDialer(pkg)
  }

  @Before
  fun setUp() {
    MainActivity.defaultDialerAutoResolver = { _, onDone ->
      onDone(DefaultDialerHelper.Outcome.AlreadyHeld)
    }
  }

  @After
  fun tearDown() {
    MainActivity.defaultDialerAutoResolver = MainActivity.DEFAULT_ROOT_DIALER_RESOLVER
  }

  @Test
  fun onCreateStartsGatewayServiceAndContainsNoInteractiveLegacyGuiControls() {
    val app = RuntimeEnvironment.getApplication()
    shadowOf(app).grantPermissions(*essentialPerms)
    val tm = app.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
    setTestDefaultDialer(tm, app.packageName)

    val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
    val activity = controller.get()
    val startedService = shadowOf(app).nextStartedService

    assertNotNull("Service Activity must start GatewayService on onCreate", startedService)
    assertEquals(GatewayService.ACTION_START, startedService!!.action)
    assertFalse(startedService.getBooleanExtra(GatewayService.EXTRA_BOOT_LAUNCH, true))

    // Verify no interactive legacy GUI controls (no EditText settings/dialer, no Buttons).
    val root = activity.findViewById<ViewGroup>(android.R.id.content)
    assertEquals(0, countViewsOfType(root, EditText::class.java))
    assertEquals(0, countViewsOfType(root, Button::class.java))

    // Verify read-only status rendering reacts to GatewayService STATUS_ACTION broadcast.
    app.sendBroadcast(Intent(GatewayService.STATUS_ACTION).apply {
      setPackage(app.packageName)
      putExtra("state", "IDLE")
      putExtra("info", "Ready (1001@172.16.10.113)")
      putExtra("registered", true)
      putExtra("config_state", "ACTIVE")
      putExtra("config_error", "")
      putExtra("stack_name", "pjsip-2.18")
    })
    shadowOf(Looper.getMainLooper()).idle()

    val renderedText = collectTextViews(root).joinToString("\n")
    assertTrue(renderedText.contains("Bridge state: IDLE"))
    assertTrue(renderedText.contains("SIP status:   REGISTERED"))
    assertTrue(renderedText.contains("Default dialer: YES"))
    assertTrue(renderedText.contains("Config state: ACTIVE"))

    controller.pause().stop().destroy()
  }

  @Test
  fun bootLaunchForwardsBootExtraToGatewayService() {
    val bootIntent = Intent(RuntimeEnvironment.getApplication(), MainActivity::class.java).apply {
      putExtra(GatewayService.EXTRA_BOOT_LAUNCH, true)
    }
    val controller = Robolectric.buildActivity(MainActivity::class.java, bootIntent).create()
    val startedService = shadowOf(RuntimeEnvironment.getApplication()).nextStartedService

    assertNotNull(startedService)
    assertEquals(GatewayService.ACTION_START, startedService!!.action)
    assertTrue(startedService.getBooleanExtra(GatewayService.EXTRA_BOOT_LAUNCH, false))

    controller.destroy()
  }

  @Test
  fun queuesDefaultDialerPromptAfterPermissionsWhenRootSelfHealFails() {
    val app = RuntimeEnvironment.getApplication()
    val tm = app.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
    setTestDefaultDialer(tm, "com.android.dialer")

    var rootAttempts = 0
    MainActivity.defaultDialerAutoResolver = { _, onDone ->
      rootAttempts++
      onDone(DefaultDialerHelper.Outcome.Failed("com.android.dialer"))
    }

    val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
    val activity = controller.get()

    // onCreate() must only launch the permissions dialog (reqCode=100) and MUST NOT
    // stack the default-dialer prompt (reqCode=101) on top of it.
    assertEquals(0, rootAttempts)
    val permsPrompt = shadowOf(activity).nextStartedActivityForResult
    assertNotNull("Expected runtime permissions prompt first", permsPrompt)
    assertEquals(100, permsPrompt!!.requestCode)
    assertNull(
      "Default-dialer prompt must wait until permissions dialog finishes",
      shadowOf(activity).nextStartedActivityForResult
    )

    // Once user completes permission prompt, Activity tries root and falls back to system dialog.
    activity.onRequestPermissionsResult(
      100,
      essentialPerms,
      IntArray(essentialPerms.size) { PackageManager.PERMISSION_GRANTED }
    )
    assertEquals(1, rootAttempts)
    val launched = shadowOf(activity).nextStartedActivityForResult
    assertNotNull("Expected default-dialer prompt after permission result", launched)
    assertEquals(101, launched!!.requestCode)
    assertEquals(TelecomManager.ACTION_CHANGE_DEFAULT_DIALER, launched.intent.action)
    assertEquals(
      app.packageName,
      launched.intent.getStringExtra(TelecomManager.EXTRA_CHANGE_DEFAULT_DIALER_PACKAGE_NAME)
    )

    val rendered = collectTextViews(activity.findViewById(android.R.id.content)).joinToString("\n")
    assertTrue(rendered.contains("Default dialer: NO"))

    controller.pause().stop().destroy()
  }

  @Test
  fun skipsInteractivePromptWhenRootAutoSelfHealSucceeds() {
    val app = RuntimeEnvironment.getApplication()
    shadowOf(app).grantPermissions(*essentialPerms)
    val tm = app.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
    setTestDefaultDialer(tm, "com.android.dialer")

    var rootAttempts = 0
    MainActivity.defaultDialerAutoResolver = { _, onDone ->
      rootAttempts++
      setTestDefaultDialer(tm, app.packageName)
      onDone(DefaultDialerHelper.Outcome.SelfHealed("cmd telecom set-default-dialer ${app.packageName}"))
    }

    val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
    val activity = controller.get()

    assertEquals(1, rootAttempts)
    assertNull("No interactive dialog needed once root self-healed", shadowOf(activity).nextStartedActivityForResult)
    val rendered = collectTextViews(activity.findViewById(android.R.id.content)).joinToString("\n")
    assertTrue(rendered.contains("Default dialer: YES"))

    controller.pause().stop().destroy()
  }

  @Test
  fun promptsImmediatelyWhenPermissionsGrantedAndRootUnavailable() {
    val app = RuntimeEnvironment.getApplication()
    shadowOf(app).grantPermissions(*essentialPerms)
    val tm = app.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
    setTestDefaultDialer(tm, "com.android.dialer")

    MainActivity.defaultDialerAutoResolver = { _, onDone ->
      onDone(DefaultDialerHelper.Outcome.Failed("com.android.dialer"))
    }

    val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
    val activity = controller.get()

    val launched = shadowOf(activity).nextStartedActivityForResult
    assertNotNull("Expected immediate default-dialer prompt when root unavailable", launched)
    assertEquals(101, launched!!.requestCode)
    assertEquals(TelecomManager.ACTION_CHANGE_DEFAULT_DIALER, launched.intent.action)

    controller.pause().stop().destroy()
  }

  @Test
  fun promptsDefaultDialerOnInteractiveResumeAfterBootLaunch() {
    val app = RuntimeEnvironment.getApplication()
    shadowOf(app).grantPermissions(*essentialPerms)
    val tm = app.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
    setTestDefaultDialer(tm, "com.android.dialer")

    var rootAttempts = 0
    MainActivity.defaultDialerAutoResolver = { _, onDone ->
      rootAttempts++
      onDone(DefaultDialerHelper.Outcome.Failed("com.android.dialer"))
    }

    val bootIntent = Intent(app, MainActivity::class.java).apply {
      putExtra(GatewayService.EXTRA_BOOT_LAUNCH, true)
    }
    val controller = Robolectric.buildActivity(MainActivity::class.java, bootIntent).create().start().resume()
    val activity = controller.get()

    // Boot launch moves task to background without showing any interactive dialer prompt.
    assertEquals(0, rootAttempts)
    assertNull(shadowOf(activity).nextStartedActivityForResult)

    // Task moves to background, then user later opens the app interactively.
    controller.pause().stop()
    controller.start().resume()

    assertEquals(1, rootAttempts)
    val launched = shadowOf(activity).nextStartedActivityForResult
    assertNotNull("Expected default-dialer prompt when reopened after boot_launch", launched)
    assertEquals(101, launched!!.requestCode)
    assertEquals(TelecomManager.ACTION_CHANGE_DEFAULT_DIALER, launched.intent.action)

    controller.pause().stop().destroy()
  }

  @Test
  fun showsVisibleAlertDialogWhenSystemDialerPromptReturnsWithoutGrantingRole() {
    val app = RuntimeEnvironment.getApplication()
    shadowOf(app).grantPermissions(*essentialPerms)
    val tm = app.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
    setTestDefaultDialer(tm, "com.android.dialer")

    MainActivity.defaultDialerAutoResolver = { _, onDone ->
      onDone(DefaultDialerHelper.Outcome.Failed("com.android.dialer"))
    }

    val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
    val activity = controller.get()

    val launched = shadowOf(activity).nextStartedActivityForResult
    assertNotNull(launched)
    assertEquals(101, launched!!.requestCode)

    // System dialog silently finishes with RESULT_CANCELED (e.g. PermissionController disabled).
    shadowOf(activity).receiveResult(launched.intent, Activity.RESULT_CANCELED, null)

    val dialog = ShadowAlertDialog.getLatestAlertDialog()
    assertNotNull("Expected visible fallback AlertDialog when role is still not held", dialog)
    assertTrue("Fallback AlertDialog must be showing", dialog!!.isShowing)
    assertEquals(
      "Сделать по умолчанию",
      dialog.getButton(AlertDialog.BUTTON_POSITIVE).text.toString()
    )

    controller.pause().stop().destroy()
  }

  @Test
  fun rechecksDefaultDialerWhenUserReopensActivityAfterLeavingWithoutGranting() {
    val app = RuntimeEnvironment.getApplication()
    shadowOf(app).grantPermissions(*essentialPerms)
    val tm = app.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
    setTestDefaultDialer(tm, "com.android.dialer")

    var rootAttempts = 0
    MainActivity.defaultDialerAutoResolver = { _, onDone ->
      rootAttempts++
      onDone(DefaultDialerHelper.Outcome.Failed("com.android.dialer"))
    }

    val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
    val activity = controller.get()

    val firstLaunch = shadowOf(activity).nextStartedActivityForResult
    assertNotNull(firstLaunch)
    assertEquals(1, rootAttempts)

    shadowOf(activity).receiveResult(firstLaunch!!.intent, Activity.RESULT_CANCELED, null)
    val dialog = ShadowAlertDialog.getLatestAlertDialog()
    assertNotNull(dialog)
    dialog!!.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
    shadowOf(Looper.getMainLooper()).idle()

    // User leaves the app and opens it again later -> must re-check and prompt again.
    controller.pause().stop()
    controller.start().resume()

    assertEquals(2, rootAttempts)
    val secondLaunch = shadowOf(activity).nextStartedActivityForResult
    assertNotNull("Expected default-dialer prompt on subsequent interactive reopen", secondLaunch)
    assertEquals(101, secondLaunch!!.requestCode)

    controller.pause().stop().destroy()
  }

  @Test
  fun onNewIntentWithBootLaunchStartsGatewayServiceAndStaysBackground() {
    val app = RuntimeEnvironment.getApplication()
    shadowOf(app).grantPermissions(*essentialPerms)
    val tm = app.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
    setTestDefaultDialer(tm, "com.android.dialer")

    var rootAttempts = 0
    MainActivity.defaultDialerAutoResolver = { _, onDone ->
      rootAttempts++
      onDone(DefaultDialerHelper.Outcome.Failed("com.android.dialer"))
    }

    val bootIntent = Intent(app, MainActivity::class.java).apply {
      putExtra(GatewayService.EXTRA_BOOT_LAUNCH, true)
    }
    val controller = Robolectric.buildActivity(MainActivity::class.java, bootIntent).create().start().resume()
    val activity = controller.get()
    assertNotNull(shadowOf(app).nextStartedService)
    while (shadowOf(app).nextStartedService != null) { /* drain ACTION_STATUS from onResume */ }

    controller.pause().stop()
    controller.newIntent(bootIntent)

    val restarted = shadowOf(app).nextStartedService
    assertNotNull("onNewIntent(boot_launch=true) must ensure GatewayService is started", restarted)
    assertEquals(GatewayService.ACTION_START, restarted!!.action)
    assertTrue(restarted.getBooleanExtra(GatewayService.EXTRA_BOOT_LAUNCH, false))
    assertEquals(0, rootAttempts)
    assertNull(shadowOf(activity).nextStartedActivityForResult)

    controller.destroy()
  }

  private fun countViewsOfType(group: ViewGroup, target: Class<*>): Int {
    var count = 0
    for (i in 0 until group.childCount) {
      val child = group.getChildAt(i)
      if (target.isInstance(child)) count++
      if (child is ViewGroup) count += countViewsOfType(child, target)
    }
    return count
  }

  private fun collectTextViews(group: ViewGroup): List<String> {
    val out = mutableListOf<String>()
    for (i in 0 until group.childCount) {
      val child = group.getChildAt(i)
      if (child is TextView) out += child.text.toString()
      if (child is ViewGroup) out += collectTextViews(child)
    }
    return out
  }
}
