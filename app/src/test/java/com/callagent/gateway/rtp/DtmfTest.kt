package com.callagent.gateway.rtp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM timing tests for [DtmfRelay] onto GSM calls.
 * Legacy RFC 4733 packet parsing / SIP INFO / RTP header decoding were removed
 * in Stage 5 (handled by PJSIP 2.18 + [com.callagent.gateway.sip.engine.DtmfTimestampTracker]).
 */
class DtmfTest {

  private class RecordingSink : DtmfSink {
    val log = mutableListOf<Pair<String, Long>>()
    private val t0 = System.nanoTime()
    private fun t() = (System.nanoTime() - t0) / 1_000_000
    override fun start(digit: Char) {
      synchronized(log) { log += "start:$digit" to t() }
    }

    override fun stop() {
      synchronized(log) { log += "stop" to t() }
    }
  }

  @Test
  fun shortPressIsHeldToMinimum() {
    val sink = RecordingSink()
    val relay = DtmfRelay(sink, minToneMs = 120, maxToneMs = 2000, interDigitGapMs = 50)
    relay.begin('1'); relay.end('1')
    Thread.sleep(300); relay.drain()
    assertEquals(listOf("start:1", "stop"), sink.log.map { it.first })
    val held = sink.log[1].second - sink.log[0].second
    assertTrue("held ${held}ms", held >= 110)
  }

  @Test
  fun repeatedDigitGetsAGap() {
    val sink = RecordingSink()
    val relay = DtmfRelay(sink, minToneMs = 80, maxToneMs = 2000, interDigitGapMs = 60)
    relay.begin('1'); relay.end('1'); relay.begin('1'); relay.end('1')
    Thread.sleep(500); relay.drain()
    assertEquals(listOf("start:1", "stop", "start:1", "stop"), sink.log.map { it.first })
    val gap = sink.log[2].second - sink.log[1].second
    assertTrue("gap ${gap}ms", gap >= 50)
  }

  @Test
  fun missingEndIsStoppedByWatchdog() {
    val sink = RecordingSink()
    val relay = DtmfRelay(sink, minToneMs = 50, maxToneMs = 200, interDigitGapMs = 10)
    relay.begin('9')
    Thread.sleep(400); relay.drain()
    assertEquals(listOf("start:9", "stop"), sink.log.map { it.first })
  }

  @Test
  fun endWithoutBeginPlaysAsPulse() {
    // Ported from linux/tests/test_main.c (`test_dtmf_tone`): an end without begin plays as a minimum-length pulse.
    val sink = RecordingSink()
    val relay = DtmfRelay(sink, minToneMs = 80, maxToneMs = 2000, interDigitGapMs = 20)
    relay.end('9')
    Thread.sleep(200); relay.drain()
    assertEquals(listOf("start:9", "stop"), sink.log.map { it.first })
    val held = sink.log[1].second - sink.log[0].second
    assertTrue("held ${held}ms", held >= 70)
  }

  @Test
  fun pulseAndCancel() {
    val sink = RecordingSink()
    val relay = DtmfRelay(sink, minToneMs = 50, maxToneMs = 2000, interDigitGapMs = 10)
    relay.pulse('4', 1000)
    Thread.sleep(100)
    relay.cancel(); relay.drain()
    assertEquals(listOf("start:4", "stop"), sink.log.map { it.first })
    Thread.sleep(1100); relay.drain()
    assertEquals(2, sink.log.size) // the scheduled stop did not fire twice
  }

  @Test
  fun failingSinkDoesNotWedgeTheRelay() {
    var fail = true
    val log = mutableListOf<String>()
    val relay = DtmfRelay(object : DtmfSink {
      override fun start(digit: Char) {
        if (fail) throw IllegalStateException("no call"); log += "start:$digit"
      }

      override fun stop() {
        log += "stop"
      }
    }, minToneMs = 20, maxToneMs = 500, interDigitGapMs = 5)
    relay.begin('2'); relay.end('2'); relay.drain()
    fail = false
    relay.begin('3'); relay.end('3'); Thread.sleep(100); relay.drain()
    assertEquals(listOf("start:3", "stop"), log)
  }
}
