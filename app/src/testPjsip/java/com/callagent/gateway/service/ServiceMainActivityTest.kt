package com.callagent.gateway.service

import android.content.Intent
import android.os.Build
import android.os.Looper
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import com.callagent.gateway.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Verifies the minimal headless/read-only service MainActivity in `pjsip` flavor (TZ §4.4).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class ServiceMainActivityTest {

  @Test
  fun onCreateStartsGatewayServiceAndContainsNoInteractiveLegacyGuiControls() {
    val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
    val activity = controller.get()
    val app = RuntimeEnvironment.getApplication()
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
