package com.callagent.gateway.pjsip

import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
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

  @Test
  fun pjsipLogConfigDeliversLevel4SipWireTracesAndClassifierRecognizesRxTxDumps() {
    // R4-05 regression: PJSIP 2.18 pjsua_core.c::log_writer drops PJ_LOG(4, ...) SIP RX/TX
    // dumps before calling GatewayLogWriter if consoleLevel < 4.
    assertTrue("PJSIP_LOG_LEVEL must be >= 4", PjSipEngine.PJSIP_LOG_LEVEL >= 4L)
    assertTrue("PJSIP_CONSOLE_LEVEL must be >= 4", PjSipEngine.PJSIP_CONSOLE_LEVEL >= 4L)

    assertTrue(
      PjSipEngine.isSipWireTrace(
        "TX 580 bytes Request msg REGISTER/cseq=1 (tdta0x1234) to UDP 172.16.10.113:5160:\nREGISTER sip:172.16.10.113 SIP/2.0"
      )
    )
    assertTrue(
      PjSipEngine.isSipWireTrace(
        "RX 412 bytes Response msg 200/REGISTER/cseq=1 (rdata0x5678) from UDP 172.16.10.113:5160:\nSIP/2.0 200 OK"
      )
    )
    assertTrue(PjSipEngine.isSipWireTrace("--begin msg--\nINVITE sip:100@172.16.10.113 SIP/2.0"))
    assertFalse(PjSipEngine.isSipWireTrace("pjsua_core.c  PJSUA state changed: INIT --> STARTING"))
  }

  @Test
  fun slowDnsRefreshDoesNotBlockSipControlThread() {
    val dnsStarted = CountDownLatch(1)
    val releaseDns = CountDownLatch(1)
    val sinkUpdates = CopyOnWriteArrayList<List<String>>()
    val updatedLatch = CountDownLatch(1)

    val engine = PjSipEngine(
      dnsResolver = {
        dnsStarted.countDown()
        releaseDns.await(5, TimeUnit.SECONDS)
        listOf("172.16.10.200")
      },
      allowedIpsSink = { ips ->
        sinkUpdates.add(ips)
        updatedLatch.countDown()
      }
    )

    try {
      assertTrue(engine.refreshAllowedServerIpsAsync("pbx.example.com", "test-slow"))
      assertTrue("DNS lookup should start on sip-dns", dnsStarted.await(2, TimeUnit.SECONDS))

      // While DNS is blocked, sip-control MUST execute call-control tasks immediately.
      val controlRan = CountDownLatch(1)
      val controlThreadName = AtomicReference<String>()
      val startMs = System.currentTimeMillis()
      assertTrue(
        engine.runOnControlForTesting {
          controlThreadName.set(Thread.currentThread().name)
          controlRan.countDown()
        }
      )
      assertTrue("sip-control must not be blocked by DNS", controlRan.await(500, TimeUnit.MILLISECONDS))
      assertTrue("sip-control took too long", System.currentTimeMillis() - startMs < 500L)
      assertEquals("sip-control", controlThreadName.get())

      releaseDns.countDown()
      assertTrue("Resolved IPs should reach sink once DNS finishes", updatedLatch.await(2, TimeUnit.SECONDS))
      assertEquals(listOf(listOf("172.16.10.200")), sinkUpdates)
    } finally {
      releaseDns.countDown()
      engine.stop()
    }
  }

  @Test
  fun failedDnsNeverInsertsRawHostnameAndFailoverUpdatesAllowedIps() {
    val dnsCalls = AtomicInteger(0)
    val currentAnswer = AtomicReference<List<String>>(emptyList())
    val sinkUpdates = CopyOnWriteArrayList<List<String>>()
    val firstResolveLatch = CountDownLatch(1)
    val failoverLatch = CountDownLatch(1)

    val engine = PjSipEngine(
      dnsResolver = {
        dnsCalls.incrementAndGet()
        currentAnswer.get()
      },
      allowedIpsSink = { ips ->
        sinkUpdates.add(ips)
        if (ips == listOf("172.16.10.113")) firstResolveLatch.countDown()
        if (ips == listOf("172.16.10.114")) failoverLatch.countDown()
      },
      dnsRetryDelayMs = 60_000L
    )

    try {
      // Failed DNS for a hostname MUST return empty list (not raw hostname) and resolved=false.
      val (failedIps, failedOk) = engine.resolveServerIpsBounded("pbx.example.com")
      assertFalse(failedOk)
      assertTrue("Raw hostname must never enter allowlist: $failedIps", failedIps.isEmpty())

      // IP literal (including IPv6 with scope) bypasses DNS completely.
      val callsBeforeLiteral = dnsCalls.get()
      val (literalIps, literalOk) = engine.resolveServerIpsBounded("[fe80::1%wlan0]")
      assertTrue(literalOk)
      assertEquals(listOf("fe80::1"), literalIps)
      assertEquals("IP literal must not invoke DNS resolver", callsBeforeLiteral, dnsCalls.get())

      // First DNS recovery updates allowlist.
      currentAnswer.set(listOf("172.16.10.113"))
      assertTrue(engine.refreshAllowedServerIpsAsync("pbx.example.com", "reg-ok"))
      assertTrue(firstResolveLatch.await(2, TimeUnit.SECONDS))

      // Subsequent DNS failover to a new IP updates allowlist again (BUG-05).
      currentAnswer.set(listOf("172.16.10.114"))
      assertTrue(engine.refreshAllowedServerIpsAsync("pbx.example.com", "reg-ok"))
      assertTrue(failoverLatch.await(2, TimeUnit.SECONDS))
      assertEquals(listOf(listOf("172.16.10.113"), listOf("172.16.10.114")), sinkUpdates)
    } finally {
      engine.stop()
    }
  }
}
