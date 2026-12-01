package com.callagent.gateway.sip.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallMediaReadinessTrackerTest {

  @Test
  fun handlesEarlyMediaOn183FollowedBy200WithoutSecondMediaCallback() {
    val tracker = CallMediaReadinessTracker()

    // 183 Session Progress delivers active media before call is confirmed.
    val at183 = tracker.onMediaActive(slot = 3, codec = "PCMA", clockRate = 8000)
    assertTrue(at183.mediaActive)
    assertFalse(at183.mediaOnHold)
    assertFalse(at183.callConfirmed)
    assertFalse(at183.isReadyForBridge)

    // 200 OK arrives without triggering onCallMediaState again -> bridge must become ready!
    val at200 = tracker.onCallConfirmed()
    assertTrue(at200.isReadyForBridge)
    assertEquals(3, at200.confSlot)
    assertEquals("PCMA", at200.codecName)
    assertEquals(8000, at200.clockRateHz)
    assertFalse(at200.isReadyForFullGsmBridge)

    val atGsm = tracker.onGsmActive()
    assertTrue(atGsm.isReadyForFullGsmBridge)
  }

  @Test
  fun handlesHoldAndResumeTransitions() {
    val tracker = CallMediaReadinessTracker()
    tracker.onCallConfirmed()
    tracker.onMediaActive(slot = 4, codec = "G722", clockRate = 16000)
    assertTrue(tracker.snapshot().isReadyForBridge)
    assertFalse(tracker.snapshot().mediaOnHold)

    val onHold = tracker.onMediaInactive()
    assertFalse(onHold.isReadyForBridge)
    assertTrue(onHold.mediaOnHold)
    assertEquals(-1, onHold.confSlot)

    val onResume = tracker.onMediaActive(slot = 5, codec = "PCMU", clockRate = 8000)
    assertTrue(onResume.isReadyForBridge)
    assertFalse(onResume.mediaOnHold)
    assertEquals(5, onResume.confSlot)
    assertEquals("PCMU", onResume.codecName)
  }

  @Test
  fun tracksRemoteHoldSeparatelyFromActiveMedia() {
    val tracker = CallMediaReadinessTracker()
    tracker.onCallConfirmed()
    val remoteHold = tracker.onMediaActive(slot = 2, codec = "PCMA", clockRate = 8000, onHold = true)
    assertTrue(remoteHold.mediaActive)
    assertTrue(remoteHold.mediaOnHold)

    val resumed = tracker.onMediaActive(slot = 2, codec = "PCMA", clockRate = 8000, onHold = false)
    assertTrue(resumed.mediaActive)
    assertFalse(resumed.mediaOnHold)
  }

  @Test
  fun resetSipLegClearsPreviousAttemptMediaWhilePreservingGsmActive() {
    val tracker = CallMediaReadinessTracker()
    tracker.onGsmActive()
    tracker.onMediaActive(slot = 2, codec = "PCMA", clockRate = 8000, onHold = false)
    tracker.onCallConfirmed()
    assertTrue(tracker.snapshot().isReadyForFullGsmBridge)

    // Retry clears SIP state from attempt #1 while keeping gsmActive intact.
    tracker.resetSipLeg()
    val afterReset = tracker.snapshot()
    assertTrue(afterReset.gsmActive)
    assertFalse(afterReset.callConfirmed)
    assertFalse(afterReset.mediaActive)
    assertFalse(afterReset.mediaOnHold)
    assertEquals(-1, afterReset.confSlot)
    assertEquals("", afterReset.codecName)
    assertEquals(8000, afterReset.clockRateHz)
    assertFalse(afterReset.isReadyForBridge)
    assertFalse(afterReset.isReadyForFullGsmBridge)

    // Attempt #2 confirms before its media arrives -> must NOT bridge on stale slot/rate.
    val at200 = tracker.onCallConfirmed()
    assertFalse(at200.isReadyForBridge)
    assertFalse(at200.isReadyForFullGsmBridge)

    // Attempt #2 media arrives with 16000 Hz -> now bridges with attempt #2's parameters.
    val atMedia2 = tracker.onMediaActive(slot = 5, codec = "G722", clockRate = 16000)
    assertTrue(atMedia2.isReadyForFullGsmBridge)
    assertEquals(5, atMedia2.confSlot)
    assertEquals("G722", atMedia2.codecName)
    assertEquals(16000, atMedia2.clockRateHz)
  }
}
