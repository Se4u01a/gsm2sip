package com.callagent.gateway.config

import com.callagent.gateway.logging.LogLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies all 5 safe atomic reload scenarios from TZ §4.2 plus R3-04 & R3-07 regressions.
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
    assertEquals(ConfigReloadController.Action.NoChange, ctrl.onApplySucceeded(initial.config, initial.fingerprint))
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
    assertNull((a2 as ConfigReloadController.Action.DeferUntilIdle).liveApplied)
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
  fun mixedEditDuringActiveCallAppliesLiveSettingsImmediatelyAndDefersRestartFields() {
    // R3-07 regression: changing SIP port together with volume & log level during a call
    // must apply volume and log level right away while deferring the SIP port restart.
    val ctrl = ConfigReloadController()
    val a1 = ctrl.onConfigContent(
      ini(port = 5160, logLevel = "INFO", agentVolStep = 0),
      "fp-v1",
      callActive = false
    ) as ConfigReloadController.Action.ApplyInitial
    ctrl.onApplySucceeded(a1.config, a1.fingerprint)

    val a2 = ctrl.onConfigContent(
      ini(port = 5161, logLevel = "DEBUG", agentVolStep = 2),
      "fp-v2",
      callActive = true
    ) as ConfigReloadController.Action.DeferUntilIdle
    assertNotNull(a2.liveApplied)
    assertEquals(5160, a2.liveApplied?.sip?.port)
    assertEquals(2, a2.liveApplied?.audio?.agentVolStep)
    assertEquals(LogLevel.DEBUG, a2.liveApplied?.logging?.level)
    assertEquals(listOf("audio.agent_vol_step", "logging.level"), a2.liveChangedKeys)
    assertEquals(5160, ctrl.activeConfig?.sip?.port)
    assertEquals(2, ctrl.activeConfig?.audio?.agentVolStep)
    assertEquals(LogLevel.DEBUG, ctrl.activeConfig?.logging?.level)
    assertEquals(5161, ctrl.pendingConfig?.sip?.port)

    // Coalescing mixed edit during the same call updates live settings again immediately.
    val a3 = ctrl.onConfigContent(
      ini(port = 5162, logLevel = "WARN", agentVolStep = -1),
      "fp-v3",
      callActive = true
    ) as ConfigReloadController.Action.DeferUntilIdle
    assertNotNull(a3.liveApplied)
    assertEquals(5160, a3.liveApplied?.sip?.port)
    assertEquals(-1, a3.liveApplied?.audio?.agentVolStep)
    assertEquals(LogLevel.WARN, a3.liveApplied?.logging?.level)
    assertEquals(5162, ctrl.pendingConfig?.sip?.port)

    // When the call finishes, only the restart-requiring delta (sip.port) remains to apply.
    val a4 = ctrl.onCallBecameIdle() as ConfigReloadController.Action.ApplyRestart
    assertEquals(5160, a4.previous.sip.port)
    assertEquals(-1, a4.previous.audio.agentVolStep)
    assertEquals(LogLevel.WARN, a4.previous.logging.level)
    assertEquals(5162, a4.next.sip.port)
    assertEquals(listOf("sip.port"), a4.changedKeys)
  }

  @Test
  fun inFlightRestartQueuesNewerEditAndAppliesItUponCompletionWithoutOverwriting() {
    // R3-04 regression: A -> B (restart in flight) -> C (reverts port + DEBUG log).
    // Completing B must NOT leave active=B while disk=C; it must immediately emit follow-up for C.
    val ctrl = ConfigReloadController()
    val init = ctrl.onConfigContent(
      ini(port = 5060, logLevel = "INFO"),
      "fp-A",
      callActive = false
    ) as ConfigReloadController.Action.ApplyInitial
    ctrl.onApplySucceeded(init.config, init.fingerprint)

    val restartB = ctrl.onConfigContent(
      ini(port = 5160, logLevel = "INFO"),
      "fp-B",
      callActive = false
    ) as ConfigReloadController.Action.ApplyRestart
    assertEquals(5160, ctrl.inFlightConfig?.sip?.port)

    // File C arrives while B is still restarting: queued instead of racing with B.
    val whileApplyingC = ctrl.onConfigContent(
      ini(port = 5060, logLevel = "DEBUG"),
      "fp-C",
      callActive = false
    )
    assertTrue(whileApplyingC is ConfigReloadController.Action.DeferUntilIdle)
    assertEquals(5060, ctrl.pendingConfig?.sip?.port)
    assertEquals(LogLevel.DEBUG, ctrl.pendingConfig?.logging?.level)

    // B finishes -> controller immediately emits ApplyRestart(B -> C).
    val followUp = ctrl.onApplySucceeded(restartB.next, restartB.fingerprint, callActive = false)
    assertTrue(
      "Expected ApplyRestart for queued C, got $followUp",
      followUp is ConfigReloadController.Action.ApplyRestart
    )
    val restartC = followUp as ConfigReloadController.Action.ApplyRestart
    assertEquals(5160, restartC.previous.sip.port)
    assertEquals(5060, restartC.next.sip.port)
    assertEquals(LogLevel.DEBUG, restartC.next.logging.level)

    val done = ctrl.onApplySucceeded(restartC.next, restartC.fingerprint, callActive = false)
    assertEquals(ConfigReloadController.Action.NoChange, done)
    assertEquals(5060, ctrl.activeConfig?.sip?.port)
    assertEquals(LogLevel.DEBUG, ctrl.activeConfig?.logging?.level)
    assertNull(ctrl.inFlightConfig)
    assertNull(ctrl.pendingConfig)

    // Sub-case: live-only change relative to in-flight restart finishes as ApplyLiveOnly (no extra restart).
    val restartD = ctrl.onConfigContent(
      ini(port = 5170, logLevel = "DEBUG"),
      "fp-D",
      callActive = false
    ) as ConfigReloadController.Action.ApplyRestart
    val whileApplyingE = ctrl.onConfigContent(
      ini(port = 5170, logLevel = "ERROR"),
      "fp-E",
      callActive = false
    )
    assertTrue(whileApplyingE is ConfigReloadController.Action.DeferUntilIdle)
    val liveFollowUp = ctrl.onApplySucceeded(restartD.next, restartD.fingerprint, callActive = false)
    assertTrue(
      "Expected ApplyLiveOnly for live-only queued E, got $liveFollowUp",
      liveFollowUp is ConfigReloadController.Action.ApplyLiveOnly
    )
    assertEquals(5170, ctrl.activeConfig?.sip?.port)
    assertEquals(LogLevel.ERROR, ctrl.activeConfig?.logging?.level)
  }

  @Test
  fun duplicateReloadWhileInitialApplyInFlightReturnsNoChange() {
    // R3-04 regression: two identical reloads before the first startup completes must emit only one ApplyInitial.
    val ctrl = ConfigReloadController()
    val first = ctrl.onConfigContent(ini(port = 5160), "fp-init", callActive = false)
    assertTrue(first is ConfigReloadController.Action.ApplyInitial)

    val second = ctrl.onConfigContent(ini(port = 5160), "fp-init", callActive = false)
    assertEquals(ConfigReloadController.Action.NoChange, second)

    val initial = first as ConfigReloadController.Action.ApplyInitial
    assertEquals(ConfigReloadController.Action.NoChange, ctrl.onApplySucceeded(initial.config, initial.fingerprint))
    assertEquals(5160, ctrl.activeConfig?.sip?.port)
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

  @Test
  fun restoringIdenticalWorkingIniAfterInvalidEditClearsLastErrorWithoutRestart() {
    // R4-06 regression: accept A -> reject invalid X -> restore byte-identical A
    // must return NoChange (no SIP restart), clear lastError, and derive status OK.
    val ctrl = ConfigReloadController()
    val v1 = (ctrl.onConfigContent(ini(port = 5160), "fp-A", callActive = false)
      as ConfigReloadController.Action.ApplyInitial)
    ctrl.onApplySucceeded(v1.config, v1.fingerprint)
    assertEquals("OK", ctrl.deriveStatusLabel("OK", hasRuntime = true))

    val bad = ctrl.onConfigContent("[sip]\nserver = 10.0.0.1\nuser = u\nbogus = 1\n", "fp-bad", callActive = false)
    assertTrue(bad is ConfigReloadController.Action.KeepActiveOnError)
    assertNotNull(ctrl.lastError)
    assertEquals("CONFIG_ERROR", ctrl.deriveStatusLabel("CONFIG_ERROR", hasRuntime = true))

    // Restore exact byte-identical A (same fingerprint fp-A).
    val restored = ctrl.onConfigContent(ini(port = 5160), "fp-A", callActive = false)
    assertEquals(ConfigReloadController.Action.NoChange, restored)
    assertNull("Restoring exact last working INI must clear lastError", ctrl.lastError)
    assertEquals("OK", ctrl.deriveStatusLabel("CONFIG_ERROR", hasRuntime = true))
  }

  @Test
  fun cancellingDeferredEditOrRestoringPendingIniAfterErrorRestoresAccurateStatusLabel() {
    // R4-06 regression: deferred edit during call -> invalid edit -> restore pending B (PENDING_RELOAD)
    // -> restore active A (clears pendingConfig and returns OK without restart).
    val ctrl = ConfigReloadController()
    val v1 = (ctrl.onConfigContent(ini(port = 5160), "fp-A", callActive = false)
      as ConfigReloadController.Action.ApplyInitial)
    ctrl.onApplySucceeded(v1.config, v1.fingerprint)

    val deferred = ctrl.onConfigContent(ini(port = 5161), "fp-B", callActive = true)
    assertTrue(deferred is ConfigReloadController.Action.DeferUntilIdle)
    assertEquals("PENDING_RELOAD", ctrl.deriveStatusLabel("PENDING_RELOAD", hasRuntime = true))

    val bad = ctrl.onConfigContent("[sip]\nserver =\nuser = u\n", "fp-bad", callActive = true)
    assertTrue(bad is ConfigReloadController.Action.KeepActiveOnError)
    assertNotNull(ctrl.lastError)
    assertEquals("CONFIG_ERROR", ctrl.deriveStatusLabel("CONFIG_ERROR", hasRuntime = true))

    // Restore pending B (fp-B): clears lastError and restores PENDING_RELOAD.
    val restoredB = ctrl.onConfigContent(ini(port = 5161), "fp-B", callActive = true)
    assertEquals(ConfigReloadController.Action.NoChange, restoredB)
    assertNull(ctrl.lastError)
    assertEquals(5161, ctrl.pendingConfig?.sip?.port)
    assertEquals("PENDING_RELOAD", ctrl.deriveStatusLabel("CONFIG_ERROR", hasRuntime = true))

    // Cancel deferred edit by restoring active A during the call: clears pendingConfig and returns OK.
    val revertedA = ctrl.onConfigContent(ini(port = 5160), "fp-A", callActive = true)
    assertEquals(ConfigReloadController.Action.NoChange, revertedA)
    assertNull(ctrl.pendingConfig)
    assertNull(ctrl.lastError)
    assertEquals("OK", ctrl.deriveStatusLabel("PENDING_RELOAD", hasRuntime = true))
  }
}
