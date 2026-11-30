package com.callagent.gateway.pjsip.audio

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Pure PCM S16LE audio processing extracted from the proven GSM audio path.
 *
 * Zero Android SDK or PJSUA2 dependencies — fully deterministic and unit-testable.
 * Preserves exact thresholds, gain curves, soft limiter knee, fade-in ramp,
 * and echo/noise gating semantics for all supported device profiles (including SM6150/Poco X3 NFC).
 */
object GsmAudioDsp {

  private const val LIMIT_KNEE = 24_576 // ~75% full scale
  private const val LIMIT_HEADROOM = 32_767 - LIMIT_KNEE // 8191

  /** Compute RMS amplitude (0..32767) of S16LE mono PCM samples. */
  fun pcmRms(buf: ByteArray, length: Int = buf.size): Int {
    val samples = length / 2
    if (samples <= 0) return 0
    var sumSq = 0.0
    var i = 0
    val limit = samples * 2
    while (i < limit) {
      val s = readSampleLe(buf, i)
      sumSq += s.toDouble() * s.toDouble()
      i += 2
    }
    return sqrt(sumSq / samples).toInt()
  }

  /**
   * Soft limiter above [LIMIT_KNEE] (~75% full scale) using a hyperbolic knee
   * that smoothly saturates below 32767 without hard clipping harmonics.
   */
  fun softLimit(sample: Int): Int {
    val a = abs(sample)
    if (a <= LIMIT_KNEE) return sample
    val over = (a - LIMIT_KNEE).toDouble() / LIMIT_HEADROOM
    val shaped = LIMIT_KNEE + (LIMIT_HEADROOM * over / (1.0 + over)).toInt()
    return if (sample < 0) -shaped else shaped
  }

  /**
   * Apply downlink gain factor and soft limiter in-place on S16LE PCM.
   * Unity gain (1.0) is a deliberate no-op (bit-exact passthrough on SM6150/Poco).
   */
  fun applyDownlinkGainAndLimit(pcm: ByteArray, gain: Double, length: Int = pcm.size) {
    if (gain == 1.0) return
    var i = 0
    val limit = (length / 2) * 2
    while (i < limit) {
      val s = readSampleLe(pcm, i)
      val out = softLimit((s * gain).toInt())
      writeSampleLe(pcm, i, out)
      i += 2
    }
  }

  /**
   * Apply linear fade-in ramp over the first [durationMs] ms of a frame
   * (used after silence stretches when enabled by the device profile).
   */
  fun applyFadeIn(pcm: ByteArray, sampleRateHz: Int, durationMs: Int = 5, length: Int = pcm.size) {
    val totalSamples = length / 2
    val count = minOf(sampleRateHz * durationMs / 1000, totalSamples)
    if (count <= 0) return
    for (i in 0 until count) {
      val off = i * 2
      val s = readSampleLe(pcm, off)
      val ramped = s * (i + 1) / count
      writeSampleLe(pcm, off, ramped)
    }
  }

  /**
   * Apply integer uplink capture gain with hard clamp to [-32768, 32767].
   * Unity gain (<= 1) is a no-op (bit-exact passthrough on SM6150/Poco).
   */
  fun applyUplinkGainAndClamp(pcm: ByteArray, gain: Int, length: Int = pcm.size) {
    if (gain <= 1) return
    var i = 0
    val limit = (length / 2) * 2
    while (i < limit) {
      val s = readSampleLe(pcm, i)
      val out = (s * gain).coerceIn(-32_768, 32_767)
      writeSampleLe(pcm, i, out)
      i += 2
    }
  }

  /**
   * Duplicate mono S16LE samples into interleaved stereo L+R output buffer.
   * Required for SM6150/Tensor incall_music_uplink mixPorts that only accept stereo.
   */
  fun monoToStereo(mono: ByteArray, stereoOut: ByteArray, monoBytes: Int = mono.size): Int {
    val limit = (monoBytes / 2) * 2
    require(stereoOut.size >= limit * 2) {
      "stereoOut too small: ${stereoOut.size} < ${limit * 2}"
    }
    var i = 0
    var o = 0
    while (i < limit) {
      val lo = mono[i]
      val hi = mono[i + 1]
      stereoOut[o] = lo
      stereoOut[o + 1] = hi
      stereoOut[o + 2] = lo
      stereoOut[o + 3] = hi
      i += 2
      o += 4
    }
    return o
  }

