package com.callagent.gateway.gsm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MixerCommandSerializerTest {

  @Test
  fun criticalSetupUnblocksAwaitBeforePostVerifyFinishes() {
    val serializer = GsmCallManager.MixerCommandSerializer("TestMixer-1")
    val verifyStarted = CountDownLatch(1)
    val releaseVerify = CountDownLatch(1)
    try {
      serializer.scheduleSetup(
        delayMs = 10L,
        setupRequired = true,
        setupAction = { true },
        postVerify = {
          verifyStarted.countDown()
          releaseVerify.await(3, TimeUnit.SECONDS)
        }
      )

      // Must return COMPLETED immediately after setupAction(), without waiting for slow postVerify().
      val result = serializer.awaitSetup(timeoutMs = 1_000L)
      assertEquals(GsmCallManager.MixerSetupWaitResult.COMPLETED, result)
      assertTrue("postVerify should still be running asynchronously", verifyStarted.await(1, TimeUnit.SECONDS))
    } finally {
      releaseVerify.countDown()
      serializer.shutdown()
    }
  }

  @Test
  fun serializesSetupCallCommandsAndRestoreInStrictFifoOrderAndSkipsStaleCommands() {
    val serializer = GsmCallManager.MixerCommandSerializer("TestMixer-2")
    val events = CopyOnWriteArrayList<String>()
    val setupEntered = CountDownLatch(1)
    val releaseSetup = CountDownLatch(1)
    val restoreDone = CountDownLatch(1)
    try {
      val gen1 = serializer.scheduleSetup(
        delayMs = 0L,
        setupRequired = true,
        setupAction = {
          events.add("setup-start")
          setupEntered.countDown()
          releaseSetup.await(3, TimeUnit.SECONDS)
          events.add("setup-end")
          true
        }
      )
      assertTrue(setupEntered.await(2, TimeUnit.SECONDS))

      // Enqueue a call-scoped command while setup is still running -> must wait behind setup.
      serializer.submitCallCommand(gen1) { events.add("call-cmd-1") }
      releaseSetup.countDown()
      assertEquals(GsmCallManager.MixerSetupWaitResult.COMPLETED, serializer.awaitSetup(2_000L))

      // Schedule restore -> bumps generation so any subsequent gen1 command is skipped.
      serializer.scheduleRestore {
        events.add("restore-1")
        restoreDone.countDown()
      }
      serializer.submitCallCommand(gen1) { events.add("stale-call-cmd") }

      assertTrue(restoreDone.await(2, TimeUnit.SECONDS))
      // Ensure queued stale command had time to be discarded if it were ever going to run.
      val fence = CountDownLatch(1)
      val gen2 = serializer.scheduleSetup(
        delayMs = 0L,
        setupRequired = false,
        setupAction = {
          fence.countDown()
          true
        }
      )
      assertTrue(gen2 > gen1)
      assertTrue(fence.await(2, TimeUnit.SECONDS))

      assertEquals(listOf("setup-start", "setup-end", "call-cmd-1", "restore-1"), events)
    } finally {
      releaseSetup.countDown()
      serializer.shutdown()
    }
  }

  @Test
  fun restoreCancelsPendingDelayedSetupAndPreventsDelayedSetupFromRunningAfterRestore() {
    val serializer = GsmCallManager.MixerCommandSerializer("TestMixer-3")
    val setupRan = AtomicBoolean(false)
    val restoreDone = CountDownLatch(1)
    try {
      serializer.scheduleSetup(
        delayMs = 250L,
        setupRequired = true,
        setupAction = {
          setupRan.set(true)
          true
        }
      )

      // Call ends before delayed setup fires -> cancel delayed setup and run restore.
      serializer.scheduleRestore {
        restoreDone.countDown()
      }
      assertTrue(restoreDone.await(2, TimeUnit.SECONDS))
      // Wait past the original 250 ms delay to confirm canceled setup never executes.
      Thread.sleep(320L)
      assertFalse("Delayed setup must not run after restore canceled it", setupRan.get())
    } finally {
      serializer.shutdown()
    }
  }

  @Test
  fun reportsTimedOutAndFailedWaitResultsExplicitly() {
    val serializer = GsmCallManager.MixerCommandSerializer("TestMixer-4")
    val releaseSlow = CountDownLatch(1)
    try {
      serializer.scheduleSetup(
        delayMs = 0L,
        setupRequired = true,
        setupAction = {
          releaseSlow.await(3, TimeUnit.SECONDS)
          false
        }
      )

      // Short timeout reports TIMED_OUT while setup is still in flight.
      assertEquals(GsmCallManager.MixerSetupWaitResult.TIMED_OUT, serializer.awaitSetup(timeoutMs = 30L))

      // Once setup returns false, awaitSetup reports FAILED.
      releaseSlow.countDown()
      assertEquals(GsmCallManager.MixerSetupWaitResult.FAILED, serializer.awaitSetup(timeoutMs = 2_000L))
    } finally {
      releaseSlow.countDown()
      serializer.shutdown()
    }
  }

  @Test
  fun delayedCallCommandDoesNotBlockImmediateSetupAndIsCanceledOnRestore() {
    val serializer = GsmCallManager.MixerCommandSerializer("TestMixer-5")
    val delayedPassRan = CountDownLatch(1)
    val canceledPassRan = AtomicBoolean(false)
    val restoreDone = CountDownLatch(1)
    try {
      val gen1 = serializer.scheduleSetup(
        delayMs = 0L,
        setupRequired = true,
        setupAction = { true }
      )
      serializer.scheduleDelayedCallCommand(gen1, delayMs = 60L) {
        delayedPassRan.countDown()
      }

      // Immediate setup must unblock awaitSetup() without waiting for the delayed volume pass.
      assertEquals(GsmCallManager.MixerSetupWaitResult.COMPLETED, serializer.awaitSetup(timeoutMs = 1_000L))
      assertTrue(
        "Delayed post-route pass did not execute while call remained active",
        delayedPassRan.await(1, TimeUnit.SECONDS)
      )

      // On the next call, restoreAudio() before delay expires must cancel the pending pass.
      val gen2 = serializer.scheduleSetup(
        delayMs = 0L,
        setupRequired = true,
        setupAction = { true }
      )
      serializer.scheduleDelayedCallCommand(gen2, delayMs = 200L) {
        canceledPassRan.set(true)
      }
      assertEquals(GsmCallManager.MixerSetupWaitResult.COMPLETED, serializer.awaitSetup(timeoutMs = 1_000L))
      serializer.scheduleRestore {
        restoreDone.countDown()
      }
      assertTrue(restoreDone.await(1, TimeUnit.SECONDS))
      Thread.sleep(260L)
      assertFalse("Delayed post-route pass must be canceled by scheduleRestore()", canceledPassRan.get())
    } finally {
      serializer.shutdown()
    }
  }

  @Test
  fun remainingRouteSettleDelaySubtractsElapsedTimeAndHandlesEdgeCases() {
    val baseNs = 10_000_000_000L
    // Disabled settle delay -> always 0.
    assertEquals(0L, GsmCallManager.computeRemainingRouteSettleDelayMs(0L, baseNs, baseNs))
    // Unconfigured timestamp -> conservatively returns full settleDelayMs.
    assertEquals(500L, GsmCallManager.computeRemainingRouteSettleDelayMs(500L, 0L, baseNs))
    // Zero elapsed -> full settleDelayMs.
    assertEquals(500L, GsmCallManager.computeRemainingRouteSettleDelayMs(500L, baseNs, baseNs))
    // 220 ms elapsed -> 280 ms remaining.
    assertEquals(280L, GsmCallManager.computeRemainingRouteSettleDelayMs(500L, baseNs, baseNs + 220_000_000L))
    // Exact boundary / past settle window -> 0 ms remaining.
    assertEquals(0L, GsmCallManager.computeRemainingRouteSettleDelayMs(500L, baseNs, baseNs + 500_000_000L))
    assertEquals(0L, GsmCallManager.computeRemainingRouteSettleDelayMs(500L, baseNs, baseNs + 900_000_000L))
    // Negative delta (unexpected clock skew) -> conservatively returns full settleDelayMs.
    assertEquals(500L, GsmCallManager.computeRemainingRouteSettleDelayMs(500L, baseNs, baseNs - 50_000_000L))
  }
}
