package com.callagent.gateway.pjsip.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GsmAudioDspTest {

  private fun samplesToLeBytes(vararg samples: Int): ByteArray {
    val out = ByteArray(samples.size * 2)
    for (i in samples.indices) {
      val s = samples[i]
      out[i * 2] = (s and 0xFF).toByte()
      out[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
    }
    return out
  }

  private fun leBytesToSamples(buf: ByteArray, length: Int = buf.size): IntArray {
    val n = length / 2
    return IntArray(n) { i ->
      (buf[i * 2 + 1].toInt() shl 8) or (buf[i * 2].toInt() and 0xFF)
    }
  }

  @Test
  fun `pcmRms returns 0 on silence and exact amplitude on constant DC`() {
    assertEquals(0, GsmAudioDsp.pcmRms(ByteArray(320)))
    assertEquals(0, GsmAudioDsp.pcmRms(ByteArray(0)))

    val posDc = samplesToLeBytes(*IntArray(160) { 1234 })
    assertEquals(1234, GsmAudioDsp.pcmRms(posDc))

    val negDc = samplesToLeBytes(*IntArray(160) { -4321 })
    assertEquals(4321, GsmAudioDsp.pcmRms(negDc))
  }

  @Test
  fun `softLimit is identity up to knee and smoothly saturates symmetrically below 32767`() {
    assertEquals(0, GsmAudioDsp.softLimit(0))
    assertEquals(24_576, GsmAudioDsp.softLimit(24_576))
    assertEquals(-24_576, GsmAudioDsp.softLimit(-24_576))

    val mid = GsmAudioDsp.softLimit(32_767)
    assertTrue("Above knee should compress below 32767, got $mid", mid in 24_577 until 32_767)
    assertEquals(-mid, GsmAudioDsp.softLimit(-32_767))

    val huge = GsmAudioDsp.softLimit(200_000)
    assertTrue("Extreme input must stay strictly below 32767, got $huge", huge in (mid + 1) until 32_767)
    assertEquals(-huge, GsmAudioDsp.softLimit(-200_000))
  }

  @Test
  fun `applyDownlinkGainAndLimit is bit-exact no-op at unity gain and limits at higher gain`() {
    val original = samplesToLeBytes(0, 1000, -1000, 28_000, -28_000, 32_767, -32_768)
    val copy = original.copyOf()
    GsmAudioDsp.applyDownlinkGainAndLimit(copy, 1.0)
    assertArrayEquals(original, copy)

    val boosted = samplesToLeBytes(5000, -5000, 20_000, -20_000)
    GsmAudioDsp.applyDownlinkGainAndLimit(boosted, 2.0)
    val out = leBytesToSamples(boosted)
    assertEquals(10_000, out[0])
    assertEquals(-10_000, out[1])
    assertTrue(out[2] in 24_577 until 32_767)
    assertEquals(-out[2], out[3])
  }

  @Test
  fun `applyFadeIn ramps first 5ms linearly and leaves remainder untouched`() {
    // At 8000 Hz, 5 ms = 40 samples.
    val buf = samplesToLeBytes(*IntArray(160) { 4000 })
    GsmAudioDsp.applyFadeIn(buf, sampleRateHz = 8000, durationMs = 5)
    val out = leBytesToSamples(buf)
    assertEquals(100, out[0])   // 4000 * 1 / 40
    assertEquals(2000, out[19]) // 4000 * 20 / 40
    assertEquals(4000, out[39]) // 4000 * 40 / 40
    assertEquals(4000, out[40]) // untouched
    assertEquals(4000, out[159])
  }

  @Test
  fun `applyUplinkGainAndClamp is no-op at unity and clamps overflow`() {
    val original = samplesToLeBytes(100, -100, 20_000, -20_000)
    val unity = original.copyOf()
    GsmAudioDsp.applyUplinkGainAndClamp(unity, gain = 1)
    assertArrayEquals(original, unity)

    val gained = original.copyOf()
    GsmAudioDsp.applyUplinkGainAndClamp(gained, gain = 3)
    assertArrayEquals(intArrayOf(300, -300, 32_767, -32_768), leBytesToSamples(gained))
  }

  @Test
  fun `monoToStereo duplicates each S16LE sample into L and R channels`() {
    val mono = samplesToLeBytes(0x1234, -1000, 32_767)
    val stereo = ByteArray(mono.size * 2)
    val written = GsmAudioDsp.monoToStereo(mono, stereo)
    assertEquals(12, written)
    assertArrayEquals(
      intArrayOf(0x1234, 0x1234, -1000, -1000, 32_767, 32_767),
      leBytesToSamples(stereo)
    )
  }

  @Test
  fun `upsample8kTo16k preserves DC and linear ramp`() {
    val dc8k = samplesToLeBytes(*IntArray(160) { 12_345 })
    val dc16k = ByteArray(640)
    val outBytes = GsmAudioDsp.upsample8kTo16k(dc8k, dc16k)
    assertEquals(640, outBytes)
    val dcSamples = leBytesToSamples(dc16k)
    for (s in dcSamples) {
      assertEquals(12_345, s)
    }

    // Linear ramp 0, 100, 200, ... -> interpolated midpoints in interior are exact 50, 150, ...
    val ramp8k = samplesToLeBytes(*IntArray(16) { it * 100 })
    val ramp16k = ByteArray(64)
    GsmAudioDsp.upsample8kTo16k(ramp8k, ramp16k)
    val rampSamples = leBytesToSamples(ramp16k)
    for (i in 2 until 13) {
      assertEquals(i * 100, rampSamples[i * 2])
      assertEquals(i * 100 + 50, rampSamples[i * 2 + 1])
    }
  }

  @Test
  fun `downsample16kTo8k preserves DC and halves frame byte count`() {
    val dc16k = samplesToLeBytes(*IntArray(320) { -7777 })
    val dc8k = ByteArray(320)
    val outBytes = GsmAudioDsp.downsample16kTo8k(dc16k, dc8k)
    assertEquals(320, outBytes)
    for (s in leBytesToSamples(dc8k)) {
      assertEquals(-7777, s)
    }
  }

  @Test
  fun `EchoNoiseGate passes everything on SM6150 config while tracking decaying playback RMS`() {
    val gate = GsmAudioDsp.EchoNoiseGate(
      playbackLeaksIntoCapture = false,
      noiseGateThreshold = 0,
      echoGateThreshold = 400,
      doubleTalkRatio = 2.0f
    )
    assertTrue(gate.evaluate(rawCaptureRms = 0, playbackActive = true, playbackRms = 2000))
    assertFalse(gate.isNoEchoPeriod)
    assertEquals(2000, gate.decayingPlaybackRms)

    // Decay when playback stops: 2000 -> 1600 -> 1280 -> 1024 -> 819 -> 655 -> 524 -> 419 -> 335
    repeat(8) {
      assertTrue(gate.evaluate(rawCaptureRms = 5, playbackActive = false, playbackRms = 0))
    }
    assertTrue(gate.isNoEchoPeriod)
    assertEquals(9L, gate.forwardedFrames)
    assertEquals(0L, gate.echoGatedFrames)
    assertEquals(0L, gate.noiseGatedFrames)
  }

  @Test
  fun `EchoNoiseGate suppresses echo and allows double-talk barge-in when leak enabled`() {
    val gate = GsmAudioDsp.EchoNoiseGate(
      playbackLeaksIntoCapture = true,
      noiseGateThreshold = 300,
      echoGateThreshold = 400,
      doubleTalkRatio = 2.0f
    )
    // Quiet capture during loud playback -> echo gated
    assertFalse(gate.evaluate(rawCaptureRms = 500, playbackActive = true, playbackRms = 4000))
    assertEquals(1L, gate.echoGatedFrames)
    assertEquals(1, gate.echoGainSamples)

    // Very loud caller speaking over playback -> double-talk passes
    assertTrue(gate.evaluate(rawCaptureRms = 5000, playbackActive = true, playbackRms = 4000))
    assertEquals(1L, gate.doubleTalkFrames)
    assertEquals(1L, gate.forwardedFrames)

    // Once playback decays below echoGateThreshold, noiseGateThreshold applies
    repeat(12) {
      gate.evaluate(rawCaptureRms = 100, playbackActive = false, playbackRms = 0)
    }
    assertTrue(gate.isNoEchoPeriod)
    assertFalse(gate.evaluate(rawCaptureRms = 200, playbackActive = false, playbackRms = 0))
    assertTrue(gate.noiseGatedFrames > 0L)
    assertTrue(gate.evaluate(rawCaptureRms = 350, playbackActive = false, playbackRms = 0))
  }
}