  /**
   * 4-tap Catmull-Rom 8 kHz -> 16 kHz upsampler (160 -> 320 samples per 20 ms frame).
   * Used when an 8 kHz fallback capture source feeds a 16 kHz PJSIP audio port.
   */
  fun upsample8kTo16k(in8k: ByteArray, out16k: ByteArray, inBytes: Int = in8k.size): Int {
    val n = inBytes / 2
    require(out16k.size >= n * 4) { "out16k too small: ${out16k.size} < ${n * 4}" }
    if (n <= 0) return 0
    val samples = ShortArray(n)
    for (i in 0 until n) {
      samples[i] = readSampleLe(in8k, i * 2).toShort()
    }
    var o = 0
    for (i in 0 until n) {
      val sm1 = samples[(i - 1).coerceAtLeast(0)].toInt()
      val s0 = samples[i].toInt()
      val s1 = samples[(i + 1).coerceAtMost(n - 1)].toInt()
      val s2 = samples[(i + 2).coerceAtMost(n - 1)].toInt()
      val mid = ((-sm1 + 9 * s0 + 9 * s1 - s2 + 8) shr 4).coerceIn(-32_768, 32_767)
      writeSampleLe(out16k, o, s0)
      writeSampleLe(out16k, o + 2, mid)
      o += 4
    }
    return o
  }

  /**
   * 3-tap low-pass [1, 2, 1] / 4 decimation 16 kHz -> 8 kHz (320 -> 160 samples per 20 ms frame).
   * Used if a 16 kHz capture source feeds an 8 kHz PJSIP audio port.
   */
  fun downsample16kTo8k(in16k: ByteArray, out8k: ByteArray, inBytes: Int = in16k.size): Int {
    val inSamples = inBytes / 2
    val outSamples = inSamples / 2
    require(out8k.size >= outSamples * 2) { "out8k too small: ${out8k.size} < ${outSamples * 2}" }
    if (outSamples <= 0) return 0
    var o = 0
    for (k in 0 until outSamples) {
      val idx = k * 2
      val sPrev = readSampleLe(in16k, ((idx - 1).coerceAtLeast(0)) * 2)
      val sCur = readSampleLe(in16k, idx * 2)
      val sNext = readSampleLe(in16k, ((idx + 1).coerceAtMost(inSamples - 1)) * 2)
      val filtered = ((sPrev + 2 * sCur + sNext + 2) shr 2).coerceIn(-32_768, 32_767)
      writeSampleLe(out8k, o, filtered)
      o += 2
    }
    return o
  }

  private fun readSampleLe(buf: ByteArray, offset: Int): Int =
    (buf[offset + 1].toInt() shl 8) or (buf[offset].toInt() and 0xFF)

  private fun writeSampleLe(buf: ByteArray, offset: Int, sample: Int) {
    buf[offset] = (sample and 0xFF).toByte()
    buf[offset + 1] = ((sample shr 8) and 0xFF).toByte()
  }

  /**
   * Stateful per-call echo / double-talk / noise gate matching RtpSession behavior.
   *
   * On SM6150 (Poco X3 NFC), [playbackLeaksIntoCapture] is false and [noiseGateThreshold] is 0,
   * so all captured frames pass through untouched while still updating [decayingPlaybackRms]
   * for the silent-source detector's `noEchoPeriod` check.
   */
  class EchoNoiseGate(
    private val playbackLeaksIntoCapture: Boolean,
    private val noiseGateThreshold: Int,
    private val echoGateThreshold: Int,
    private val doubleTalkRatio: Float
  ) {
    var decayingPlaybackRms: Int = 0
      private set
    var echoGainRatio: Float = 0.0f
      private set
    var echoGainSamples: Int = 0
      private set
    var echoGatedFrames: Long = 0L
      private set
    var noiseGatedFrames: Long = 0L
      private set
    var doubleTalkFrames: Long = 0L
      private set
    var forwardedFrames: Long = 0L
      private set

    val isNoEchoPeriod: Boolean
      get() = decayingPlaybackRms <= echoGateThreshold

    /**
     * Evaluate whether a captured frame with [rawCaptureRms] should be forwarded to SIP,
     * given the current downlink [playbackActive] and [playbackRms].
     */
    fun evaluate(rawCaptureRms: Int, playbackActive: Boolean, playbackRms: Int): Boolean {
      if (playbackActive && playbackRms > 0) {
        decayingPlaybackRms = playbackRms
      } else if (decayingPlaybackRms > 0) {
        decayingPlaybackRms = (decayingPlaybackRms * 0.80).toInt()
      }

      val shouldForward = when {
        playbackLeaksIntoCapture && decayingPlaybackRms > echoGateThreshold -> {
          val expectedEcho = (echoGainRatio * decayingPlaybackRms).toInt()
            .coerceAtLeast(noiseGateThreshold)
          if (rawCaptureRms > (expectedEcho * doubleTalkRatio).toInt()) {
            doubleTalkFrames++
            true
          } else {
            if (playbackActive && playbackRms > 500) {
              echoGainRatio = echoGainRatio * 0.95f +
                (rawCaptureRms.toFloat() / playbackRms) * 0.05f
              echoGainSamples++
            }
            echoGatedFrames++
            false
          }
        }

        rawCaptureRms < noiseGateThreshold -> {
          noiseGatedFrames++
          false
        }

        else -> true
      }

      if (shouldForward) {
        forwardedFrames++
      }
      return shouldForward
    }
  }
}
