package com.callagent.gateway.pjsip.audio

/**
 * Playback pacing controller for Android [android.media.AudioTrack] consuming
 * from a non-blocking SPSC [com.callagent.gateway.pjsip.PjSipNativeBridge] downlink queue.
 *
 * Why this exists (Stage 2 requirement):
 * Unlike the legacy network-paced jitter buffer, PJSIP's downlink FrameQueue returns
 * immediately. Writing frames to AudioTrack without pacing can either add unnecessary
 * latency on low-latency tracks or busy-spin on write errors. Conversely, holding a
 * deep-buffer AudioTrack (e.g. SM6150 `incall_music_uplink`, `minFrames=648`,
 * `grantedFrames=800`) below its `minBufferFrames` / `startThresholdInFrames` prevents
 * AudioFlinger from starting playback (`playbackHeadPosition` stalls at 0) and causes
 * repeated underruns.
 *
 * Strategy:
 * 1. Read AudioTrack's 32-bit `playbackHeadPosition` as **unsigned** and unwrap to 64-bit.
 * 2. Compute `unplayedFrames = writtenFrames - unwrappedHead`.
 * 3. Only pop & write the next 20 ms frame when `unplayedFrames < targetBufferedFrames`
 *    (default 40 ms = 2 frames on low-latency tracks; sized >= `minFrames`/`startThreshold`
 *    on deep-buffer tracks via [recommendedTargetFrames]).
 * 4. Complete partial non-blocking writes instead of silently dropping frame remainders.
 * 5. Always sleep briefly when full, stalled, or on write error (zero busy-spin).
 * 6. If `playbackHeadPosition` stalls on a quirky HAL (no advance for >= [headStallFallbackMs]
 *    after filling >= target), transparently fall back to monotonic 20 ms wall-clock pacing
 *    and seamlessly return to head-based pacing if the counter resumes advancing.
 */
