package com.callagent.gateway.pjsip.audio

import android.app.Application
import com.callagent.gateway.DeviceProfile
import com.callagent.gateway.pjsip.PjSipNativeBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class GsmAudioEngineLifecycleTest {

  private class NoOpFramePipe(
    override val sampleRateHz: Int = 8000,
    override val generation: Int = 1
  ) : AudioFramePipe {
    override fun pushUplink(directBuf: ByteBuffer, byteCount: Int): Boolean = true

    override fun popDownlink(directBuf: ByteBuffer, byteCount: Int): PjSipNativeBridge.DownlinkPopResult =
      PjSipNativeBridge.DownlinkPopResult(gotAudio = false, wasEmpty = true)

    override fun getQueueStats(): PjSipNativeBridge.PortStats {
      val zero = PjSipNativeBridge.QueueStats(0, 0, 0, 0, 0, 0)
      return PjSipNativeBridge.PortStats(zero, zero)
    }
  }

  private fun testProfile(): DeviceProfile =
    DeviceProfile.generic().copy(
      incallMusicParam = "",
      halCallParams = emptyList(),
      halCallParamsRestore = emptyList(),
      audioRouteSettleDelayMs = 0L,
      audioStopSettleDelayMs = 0L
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
      pipe = NoOpFramePipe(),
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
      pipe = NoOpFramePipe(),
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
}
