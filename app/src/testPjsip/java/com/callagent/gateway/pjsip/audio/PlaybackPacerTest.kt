package com.callagent.gateway.pjsip.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackPacerTest {

  @Test
  fun `prefills up to targetBufferedFrames then waits until hardware head advances`() {
    val pacer = PlaybackPacer(
      sampleRateHz = 8000,
      framesPerChunk = 160,
      trackBufferFrames = 800, // 100 ms
      targetBufferedFrames = 320 // 40 ms = 2 frames
    )
    assertEquals(320, pacer.targetBufferedFrames)

    // Frame 1: unplayed = 0 < 320 -> Write
    val d1 = pacer.poll(rawPlaybackHeadPosition = 0, nowNs = 0L)
    assertEquals(PlaybackPacer.Decision.WriteNextFrame(0L), d1)
    pacer.recordFramesWritten(160)

    // Frame 2: unplayed = 160 < 320 -> Write
    val d2 = pacer.poll(rawPlaybackHeadPosition = 0, nowNs = 1_000_000L)
    assertEquals(PlaybackPacer.Decision.WriteNextFrame(160L), d2)
    pacer.recordFramesWritten(160)

    // Buffer now has 320 unplayed == target -> Wait
    val d3 = pacer.poll(rawPlaybackHeadPosition = 0, nowNs = 2_000_000L)
    assertTrue("Expected Wait, got $d3", d3 is PlaybackPacer.Decision.Wait)
    val wait = d3 as PlaybackPacer.Decision.Wait
    assertEquals(320L, wait.unplayedFrames)
    assertTrue(wait.sleepMs >= PlaybackPacer.DEFAULT_MIN_IDLE_SLEEP_MS)

    // Head advances by 160 frames (20 ms played) -> unplayed = 160 < 320 -> Write
    val d4 = pacer.poll(rawPlaybackHeadPosition = 160, nowNs = 22_000_000L)
    assertEquals(PlaybackPacer.Decision.WriteNextFrame(160L), d4)
    val snap = pacer.snapshot()
    assertEquals(PlaybackPacer.PacingMode.HEAD_TRACKED, snap.mode)
    assertEquals(160L, snap.unplayedFrames)
    assertEquals(20L, snap.unplayedMs)
    assertEquals(1L, snap.headAdvances)
  }

  @Test
  fun `clamps targetBufferedFrames strictly below trackBufferFrames`() {
    val pacer = PlaybackPacer(
      sampleRateHz = 8000,
      framesPerChunk = 160,
      trackBufferFrames = 320,
      targetBufferedFrames = 480
    )
    assertEquals(160, pacer.targetBufferedFrames)
  }

  @Test
  fun `recommendedTargetFrames sizes deep-buffer track at or above minFrames and startThreshold`() {
    // SM6150 deep-buffer with API 31+ startThreshold lowered to minFrames (648)
    assertEquals(
      648,
      PlaybackPacer.recommendedTargetFrames(
        framesPerChunk = 160,
        minBufferFrames = 648,
        grantedBufferFrames = 800,
        startThresholdFrames = 648,
        lowLatency = false
      )
    )

    // SM6150 deep-buffer with full-buffer startThreshold (800, e.g. API < 31)
    assertEquals(
      800,
      PlaybackPacer.recommendedTargetFrames(
        framesPerChunk = 160,
        minBufferFrames = 648,
        grantedBufferFrames = 800,
        startThresholdFrames = 800,
        lowLatency = false
      )
    )

    // Very large deep buffer does not bloat target beyond minFrames/startThreshold
    assertEquals(
      648,
      PlaybackPacer.recommendedTargetFrames(
        framesPerChunk = 160,
        minBufferFrames = 648,
        grantedBufferFrames = 3200,
        startThresholdFrames = 648,
        lowLatency = false
      )
    )

    // Low-latency tracks stay at 40 ms (2 chunks) strictly below grantedBufferFrames
    assertEquals(
      320,
      PlaybackPacer.recommendedTargetFrames(
        framesPerChunk = 160,
        minBufferFrames = 160,
        grantedBufferFrames = 480,
        startThresholdFrames = 480,
        lowLatency = true
      )
    )
    assertEquals(
      160,
      PlaybackPacer.recommendedTargetFrames(
        framesPerChunk = 160,
        minBufferFrames = 160,
        grantedBufferFrames = 320,
        startThresholdFrames = 320,
        lowLatency = true
      )
    )
  }

  @Test
  fun `deep-buffer SM6150 pacer prefills past startThreshold and paces without stalling`() {
    val target = PlaybackPacer.recommendedTargetFrames(
      framesPerChunk = 160,
      minBufferFrames = 648,
      grantedBufferFrames = 800,
      startThresholdFrames = 648,
      lowLatency = false
    )
    val pacer = PlaybackPacer(
      sampleRateHz = 8000,
      framesPerChunk = 160,
      trackBufferFrames = 800,
      targetBufferedFrames = target,
      allowFullBufferTarget = true
    )
    assertEquals(648, pacer.targetBufferedFrames)

    // Prefill 5 chunks (800 frames >= startThreshold 648) immediately at t=0
    for (i in 0 until 5) {
      val expectedUnplayed = i * 160L
      assertEquals(
        PlaybackPacer.Decision.WriteNextFrame(expectedUnplayed),
        pacer.poll(rawPlaybackHeadPosition = 0, nowNs = i * 500_000L)
      )
      pacer.recordFramesWritten(160)
    }

    // Now at 800 unplayed >= 648 -> Wait
    val wait = pacer.poll(rawPlaybackHeadPosition = 0, nowNs = 5_000_000L)
    assertTrue("Expected Wait at 800 unplayed, got $wait", wait is PlaybackPacer.Decision.Wait)

    // Hardware starts immediately and advances by 160 frames (20 ms) -> unplayed = 640 < 648 -> Write
    val nextWrite = pacer.poll(rawPlaybackHeadPosition = 160, nowNs = 25_000_000L)
    assertEquals(PlaybackPacer.Decision.WriteNextFrame(640L), nextWrite)
    pacer.recordFramesWritten(160)

    val snap = pacer.snapshot()
    assertEquals(PlaybackPacer.PacingMode.HEAD_TRACKED, snap.mode)
    assertEquals(0L, snap.fallbackTransitions)
    assertEquals(800L, snap.unplayedFrames)
  }

  @Test
  fun `unwraps unsigned 32-bit playbackHeadPosition cleanly across 0xFFFFFFFF wrap`() {
    val pacer = PlaybackPacer(
      sampleRateHz = 8000,
      framesPerChunk = 160,
      trackBufferFrames = 800,
      targetBufferedFrames = 320
    )
    val startRaw = (0xFFFF_FF00L).toInt() // signed negative in Kotlin Int
    assertEquals(PlaybackPacer.Decision.WriteNextFrame(0L), pacer.poll(startRaw, 0L))
    pacer.recordFramesWritten(320)

    // Head advances by 0x240 (576 frames) wrapping past 0xFFFF_FFFF to 0x0000_0140.
    // Hardware is ahead of writtenFrames (underrun clamp keeps unplayed == 0).
    val wrappedRaw = 0x0000_0140
    val decision = pacer.poll(wrappedRaw, 40_000_000L)
    assertEquals(PlaybackPacer.Decision.WriteNextFrame(0L), decision)
    val snap = pacer.snapshot()
    assertEquals(576L, snap.unwrappedHeadFrames)
    assertEquals(576L, snap.writtenFrames)
    assertEquals(0L, snap.unplayedFrames)
  }

  @Test
  fun `falls back to monotonic 20ms wall-clock when playbackHeadPosition stalls and resumes on advance`() {
    val pacer = PlaybackPacer(
      sampleRateHz = 8000,
      framesPerChunk = 160,
      trackBufferFrames = 800,
      targetBufferedFrames = 320,
      headStallFallbackMs = 100L
    )

    // Fill 320 frames at t=0
    pacer.poll(0, 0L)
    pacer.recordFramesWritten(320)

    // Still waiting at t=50ms (below 100ms stall threshold)
    assertTrue(pacer.poll(0, 50_000_000L) is PlaybackPacer.Decision.Wait)
    assertEquals(PlaybackPacer.PacingMode.HEAD_TRACKED, pacer.snapshot().mode)

    // At t=100ms with head still 0 -> transitions to CLOCK_FALLBACK and emits WriteNextFrame(-1)
    val fallbackWrite = pacer.poll(0, 100_000_000L)
    assertEquals(PlaybackPacer.Decision.WriteNextFrame(-1L), fallbackWrite)
    val snap = pacer.snapshot()
    assertEquals(PlaybackPacer.PacingMode.CLOCK_FALLBACK, snap.mode)
    assertEquals(-1L, snap.unplayedFrames)
    assertEquals(-1L, snap.unplayedMs)
    assertEquals(1L, snap.fallbackTransitions)

    // At t=105ms -> Wait for remaining ~15ms (bounded by MAX_WAIT_SLICE_MS)
    val wait = pacer.poll(0, 105_000_000L)
    assertTrue(wait is PlaybackPacer.Decision.Wait)
    assertEquals(-1L, (wait as PlaybackPacer.Decision.Wait).unplayedFrames)
    assertEquals(PlaybackPacer.MAX_WAIT_SLICE_MS, wait.sleepMs)

    // At t=120ms -> next 20ms tick ready
    assertEquals(PlaybackPacer.Decision.WriteNextFrame(-1L), pacer.poll(0, 120_000_000L))
    pacer.recordFramesWritten(160)

    // Hardware head finally advances -> seamlessly returns to HEAD_TRACKED
    pacer.poll(320, 130_000_000L)
    assertEquals(PlaybackPacer.PacingMode.HEAD_TRACKED, pacer.snapshot().mode)
  }

  @Test
  fun `writeCompleteFrame finishes partial writes including sub-frame byte counts accurately`() {
    val pacer = PlaybackPacer(sampleRateHz = 8000, framesPerChunk = 160, trackBufferFrames = 800)
    // Stereo 8kHz frame = 640 bytes, bytesPerFrame = 4 (160 frames total)
    val chunks = ArrayDeque(listOf(202, 0, 198, 240)) // 202 + 198 + 240 = 640 bytes
    var nowNs = 0L
    val sleeps = mutableListOf<Long>()
    val calls = mutableListOf<Pair<Int, Int>>()

    val ok = pacer.writeCompleteFrame(
      byteCount = 640,
      bytesPerFrame = 4,
      nowNsProvider = { nowNs },
      sleepMsFn = { ms ->
        sleeps += ms
        nowNs += ms * 1_000_000L
      },
      isRunning = { true },
      writeChunk = { off, len ->
        calls += off to len
        chunks.removeFirst()
      }
    )

    assertTrue(ok)
    assertEquals(listOf(0 to 640, 202 to 438, 202 to 438, 400 to 240), calls)
    assertEquals(listOf(PlaybackPacer.DEFAULT_MIN_IDLE_SLEEP_MS), sleeps)
    val snap = pacer.snapshot()
    assertEquals(160L, snap.writtenFrames)
    assertEquals(2L, snap.partialWrites)
    assertEquals(0L, snap.writeErrors)
    assertEquals(0L, snap.writeTimeouts)
  }

  @Test
  fun `writeCompleteFrame pauses on error and times out without busy-spinning`() {
    val pacer = PlaybackPacer(sampleRateHz = 8000, framesPerChunk = 160, trackBufferFrames = 800)
    var nowNs = 0L
    val sleeps = mutableListOf<Long>()

    val errOk = pacer.writeCompleteFrame(
      byteCount = 320,
      bytesPerFrame = 2,
      nowNsProvider = { nowNs },
      sleepMsFn = { ms ->
        sleeps += ms
        nowNs += ms * 1_000_000L
      },
      isRunning = { true },
      writeChunk = { _, _ -> -3 } // ERROR_INVALID_OPERATION
    )
    assertFalse(errOk)
    assertEquals(listOf(PlaybackPacer.DEFAULT_ERROR_PAUSE_MS), sleeps)
    assertEquals(1L, pacer.snapshot().writeErrors)

    sleeps.clear()
    val timeoutOk = pacer.writeCompleteFrame(
      byteCount = 320,
      bytesPerFrame = 2,
      nowNsProvider = { nowNs },
      sleepMsFn = { ms ->
        sleeps += ms
        nowNs += ms * 1_000_000L
      },
      isRunning = { true },
      writeChunk = { _, _ -> 0 },
      deadlineMs = 10L
    )
    assertFalse(timeoutOk)
    assertEquals(1L, pacer.snapshot().writeTimeouts)
    assertTrue("Expected idle sleeps + final error pause", sleeps.size >= 5)
    assertEquals(PlaybackPacer.DEFAULT_ERROR_PAUSE_MS, sleeps.last())
  }
}