class PlaybackPacer(
  val sampleRateHz: Int,
  val framesPerChunk: Int = sampleRateHz / 50, // 20 ms: 160 @ 8k, 320 @ 16k
  val trackBufferFrames: Int = framesPerChunk * 5, // e.g. 100 ms deep buffer
  targetBufferedFrames: Int = framesPerChunk * 2, // 40 ms reserve
  private val headStallFallbackMs: Long = DEFAULT_HEAD_STALL_FALLBACK_MS,
  private val minIdleSleepMs: Long = DEFAULT_MIN_IDLE_SLEEP_MS,
  private val errorPauseMs: Long = DEFAULT_ERROR_PAUSE_MS,
  allowFullBufferTarget: Boolean = false
) {

  enum class PacingMode {
    HEAD_TRACKED,
    CLOCK_FALLBACK
  }

  sealed class Decision {
    /** Ready to pop one 20 ms frame from downlink queue and write it to AudioTrack. */
    data class WriteNextFrame(val unplayedFrames: Long) : Decision()

    /** AudioTrack already holds >= target reserve; sleep [sleepMs] ms before re-checking. */
    data class Wait(val sleepMs: Long, val unplayedFrames: Long) : Decision()
  }

  data class Stats(
    val mode: PacingMode,
    /** Unplayed frames in AudioTrack (-1 when in [PacingMode.CLOCK_FALLBACK] with stalled head). */
    val unplayedFrames: Long,
    /** Unplayed audio duration in ms (-1 when in [PacingMode.CLOCK_FALLBACK] with stalled head). */
    val unplayedMs: Long,
    val targetBufferedFrames: Int,
    val trackBufferFrames: Int,
    val writtenFrames: Long,
    val unwrappedHeadFrames: Long,
    val headAdvances: Long,
    val fallbackTransitions: Long,
    val partialWrites: Long,
    val writeErrors: Long,
    val writeTimeouts: Long
  )

  val targetBufferedFrames: Int = computeEffectiveTarget(
    requestedTarget = targetBufferedFrames,
    framesPerChunk = framesPerChunk,
    trackBufferFrames = trackBufferFrames,
    allowFullBufferTarget = allowFullBufferTarget
  )

  private val frameDurationNs: Long =
    (framesPerChunk.toLong() * 1_000_000_000L) / sampleRateHz.toLong()

  private var initialized: Boolean = false
  private var lastRawHeadU32: Long = 0L
  private var unwrappedHeadFrames: Long = 0L
  private var writtenFrames: Long = 0L
  private var lastHeadAdvanceNs: Long = 0L
  private var mode: PacingMode = PacingMode.HEAD_TRACKED
  private var nextClockTickNs: Long = 0L

  private var headAdvances: Long = 0L
  private var fallbackTransitions: Long = 0L
  private var partialWrites: Long = 0L
  private var writeErrors: Long = 0L
  private var writeTimeouts: Long = 0L

  /**
   * Evaluate whether to write the next 20 ms frame now or wait, given the latest
   * signed 32-bit [rawPlaybackHeadPosition] from `AudioTrack.getPlaybackHeadPosition()`
   * and current monotonic [nowNs] (`System.nanoTime()`).
   */
  fun poll(rawPlaybackHeadPosition: Int, nowNs: Long): Decision {
    val rawU32 = rawPlaybackHeadPosition.toLong() and 0xFFFF_FFFFL
    if (!initialized) {
      initialized = true
      lastRawHeadU32 = rawU32
      unwrappedHeadFrames = 0L
      lastHeadAdvanceNs = nowNs
      nextClockTickNs = nowNs
    } else {
      val delta = (rawU32 - lastRawHeadU32) and 0xFFFF_FFFFL
      if (delta in 1L until 0x8000_0000L) {
        unwrappedHeadFrames += delta
        lastRawHeadU32 = rawU32
        lastHeadAdvanceNs = nowNs
        headAdvances++
        // If hardware played past our written cursor (underrun) or resumed after fallback,
        // clamp writtenFrames so unplayedFrames stays non-negative and accurate.
        if (unwrappedHeadFrames > writtenFrames) {
          writtenFrames = unwrappedHeadFrames
        }
        if (mode == PacingMode.CLOCK_FALLBACK) {
          // Resync written cursor against the real hardware head (capped at trackBufferFrames).
          val maxPlausibleUnplayed = trackBufferFrames.toLong().coerceAtLeast(targetBufferedFrames.toLong())
          if (writtenFrames - unwrappedHeadFrames > maxPlausibleUnplayed) {
            writtenFrames = unwrappedHeadFrames + targetBufferedFrames.toLong()
          }
          mode = PacingMode.HEAD_TRACKED
        }
      }
    }

    val unplayed = (writtenFrames - unwrappedHeadFrames).coerceAtLeast(0L)

    // Detect stalled playbackHeadPosition once enough data has been written to start playback.
    if (mode == PacingMode.HEAD_TRACKED && unplayed >= targetBufferedFrames) {
      val stalledMs = (nowNs - lastHeadAdvanceNs) / 1_000_000L
      if (stalledMs >= headStallFallbackMs) {
        mode = PacingMode.CLOCK_FALLBACK
        fallbackTransitions++
        nextClockTickNs = nowNs
      }
    }

    if (mode == PacingMode.CLOCK_FALLBACK) {
      val remainingNs = nextClockTickNs - nowNs
      if (remainingNs <= 0L) {
        // Advance monotonic schedule; snap forward if we fell more than 3 frames behind.
        nextClockTickNs = if (nowNs - nextClockTickNs > frameDurationNs * 3L) {
          nowNs + frameDurationNs
        } else {
          nextClockTickNs + frameDurationNs
        }
        return Decision.WriteNextFrame(-1L)
      }
      val waitMs = ((remainingNs + 999_999L) / 1_000_000L)
        .coerceIn(minIdleSleepMs, MAX_WAIT_SLICE_MS)
      return Decision.Wait(waitMs, -1L)
    }

    if (unplayed < targetBufferedFrames) {
      return Decision.WriteNextFrame(unplayed)
    }

    // Compute how long until unplayed drops below targetBufferedFrames (bounded slice).
    val excessFrames = (unplayed - targetBufferedFrames) + 1L
    val estimatedMs = (excessFrames * 1000L) / sampleRateHz.toLong()
    val waitMs = estimatedMs.coerceIn(minIdleSleepMs, MAX_WAIT_SLICE_MS)
    return Decision.Wait(waitMs, unplayed)
  }

  /** Record frames actually accepted by AudioTrack (may be called incrementally on partial writes). */
  fun recordFramesWritten(frames: Long) {
    if (frames > 0L) {
      writtenFrames += frames
    }
  }

  /**
   * Write a complete [byteCount]-byte buffer using a non-blocking [writeChunk] callback,
   * finishing any partial writes up to [deadlineMs] without silently discarding remainders.
   *
   * Returns true if the entire frame was written, false on write error or timeout.
   */
  fun writeCompleteFrame(
    byteCount: Int,
    bytesPerFrame: Int,
    nowNsProvider: () -> Long,
    sleepMsFn: (Long) -> Unit,
    isRunning: () -> Boolean,
    writeChunk: (offset: Int, length: Int) -> Int,
    deadlineMs: Long = WRITE_COMPLETE_DEADLINE_MS
  ): Boolean {
    if (byteCount <= 0 || bytesPerFrame <= 0) return true
    var offset = 0
    val deadlineNs = nowNsProvider() + deadlineMs * 1_000_000L
    while (offset < byteCount && isRunning()) {
      val written = writeChunk(offset, byteCount - offset)
      when {
        written > 0 -> {
          val prevFrames = offset / bytesPerFrame
          offset += written
          val newFrames = offset / bytesPerFrame
          recordFramesWritten((newFrames - prevFrames).toLong())
          if (offset < byteCount) {
            partialWrites++
          }
        }

        written == 0 -> {
          if (nowNsProvider() >= deadlineNs) {
            writeTimeouts++
            sleepMsFn(errorPauseMs)
            return false
          }
          sleepMsFn(minIdleSleepMs)
        }

        else -> {
          writeErrors++
          sleepMsFn(errorPauseMs)
          return false
        }
      }
    }
    return offset >= byteCount
  }

  fun snapshot(): Stats {
    val unplayed = if (mode == PacingMode.HEAD_TRACKED) {
      (writtenFrames - unwrappedHeadFrames).coerceAtLeast(0L)
    } else {
      -1L
    }
    val unplayedMs = if (unplayed >= 0L) {
      (unplayed * 1000L) / sampleRateHz.toLong()
    } else {
      -1L
    }
    return Stats(
      mode = mode,
      unplayedFrames = unplayed,
      unplayedMs = unplayedMs,
      targetBufferedFrames = targetBufferedFrames,
      trackBufferFrames = trackBufferFrames,
      writtenFrames = writtenFrames,
      unwrappedHeadFrames = unwrappedHeadFrames,
      headAdvances = headAdvances,
      fallbackTransitions = fallbackTransitions,
      partialWrites = partialWrites,
      writeErrors = writeErrors,
      writeTimeouts = writeTimeouts
    )
  }

  companion object {
    const val DEFAULT_HEAD_STALL_FALLBACK_MS = 100L
    const val DEFAULT_MIN_IDLE_SLEEP_MS = 2L
    const val DEFAULT_ERROR_PAUSE_MS = 10L
    const val MAX_WAIT_SLICE_MS = 8L
    const val WRITE_COMPLETE_DEADLINE_MS = 40L
    const val LOW_LATENCY_TARGET_CHUNKS = 2

    /**
     * Compute the recommended [targetBufferedFrames] for an AudioTrack.
     *
     * - Low-latency tracks target a tight 2-frame (40 ms) reserve strictly below
     *   [grantedBufferFrames].
     * - Deep-buffer tracks (`lowLatency = false`, e.g. SM6150 `incall_music_uplink` with
     *   `minFrames = 648`, `grantedFrames = 800`) must stay buffered at or above both
     *   [minBufferFrames] and [startThresholdFrames] (capped at [grantedBufferFrames])
     *   so AudioFlinger starts immediately and never underruns below the HAL period.
     */
    fun recommendedTargetFrames(
      framesPerChunk: Int,
      minBufferFrames: Int,
      grantedBufferFrames: Int,
      startThresholdFrames: Int,
      lowLatency: Boolean
    ): Int {
      val chunk = framesPerChunk.coerceAtLeast(1)
      val granted = grantedBufferFrames.coerceAtLeast(chunk)
      val baseTarget = chunk * LOW_LATENCY_TARGET_CHUNKS
      if (lowLatency) {
        return computeEffectiveTarget(
          requestedTarget = baseTarget,
          framesPerChunk = chunk,
          trackBufferFrames = granted,
          allowFullBufferTarget = false
        )
      }
      val deepTarget = maxOf(
        baseTarget,
        minBufferFrames.coerceAtLeast(0),
        startThresholdFrames.coerceAtLeast(0)
      )
      return computeEffectiveTarget(
        requestedTarget = deepTarget,
        framesPerChunk = chunk,
        trackBufferFrames = granted,
        allowFullBufferTarget = true
      )
    }

    internal fun computeEffectiveTarget(
      requestedTarget: Int,
      framesPerChunk: Int,
      trackBufferFrames: Int,
      allowFullBufferTarget: Boolean = false
    ): Int {
      val minTarget = framesPerChunk.coerceAtLeast(1)
      val granted = trackBufferFrames.coerceAtLeast(minTarget)
      if (allowFullBufferTarget) {
        return requestedTarget.coerceIn(minTarget, granted)
      }
      if (granted <= minTarget) {
        return minTarget
      }
      val maxSafeTarget = (granted - minTarget).coerceAtLeast(minTarget)
      return requestedTarget.coerceIn(minTarget, maxSafeTarget)
    }
  }
}
