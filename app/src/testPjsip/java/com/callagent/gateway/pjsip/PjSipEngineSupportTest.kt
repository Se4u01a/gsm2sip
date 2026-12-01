package com.callagent.gateway.pjsip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PjSipEngineSupportTest {

  @Test
  fun cancelableCallAttemptAbandonedBeforeExecutionPreventsCompletion() {
    val attempt = CancelableCallAttempt<String>()
    assertFalse(attempt.isAbandoned())

    // Caller times out before worker starts -> markAbandoned returns null, worker sees abandoned.
    assertNull(attempt.markAbandoned())
    assertTrue(attempt.isAbandoned())
    assertFalse(attempt.tryComplete("late-handle"))
    // Second markAbandoned is idempotent.
    assertNull(attempt.markAbandoned())
  }

  @Test
  fun cancelableCallAttemptAbandonedMidFlightFailsTryCompleteSoWorkerHangsUp() {
    val attempt = CancelableCallAttempt<String>()
    assertFalse(attempt.isAbandoned())

    // Worker starts makeCall(), caller times out concurrently.
    assertNull(attempt.markAbandoned())

    // Worker finishes makeCall() and tries to publish handle -> must fail so worker hangs up.
    assertFalse(attempt.tryComplete("orphan-handle"))
  }

  @Test
  fun cancelableCallAttemptCompletedRightBeforeTimeoutReturnsHandleToCallerForCleanup() {
    val attempt = CancelableCallAttempt<String>()
    assertTrue(attempt.tryComplete("completed-handle"))

    // Caller times out just after worker published handle -> markAbandoned hands it back for hangup.
    assertEquals("completed-handle", attempt.markAbandoned())
    assertTrue(attempt.isAbandoned())
    // Subsequent abandonment must not double-hangup.
    assertNull(attempt.markAbandoned())
  }

  @Test
  fun bidirectionalConfConnectTrackerReportsReadyOnlyAfterBothDirectionsSucceed() {
    val tracker = BidirectionalConfConnectTracker()
    tracker.begin(
      portId = 1,
      callSlot = 4,
      mediaIdx = 0,
      codecName = "PCMA",
      clockRateHz = 8000,
      reportedRateHz = 8000,
      isRemoteHold = false
    )
    assertTrue(tracker.hasPending())
    assertEquals(4, tracker.pendingSlot())

    // Unrelated slots are ignored.
    val (ignored, ignoredPending) = tracker.onConnectCompleted(srcSlot = 2, dstSlot = 9, status = 0)
    assertEquals(BidirectionalConfConnectTracker.StepResult.IGNORED, ignored)
    assertNull(ignoredPending)

    // Uplink completes with PJ_SUCCESS -> still PENDING.
    val (step1, pending1) = tracker.onConnectCompleted(
      srcSlot = 1,
      dstSlot = 4,
      status = BidirectionalConfConnectTracker.PJ_SUCCESS
    )
    assertEquals(BidirectionalConfConnectTracker.StepResult.PENDING, step1)
    assertNull(pending1)
    assertTrue(tracker.hasPending())

    // Metadata update in flight (e.g. re-INVITE hold flag) is preserved.
    assertTrue(
      tracker.updateIfSameSlot(
        callSlot = 4,
        mediaIdx = 0,
        codecName = "G722",
        clockRateHz = 16000,
        isRemoteHold = true
      )
    )

    // Downlink completes with PJ_EEXISTS -> READY with latest metadata!
    val (step2, readyPending) = tracker.onConnectCompleted(
      srcSlot = 4,
      dstSlot = 1,
      status = BidirectionalConfConnectTracker.PJ_EEXISTS
    )
    assertEquals(BidirectionalConfConnectTracker.StepResult.READY, step2)
    assertNotNull(readyPending)
    assertEquals("G722", readyPending!!.codecName)
    assertEquals(16000, readyPending.clockRateHz)
    assertTrue(readyPending.isRemoteHold)
    assertFalse(tracker.hasPending())
  }

  @Test
  fun bidirectionalConfConnectTrackerFailsAndReturnsDescriptorForRollbackOnError() {
    val tracker = BidirectionalConfConnectTracker()
    tracker.begin(
      portId = 1,
      callSlot = 5,
      mediaIdx = 0,
      codecName = "PCMA",
      clockRateHz = 8000,
      reportedRateHz = 8000,
      isRemoteHold = false
    )

    // First direction succeeds, second direction fails with PJ_EINVAL (70004).
    val (step1, _) = tracker.onConnectCompleted(srcSlot = 1, dstSlot = 5, status = 0)
    assertEquals(BidirectionalConfConnectTracker.StepResult.PENDING, step1)

    val (step2, failedPending) = tracker.onConnectCompleted(srcSlot = 5, dstSlot = 1, status = 70004)
    assertEquals(BidirectionalConfConnectTracker.StepResult.FAILED, step2)
    assertNotNull(failedPending)
    assertEquals(1, failedPending!!.portId)
    assertEquals(5, failedPending.callSlot)
    assertFalse(tracker.hasPending())

    // Subsequent stale completion after failure is ignored.
    val (step3, _) = tracker.onConnectCompleted(srcSlot = 5, dstSlot = 1, status = 0)
    assertEquals(BidirectionalConfConnectTracker.StepResult.IGNORED, step3)
  }

  @Test
  fun bidirectionalConfConnectTrackerClearDropsPendingStateOnDisconnect() {
    val tracker = BidirectionalConfConnectTracker()
    tracker.begin(
      portId = 1,
      callSlot = 3,
      mediaIdx = 0,
      codecName = "PCMA",
      clockRateHz = 8000,
      reportedRateHz = 8000,
      isRemoteHold = false
    )
    val cleared = tracker.clear()
    assertNotNull(cleared)
    assertEquals(3, cleared!!.callSlot)
    assertFalse(tracker.hasPending())
    assertEquals(-1, tracker.pendingSlot())
  }
}
