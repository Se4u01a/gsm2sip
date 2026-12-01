package com.callagent.gateway.pjsip.audio

import android.Manifest
import android.app.AppOpsManager
import android.app.Application
import android.content.Context
import android.os.Process
import com.callagent.gateway.DeviceProfile
import com.callagent.gateway.gsm.GsmCallManager
import com.callagent.gateway.pjsip.PjSipNativeBridge
import com.callagent.gateway.rtp.CaptureSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class GsmAudioEngineLifecycleTest {

  private class CountingFramePipe(
    override val sampleRateHz: Int = 8000,
    override val generation: Int = 1,
    private val firstUplinkLatch: CountDownLatch? = null
  ) : AudioFramePipe {
    val uplinkPushes = AtomicInteger(0)

    override fun pushUplink(directBuf: ByteBuffer, byteCount: Int): Boolean {
      uplinkPushes.incrementAndGet()
      firstUplinkLatch?.countDown()
      return true
    }

    override fun popDownlink(directBuf: ByteBuffer, byteCount: Int): PjSipNativeBridge.DownlinkPopResult =
      PjSipNativeBridge.DownlinkPopResult(gotAudio = false, wasEmpty = true)

    override fun getQueueStats(): PjSipNativeBridge.PortStats {
      val zero = PjSipNativeBridge.QueueStats(0, 0, 0, 0, 0, 0)
      return PjSipNativeBridge.PortStats(zero, zero)
    }
  }

  private class FakeCaptureSource(
    override val name: String = "FAKE_VOICE_DOWNLINK",
    private val blockAfterFirstFrame: Boolean = false
  ) : CaptureSource {
    val started = AtomicBoolean(false)
    val closed = AtomicBoolean(false)
    val released = AtomicBoolean(false)
    val readCount = AtomicInteger(0)
    private val closeLatch = CountDownLatch(1)

    override fun start(): Boolean {
      started.set(true)
      return !closed.get()
    }

    override fun read(buf: ByteArray): Int {
      if (closed.get()) return -1
      val idx = readCount.incrementAndGet()
      if (idx == 1 || !blockAfterFirstFrame) {
        // Non-zero 16-bit PCM sample so rawCapRMS > 0.
        var i = 0
        while (i + 1 < buf.size) {
          buf[i] = 0x34
          buf[i + 1] = 0x12
          i += 2
        }
        if (!blockAfterFirstFrame) {
          try {
            closeLatch.await(5, TimeUnit.MILLISECONDS)
          } catch (_: InterruptedException) {
            return -1
          }
        }
        return if (closed.get()) -1 else buf.size
      }
      try {
        closeLatch.await(5, TimeUnit.SECONDS)
      } catch (_: InterruptedException) {
      }
      return -1
    }

    override fun close() {
      closed.set(true)
      closeLatch.countDown()
    }

    override fun release() {
      close()
      released.set(true)
    }
  }

  private fun testProfile(): DeviceProfile =
    DeviceProfile.generic().copy(
      mixerSetupCmd = "",
      mixerCaptureCmd = "",
      mixerIncallMusicCmd = "",
      incallMusicParam = "",
      halCallActiveVsids = emptyList(),
      halCallParams = emptyList(),
      halCallParamsRestore = emptyList(),
      audioRouteSettleDelayMs = 0L,
      audioStopSettleDelayMs = 0L,
      playbackLeaksIntoCapture = false,
      noiseGateThreshold = 0
    )

  @Test
  fun duplicateStopDuringSlowStartNotifiesAudioStoppedStrictlyOnceAfterTeardownFinishes() {
    val context = RuntimeEnvironment.getApplication()
    val initEntered = CountDownLatch(1)
    val releaseInit = CountDownLatch(1)
    val cleanupEntered = CountDownLatch(1)
    val releaseCleanup = CountDownLatch(1)
    val cleanupCompleted = AtomicBoolean(false)
    val stoppedCount = AtomicInteger(0)
    val stoppedBeforeCleanup = AtomicBoolean(false)
    val stoppedLatch = CountDownLatch(1)

    val engine = GsmAudioEngine(
      context = context,
      pipe = CountingFramePipe(),
      profile = testProfile(),
      initAudioOverride = {
        initEntered.countDown()
        try {
          releaseInit.await(3, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
          // stop() intentionally interrupts startThread during settle delay;
          // simulate hardware cleanup inside initAudio() still taking time.
          releaseInit.await(3, TimeUnit.SECONDS)
        }
        false
      },
      teardownCleanupHook = {
        cleanupEntered.countDown()
        releaseCleanup.await(3, TimeUnit.SECONDS)
        cleanupCompleted.set(true)
      }
    )
    engine.listener = object : GsmAudioEngine.Listener {
      override fun onAudioStopped() {
        if (!cleanupCompleted.get()) {
          stoppedBeforeCleanup.set(true)
        }
        stoppedCount.incrementAndGet()
        stoppedLatch.countDown()
      }
    }

    val starter = Thread({ engine.start() }, "Test-Start")
    starter.start()
    assertTrue("initAudioOverride did not start", initEntered.await(2, TimeUnit.SECONDS))

    // Two back-to-back stop() calls while start() is still blocked (same race as PjCallOrchestrator
    // calling stop() once on tearDown() and again on post-start check).
    engine.stop()
    engine.stop()
    engine.stop()

    // While initAudio() and teardownCleanupHook() are still running, onAudioStopped MUST NOT fire!
    Thread.sleep(60L)
    assertEquals("Duplicate stop() fired onAudioStopped before init/teardown finished", 0, stoppedCount.get())

    // Let initAudio() exit -> GSM-Stop reaches teardownCleanupHook.
    releaseInit.countDown()
    assertTrue("GSM-Stop did not reach cleanup hook", cleanupEntered.await(2, TimeUnit.SECONDS))

    // Another stop() while GSM-Stop is mid-cleanup must STILL not fire onAudioStopped early!
    engine.stop()
    Thread.sleep(60L)
    assertEquals("stop() during GSM-Stop cleanup fired onAudioStopped prematurely", 0, stoppedCount.get())

    // Complete cleanup -> onAudioStopped fires strictly once and strictly after cleanupCompleted == true.
    releaseCleanup.countDown()
    assertTrue("onAudioStopped did not fire after cleanup completed", stoppedLatch.await(2, TimeUnit.SECONDS))
    starter.join(2_000L)

    // Extra stop() after STOPPED must stay idempotent.
    engine.stop()
    Thread.sleep(40L)

    assertFalse("onAudioStopped was observed before hardware teardown completed", stoppedBeforeCleanup.get())
    assertEquals(1, stoppedCount.get())
  }

  @Test
  fun stopBeforeStartNotifiesOnceAndMakesSubsequentStartNoOp() {
    val context = RuntimeEnvironment.getApplication()
    val stoppedCount = AtomicInteger(0)
    val initCalled = AtomicBoolean(false)

    val engine = GsmAudioEngine(
      context = context,
      pipe = CountingFramePipe(),
      profile = testProfile(),
      initAudioOverride = {
        initCalled.set(true)
        true
      }
    )
    engine.listener = object : GsmAudioEngine.Listener {
      override fun onAudioStopped() {
        stoppedCount.incrementAndGet()
      }
    }

    engine.stop()
    engine.stop()
    assertEquals(1, stoppedCount.get())

    assertFalse(engine.start())
    assertFalse("start() after stop() must not call initAudio()", initCalled.get())
    assertEquals(1, stoppedCount.get())
  }

  @Test
  fun earlyCaptureStreamsFramesBeforeRouteSettleAndPlaybackInitFinish() {
    val context = RuntimeEnvironment.getApplication()
    val firstUplinkLatch = CountDownLatch(1)
    val pipe = CountingFramePipe(firstUplinkLatch = firstUplinkLatch)
    val fakeCapture = FakeCaptureSource()
    val captureRanBeforePlayback = AtomicBoolean(false)
    val settleWaitQuery = AtomicInteger(0)
    val stoppedLatch = CountDownLatch(1)
    val stoppedCount = AtomicInteger(0)

    val sm6150Like = testProfile().copy(
      primeCaptureBeforePlayback = true,
      audioRouteSettleDelayMs = 500L
    )

    val engine = GsmAudioEngine(
      context = context,
      pipe = pipe,
      profile = sm6150Like,
      openCaptureOverride = { fakeCapture to 8000 },
      routeSettleDelayProvider = { requested ->
        assertEquals(500L, requested)
        settleWaitQuery.incrementAndGet()
        40L
      },
      mixerSetupAwaitProvider = { GsmCallManager.MixerSetupWaitResult.COMPLETED },
      initPlaybackOverride = {
        // GSM-Capt MUST already be running and pushing live PCM frames BEFORE AudioTrack creation finishes!
        val gotFrameBeforePlayback = firstUplinkLatch.await(2, TimeUnit.SECONDS)
        captureRanBeforePlayback.set(gotFrameBeforePlayback && pipe.uplinkPushes.get() > 0)
        true
      }
    )
    engine.listener = object : GsmAudioEngine.Listener {
      override fun onAudioStopped() {
        stoppedCount.incrementAndGet()
        stoppedLatch.countDown()
      }
    }

    assertTrue("Engine failed to start", engine.start())
    assertTrue("GSM-Capt did not push uplink frames before initPlayback finished", captureRanBeforePlayback.get())
    assertEquals("Remaining route-settle delay must still be queried before AudioTrack", 1, settleWaitQuery.get())

    engine.stop()
    assertTrue("onAudioStopped did not fire", stoppedLatch.await(3, TimeUnit.SECONDS))
    assertTrue("Early capture source was not closed", fakeCapture.closed.get())
    assertTrue("Early capture source was not released", fakeCapture.released.get())
    assertEquals(1, stoppedCount.get())
  }

  @Test
  fun stopDuringPlaybackInitAfterEarlyCaptureReleasesCaptureBeforeNotifyingStopped() {
    val context = RuntimeEnvironment.getApplication()
    val firstUplinkLatch = CountDownLatch(1)
    val pipe = CountingFramePipe(firstUplinkLatch = firstUplinkLatch)
    val fakeCapture = FakeCaptureSource(blockAfterFirstFrame = true)
    val playbackEntered = CountDownLatch(1)
    val releasePlayback = CountDownLatch(1)
    val cleanupDone = AtomicBoolean(false)
    val stoppedBeforeRelease = AtomicBoolean(false)
    val stoppedCount = AtomicInteger(0)
    val stoppedLatch = CountDownLatch(1)

    val sm6150Like = testProfile().copy(
      primeCaptureBeforePlayback = true,
      audioRouteSettleDelayMs = 0L
    )

    val engine = GsmAudioEngine(
      context = context,
      pipe = pipe,
      profile = sm6150Like,
      openCaptureOverride = { fakeCapture to 8000 },
      initPlaybackOverride = {
        playbackEntered.countDown()
        try {
          releasePlayback.await(3, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
        }
        false
      },
      teardownCleanupHook = {
        cleanupDone.set(true)
      }
    )
    engine.listener = object : GsmAudioEngine.Listener {
      override fun onAudioStopped() {
        if (!fakeCapture.released.get() || !cleanupDone.get()) {
          stoppedBeforeRelease.set(true)
        }
        stoppedCount.incrementAndGet()
        stoppedLatch.countDown()
      }
    }

    val starter = Thread({ engine.start() }, "Test-EarlyCap-Start")
    starter.start()
    assertTrue("Early GSM-Capt did not push first frame", firstUplinkLatch.await(2, TimeUnit.SECONDS))
    assertTrue("initPlaybackOverride did not start", playbackEntered.await(2, TimeUnit.SECONDS))

    // Call stop() concurrently while initAudio() is blocked in playback init and GSM-Capt is live.
    engine.stop()
    engine.stop()
    releasePlayback.countDown()

    assertTrue("onAudioStopped did not fire", stoppedLatch.await(3, TimeUnit.SECONDS))
    starter.join(2_000L)

    assertTrue("Early capture must be closed on stop during init", fakeCapture.closed.get())
    assertTrue("Early capture must be released before onAudioStopped", fakeCapture.released.get())
    assertFalse("onAudioStopped fired before capture release and teardown hook completed", stoppedBeforeRelease.get())
    assertEquals(1, stoppedCount.get())
  }

  @Test
  fun isRecordAudioAllowedInProcessReflectsPermissionAndAppOpsState() {
    val app = RuntimeEnvironment.getApplication()
    val shadowApp = Shadows.shadowOf(app)
    val appOps = app.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
    val shadowAppOps = Shadows.shadowOf(appOps)

    // Without RECORD_AUDIO permission -> false (must fall back to RootShell grant).
    shadowApp.denyPermissions(Manifest.permission.RECORD_AUDIO)
    assertFalse(GsmAudioEngine.isRecordAudioAllowedInProcess(app))

    // With permission granted AND AppOps MODE_ALLOWED -> true (zero su fork fast-path).
    shadowApp.grantPermissions(Manifest.permission.RECORD_AUDIO)
    shadowAppOps.setMode(AppOpsManager.OPSTR_RECORD_AUDIO, Process.myUid(), app.packageName, AppOpsManager.MODE_ALLOWED)
    assertTrue(GsmAudioEngine.isRecordAudioAllowedInProcess(app))

    // With permission granted BUT AppOps revoked (MODE_IGNORED) -> false (triggers RootShell repair).
    shadowAppOps.setMode(AppOpsManager.OPSTR_RECORD_AUDIO, Process.myUid(), app.packageName, AppOpsManager.MODE_IGNORED)
    assertFalse(GsmAudioEngine.isRecordAudioAllowedInProcess(app))
  }

  @Test
  fun fatalPlaybackWorkerFailureReportsAudioErrorOnceWhileRunning() {
    // R4-03 regression: a terminal failure in GSM-Play after start() returns true
    // must notify listener.onAudioError() so the orchestrator tears down the call.
    val context = RuntimeEnvironment.getApplication()
    val errors = CopyOnWriteArrayList<String>()
    val errorLatch = CountDownLatch(1)
    val stoppedLatch = CountDownLatch(1)

    val engine = GsmAudioEngine(
      context = context,
      pipe = CountingFramePipe(),
      profile = testProfile(),
      initAudioOverride = { true },
      playbackLoopOverride = {
        throw IllegalStateException("AudioTrack.play failed: status -38")
      },
      reAssertAppOpsOverride = {},
      diagPostStartDelayMs = 5_000L
    )
    engine.listener = object : GsmAudioEngine.Listener {
      override fun onAudioError(error: String) {
        errors.add(error)
        errorLatch.countDown()
      }

      override fun onAudioStopped() {
        stoppedLatch.countDown()
      }
    }

    assertTrue(engine.start())
    assertTrue("Expected fatal playback error callback", errorLatch.await(2, TimeUnit.SECONDS))
    assertEquals(1, errors.size)
    assertTrue("Unexpected error text: ${errors[0]}", errors[0].contains("AudioTrack.play failed"))

    engine.stop()
    assertTrue("Expected onAudioStopped", stoppedLatch.await(2, TimeUnit.SECONDS))
  }

  @Test
  fun audioDiagFlagTogglesExtraDiagnosticTelemetryLiveWhilePreservingMandatoryAudioLine() {
    // R4-08 regression: audio_diag=false emits only mandatory AUDIO: lines; toggling
    // audioDiagEnabled=true mid-call adds AUDIO-DIAG: lines while preserving AUDIO:;
    // toggling back false stops AUDIO-DIAG: while keeping AUDIO:.
    val context = RuntimeEnvironment.getApplication()
    val emittedStats = CopyOnWriteArrayList<String>()
    val phase1Mandatory = CountDownLatch(2)
    val phase2Diag = CountDownLatch(1)
    val phase3Mandatory = AtomicInteger(0)
    val phase3Active = AtomicBoolean(false)
    val phase3Done = CountDownLatch(2)
    val stoppedLatch = CountDownLatch(1)

    val engine = GsmAudioEngine(
      context = context,
      pipe = CountingFramePipe(),
      profile = testProfile(),
      initAudioOverride = { true },
      playbackLoopOverride = {
        try {
          while (!Thread.currentThread().isInterrupted) {
            Thread.sleep(10L)
          }
        } catch (_: InterruptedException) {
        }
      },
      reAssertAppOpsOverride = {},
      diagPostStartDelayMs = 5L,
      diagFirstDelayMs = 10L,
      diagIntervalMs = 15L,
      initialAudioDiag = false
    )
    engine.listener = object : GsmAudioEngine.Listener {
      override fun onAudioStats(stats: String) {
        emittedStats.add(stats)
        if (stats.startsWith("AUDIO:")) {
          phase1Mandatory.countDown()
          if (phase3Active.get()) {
            phase3Mandatory.incrementAndGet()
            phase3Done.countDown()
          }
        } else if (stats.startsWith("AUDIO-DIAG:")) {
          phase2Diag.countDown()
        }
      }

      override fun onAudioStopped() {
        stoppedLatch.countDown()
      }
    }

    assertTrue(engine.start())
    try {
      // Phase 1: audioDiagEnabled=false -> mandatory AUDIO: present, zero AUDIO-DIAG:.
      assertTrue("Mandatory AUDIO: stats not emitted", phase1Mandatory.await(2, TimeUnit.SECONDS))
      assertTrue(
        "AUDIO-DIAG: must not appear when audioDiagEnabled=false: $emittedStats",
        emittedStats.none { it.startsWith("AUDIO-DIAG:") }
      )

      // Phase 2: enable live mid-call -> AUDIO-DIAG: appears alongside AUDIO:.
      engine.audioDiagEnabled = true
      assertTrue("AUDIO-DIAG: not emitted after enabling live", phase2Diag.await(2, TimeUnit.SECONDS))
      val diagLine = emittedStats.last { it.startsWith("AUDIO-DIAG:") }
      assertTrue(diagLine.contains("profile="))
      assertTrue(diagLine.contains("portRate=8000Hz"))
      assertTrue(diagLine.contains("volStep="))

      // Phase 3: disable live mid-call -> mandatory AUDIO: continues, no new AUDIO-DIAG:.
      engine.audioDiagEnabled = false
      Thread.sleep(25L) // let any in-flight tick finish
      val countAfterDisable = emittedStats.size
      phase3Active.set(true)
      assertTrue("Mandatory AUDIO: stopped after disabling audioDiag", phase3Done.await(2, TimeUnit.SECONDS))
      val tail = emittedStats.subList(countAfterDisable, emittedStats.size)
      assertTrue("Expected mandatory AUDIO: in tail: $tail", tail.any { it.startsWith("AUDIO:") })
      assertTrue("Unexpected AUDIO-DIAG: after disabling live: $tail", tail.none { it.startsWith("AUDIO-DIAG:") })
    } finally {
      engine.stop()
      assertTrue(stoppedLatch.await(2, TimeUnit.SECONDS))
    }
  }

  @Test
  fun stopReturnsImmediatelyEvenWhenCaptureCloseBlocksInAudioServer() {
    val context = RuntimeEnvironment.getApplication()
    val firstUplinkLatch = CountDownLatch(1)
    val pipe = CountingFramePipe(firstUplinkLatch = firstUplinkLatch)
    val closeEntered = CountDownLatch(1)
    val allowCloseReturn = CountDownLatch(1)
    val closeFinished = AtomicBoolean(false)
    val stoppedBeforeCloseFinished = AtomicBoolean(false)
    val stoppedCount = AtomicInteger(0)
    val stoppedLatch = CountDownLatch(1)

    val blockingCapture = object : CaptureSource {
      override val name: String = "BLOCKING_VOICE_DOWNLINK"
      private val closed = AtomicBoolean(false)
      val released = AtomicBoolean(false)
      private val readWait = CountDownLatch(1)

      override fun start(): Boolean = true

      override fun read(buf: ByteArray): Int {
        if (closed.get()) return -1
        buf[0] = 0x34
        buf[1] = 0x12
        if (firstUplinkLatch.count == 0L) {
          try {
            readWait.await(5, TimeUnit.SECONDS)
          } catch (_: InterruptedException) {
          }
          return -1
        }
        return buf.size
      }

      override fun close() {
        if (closed.compareAndSet(false, true)) {
          readWait.countDown()
          closeEntered.countDown()
          try {
            allowCloseReturn.await(3, TimeUnit.SECONDS)
          } catch (_: InterruptedException) {
          }
          closeFinished.set(true)
        }
      }

      override fun release() {
        close()
        released.set(true)
      }
    }

    val engine = GsmAudioEngine(
      context = context,
      pipe = pipe,
      profile = testProfile().copy(primeCaptureBeforePlayback = true, audioRouteSettleDelayMs = 0L),
      openCaptureOverride = { blockingCapture to 8000 },
      initPlaybackOverride = { true },
      playbackLoopOverride = {
        try {
          while (!Thread.currentThread().isInterrupted) {
            Thread.sleep(10L)
          }
        } catch (_: InterruptedException) {
        }
      },
      reAssertAppOpsOverride = {},
      diagPostStartDelayMs = 5_000L
    )
    engine.listener = object : GsmAudioEngine.Listener {
      override fun onAudioStopped() {
        if (!closeFinished.get() || !blockingCapture.released.get()) {
          stoppedBeforeCloseFinished.set(true)
        }
        stoppedCount.incrementAndGet()
        stoppedLatch.countDown()
      }
    }

    assertTrue(engine.start())
    assertTrue("Capture did not push first frame", firstUplinkLatch.await(2, TimeUnit.SECONDS))

    val t0Ns = System.nanoTime()
    engine.stop()
    val elapsedMs = (System.nanoTime() - t0Ns) / 1_000_000L

    assertTrue(
      "GsmAudioEngine.stop() must return immediately off caller thread (took ${elapsedMs}ms)",
      elapsedMs < 250L
    )
    assertTrue("GSM-Stop did not enter capture.close()", closeEntered.await(2, TimeUnit.SECONDS))
    assertEquals("onAudioStopped must not fire while capture.close() is still blocked", 0, stoppedCount.get())

    allowCloseReturn.countDown()
    assertTrue("onAudioStopped did not fire after capture.close() returned", stoppedLatch.await(2, TimeUnit.SECONDS))
    assertFalse("onAudioStopped fired before capture close/release completed", stoppedBeforeCloseFinished.get())
    assertEquals(1, stoppedCount.get())
  }
}
