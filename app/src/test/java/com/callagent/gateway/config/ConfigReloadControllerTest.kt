package com.callagent.gateway.config

import com.callagent.gateway.logging.LogLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies all 5 safe atomic reload scenarios from TZ §4.2.
 */
class ConfigReloadControllerTest {

  private fun ini(
    server: String = "172.16.10.113",
    port: Int = 5160,
    user: String = "gsm2sip",
    localPort: Int = 5062,
    logLevel: String = "INFO",
    agentVolStep: Int = 0
  ): String = """
    [sip]
    server = $server
    port = $port
    user = $user
    pass = secret
    local_port = $localPort

    [audio]
    agent_vol_step = $agentVolStep

    [logging]
    level = $logLevel
  """.trimIndent()

  @Test
  fun startupErrorEntersWaitModeThenAutoStartsOnValidIni() {
    val ctrl = ConfigReloadController()

    // Case 2: Invalid INI at startup -> wait, do NOT start SIP.
    val a1 = ctrl.onConfigContent("[sip]\nserver = \nuser = gsm2sip\n", "fp-bad", callActive = false)
    assertTrue(a1 is ConfigReloadController.Action.WaitForValidConfig)
    assertEquals(ConfigReloadController.State.WAITING_FOR_VALID_CONFIG, ctrl.state)
    assertNull(ctrl.activeConfig)

    // Missing file also stays in wait mode.
    val a2 = ctrl.onMissingOrUnreadable("missing")
    assertTrue(a2 is ConfigReloadController.Action.WaitForValidConfig)

    // Valid INI written -> auto-start!
    val a3 = ctrl.onConfigContent(ini(), "fp-v1", callActive = false)
    assertTrue(a3 is ConfigReloadController.Action.ApplyInitial)
    val initial = a3 as ConfigReloadController.Action.ApplyInitial
    ctrl.onApplySucceeded(initial.config, initial.fingerprint)
    assertEquals(ConfigReloadController.State.ACTIVE, ctrl.state)
    assertEquals("172.16.10.113", ctrl.activeConfig?.sip?.server)
  }

  @Test
  fun runtimeInvalidEditKeepsLastValidConfigRunning() {
    val ctrl = ConfigReloadController()
    val a1 = ctrl.onConfigContent(ini(), "fp-v1", callActive = false) as ConfigReloadController.Action.ApplyInitial
    ctrl.onApplySucceeded(a1.config, a1.fingerprint)

    // Case 1: Error in INI during runtime -> keep last valid config.
    val a2 =
      ctrl.onConfigContent("[sip]\nserver = 10.0.0.1\nuser = u\nunknown_key = 1\n", "fp-bad2", callActive = false)
    assertTrue(a2 is ConfigReloadController.Action.KeepActiveOnError)
    val kept = a2 as ConfigReloadController.Action.KeepActiveOnError
    assertEquals("172.16.10.113", kept.active.sip.server)
    assertEquals("172.16.10.113", ctrl.activeConfig?.sip?.server)

    // Duplicate read of identical valid content is a no-op.
    val a3 = ctrl.onConfigContent(ini(), "fp-v1", callActive = false)
    assertEquals(ConfigReloadController.Action.NoChange, a3)
  }

  @Test
  fun activeCallDefersRestartChangesAndCoalescesToLatestValidVersion() {
    val ctrl = ConfigReloadController()
    val a1 =
      ctrl.onConfigContent(ini(port = 5160), "fp-v1", callActive = false) as ConfigReloadController.Action.ApplyInitial
    ctrl.onApplySucceeded(a1.config, a1.fingerprint)

    // Case 3: Edit during active call -> deferred.
    val a2 = ctrl.onConfigContent(ini(port = 5161), "fp-v2", callActive = true)
    assertTrue(a2 is ConfigReloadController.Action.DeferUntilIdle)
    assertEquals(5160, ctrl.activeConfig?.sip?.port)
    assertEquals(5161, ctrl.pendingConfig?.sip?.port)

    // Second valid edit during the same call replaces pending config (coalescing).
    val a3 = ctrl.onConfigContent(ini(port = 5162), "fp-v3", callActive = true)
    assertTrue(a3 is ConfigReloadController.Action.DeferUntilIdle)
    assertEquals(5162, ctrl.pendingConfig?.sip?.port)

    // Call finishes -> apply ONLY the latest valid config (5162).
    val a4 = ctrl.onCallBecameIdle()
    assertTrue(a4 is ConfigReloadController.Action.ApplyRestart)
    val restart = a4 as ConfigReloadController.Action.ApplyRestart
    assertEquals(5160, restart.previous.sip.port)
    assertEquals(5162, restart.next.sip.port)
    assertNull(ctrl.pendingConfig)

    ctrl.onApplySucceeded(restart.next, restart.fingerprint)
    assertEquals(5162, ctrl.activeConfig?.sip?.port)
  }

  @Test
  fun nonDisruptiveLoggingAndVolumeChangesApplyLiveEvenDuringActiveCall() {
    val ctrl = ConfigReloadController()
    val a1 = ctrl.onConfigContent(ini(logLevel = "INFO", agentVolStep = 0), "fp-v1", callActive = false)
      as ConfigReloadController.Action.ApplyInitial
    ctrl.onApplySucceeded(a1.config, a1.fingerprint)

    val a2 = ctrl.onConfigContent(ini(logLevel = "DEBUG", agentVolStep = -1), "fp-v2", callActive = true)
    assertTrue(a2 is ConfigReloadController.Action.ApplyLiveOnly)
    val live = a2 as ConfigReloadController.Action.ApplyLiveOnly
    assertEquals(LogLevel.DEBUG, live.config.logging.level)
    assertEquals(-1, live.config.audio.agentVolStep)
    assertEquals(LogLevel.DEBUG, ctrl.activeConfig?.logging?.level)
    assertNull(ctrl.pendingConfig)
  }

  @Test
  fun localApplyFailureRollsBackToPreviousValidConfigWhileUnreachableServerDoesNot() {
    val ctrl = ConfigReloadController()
    val v1 = (ctrl.onConfigContent(ini(localPort = 5062), "fp-v1", callActive = false)
      as ConfigReloadController.Action.ApplyInitial)
    ctrl.onApplySucceeded(v1.config, v1.fingerprint)

    // Case 4: Local bind failure on port 5069 -> roll back to previous valid config (5062).
    val restart = ctrl.onConfigContent(ini(localPort = 5069), "fp-v2", callActive = false)
      as ConfigReloadController.Action.ApplyRestart
    val rollback = ctrl.onLocalApplyFailed(restart.next, "Address already in use :5069")
    assertTrue(rollback is ConfigReloadController.Action.RollbackToPrevious)
    val rb = rollback as ConfigReloadController.Action.RollbackToPrevious
    assertEquals(5062, rb.previous.sip.localPort)
    assertEquals(5069, rb.failed.sip.localPort)
    assertEquals(5062, ctrl.activeConfig?.sip?.localPort)

    // Case 5: Valid config pointing at unreachable SIP server succeeds locally (no rollback).
    val v3 = ctrl.onConfigContent(ini(server = "198.51.100.99", localPort = 5062), "fp-v3", callActive = false)
      as ConfigReloadController.Action.ApplyRestart
    ctrl.onApplySucceeded(v3.next, v3.fingerprint)
    assertEquals("198.51.100.99", ctrl.activeConfig?.sip?.server)
  }
}
