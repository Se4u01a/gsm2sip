package com.callagent.gateway.sip.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RtpInactivityMonitorTest {

  @Test
  fun doesNotTimeoutBeforeArmed() {
    val monitor = RtpInactivityMonitor(timeoutMs = 30_000L)
    assertFalse(monitor.evaluate(rxPackets = 0L, nowMs = 0L))
    assertFalse(monitor.evaluate(rxPackets = 0L, nowMs = 60_000L))
  }

  @Test
  fun staysAliveWhileIncomingRtpPacketsAdvance() {
    val monitor = RtpInactivityMonitor(timeoutMs = 30_000L)
    monitor.arm(nowMs = 1_000L)

    assertFalse(monitor.evaluate(rxPackets = 50L, nowMs = 10_000L))
    assertFalse(monitor.evaluate(rxPackets = 150L, nowMs = 35_000L))
    assertFalse(monitor.evaluate(rxPackets = 151L, nowMs = 64_999L))
    // 29_999 ms since last packet at 64_999 -> still alive
    assertFalse(monitor.evaluate(rxPackets = 151L, nowMs = 94_998L))
    // 30_000 ms since last packet -> times out
    assertTrue(monitor.evaluate(rxPackets = 151L, nowMs = 94_999L))
  }

  @Test
  fun timesOutAfter30SecondsWhenZeroRtpPacketsEverArrive() {
    val monitor = RtpInactivityMonitor(timeoutMs = 30_000L)
    monitor.arm(nowMs = 5_000L)

    assertFalse(monitor.evaluate(rxPackets = 0L, nowMs = 15_000L))
    assertFalse(monitor.evaluate(rxPackets = 0L, nowMs = 34_999L))
    assertTrue(monitor.evaluate(rxPackets = 0L, nowMs = 35_000L))
  }

  @Test
  fun holdPausesTimeoutIndefinitelyAndResumeGrantsFreshWindow() {
    val monitor = RtpInactivityMonitor(timeoutMs = 30_000L)
    monitor.arm(nowMs = 0L)

    // 25 s without packets, then remote puts call on hold.
    assertFalse(monitor.evaluate(rxPackets = 10L, nowMs = 1_000L))
    assertFalse(monitor.evaluate(rxPackets = 10L, nowMs = 26_000L))
    monitor.setHold(true, nowMs = 26_000L)

    // 10 minutes on hold with zero RTP must NEVER fire timeout.
    assertFalse(monitor.evaluate(rxPackets = 10L, nowMs = 60_000L))
    assertFalse(monitor.evaluate(rxPackets = 10L, nowMs = 600_000L))

    // Resume at t=600_000 -> fresh 30 s grace window starts!
    monitor.setHold(false, nowMs = 600_000L)
    assertFalse(monitor.evaluate(rxPackets = 10L, nowMs = 629_999L))
    assertTrue(monitor.evaluate(rxPackets = 10L, nowMs = 630_000L))
  }

  @Test
  fun mohPacketsDuringHoldDoNotResetPostResumeTimeout() {
    val monitor = RtpInactivityMonitor(timeoutMs = 30_000L)
    monitor.arm(nowMs = 0L)
    assertFalse(monitor.evaluate(rxPackets = 10L, nowMs = 2_000L))

    monitor.setHold(true, nowMs = 10_000L)
    // Remote plays music-on-hold (RTP packets keep arriving during hold).
    assertFalse(monitor.evaluate(rxPackets = 500L, nowMs = 60_000L))
    assertFalse(monitor.evaluate(rxPackets = 1_000L, nowMs = 120_000L))

    // Resume at t=120_000, then RTP stalls completely at 1_000.
    monitor.setHold(false, nowMs = 120_000L)
    assertFalse(monitor.evaluate(rxPackets = 1_000L, nowMs = 149_999L))
    assertTrue(monitor.evaluate(rxPackets = 1_000L, nowMs = 150_000L))
  }

  @Test
  fun mohPacketsNotPolledDuringHoldRebaselineOnResumeSoPostResumeTimeoutIsNotExtended() {
    val monitor = RtpInactivityMonitor(timeoutMs = 30_000L)
    monitor.arm(nowMs = 0L)
    assertFalse(monitor.evaluate(rxPackets = 50L, nowMs = 2_000L))

    // Remote puts call on hold and streams MOH up to rxPackets = 250 without watchdog polling.
    monitor.setHold(true, nowMs = 5_000L)

    // Resume at t=20_000 passes currentRxPackets = 250 as baseline.
    monitor.setHold(false, nowMs = 20_000L, currentRxPackets = 250L)
    // First post-resume tick at t=25_000 still sees 250 -> must NOT advance lastActivityMs to 25_000!
    assertFalse(monitor.evaluate(rxPackets = 250L, nowMs = 25_000L))
    assertFalse(monitor.evaluate(rxPackets = 250L, nowMs = 49_999L))
    // Must time out at exact resume + 30_000 = 50_000 (not 55_000).
    assertTrue(monitor.evaluate(rxPackets = 250L, nowMs = 50_000L))
  }

  @Test
  fun streamCounterResetAfterReInviteTreatedAsFreshActivity() {
    val monitor = RtpInactivityMonitor(timeoutMs = 30_000L)
    monitor.arm(nowMs = 0L)
    assertFalse(monitor.evaluate(rxPackets = 500L, nowMs = 10_000L))
    // 25 s later, re-INVITE recreates PJMEDIA stream and rxPackets resets to 0.
    assertFalse(monitor.evaluate(rxPackets = 0L, nowMs = 35_000L))
    // Fresh 30 s window from 35_000 -> alive at 64_999, times out at 65_000.
    assertFalse(monitor.evaluate(rxPackets = 0L, nowMs = 64_999L))
    assertTrue(monitor.evaluate(rxPackets = 0L, nowMs = 65_000L))
  }

  @Test
  fun armedInitiallyOnHoldDoesNotTimeoutUntilResumed() {
    val monitor = RtpInactivityMonitor(timeoutMs = 30_000L)
    monitor.arm(nowMs = 1_000L, initialOnHold = true)
    assertFalse(monitor.evaluate(rxPackets = 0L, nowMs = 120_000L))

    monitor.setHold(false, nowMs = 120_000L)
    assertFalse(monitor.evaluate(rxPackets = 0L, nowMs = 149_999L))
    assertTrue(monitor.evaluate(rxPackets = 0L, nowMs = 150_000L))
  }
}
