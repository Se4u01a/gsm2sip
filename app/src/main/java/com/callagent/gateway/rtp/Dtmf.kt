package com.callagent.gateway.rtp

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * DTMF timing relay from SIP (PJSIP RFC 4733 callbacks) onto the GSM call.
 *
 * Everything in this file is plain Kotlin with no Android dependency so it can
 * be unit-tested on the JVM.
 */

/** Where tones are actually played — the GSM call in production. */
interface DtmfSink {
  fun start(digit: Char)
  fun stop()
}

/**
 * Serialises DTMF onto the GSM call with sane timing.
 *
 * Telecom's playDtmfTone()/stopDtmfTone() pair is stateful: only one tone at a
 * time, and a stop for a tone that was never started confuses some RILs.  The
 * network also needs each tone to last long enough to be detected, and a short
 * gap between consecutive tones — an IVR will merge "11" into "1" otherwise.
 * All operations run on one thread so begin/end pairs can never interleave.
 */
class DtmfRelay(
  private val sink: DtmfSink,
  private val minToneMs: Long = 120,
  private val maxToneMs: Long = 2_000,
  private val interDigitGapMs: Long = 60,
  private val log: (String) -> Unit = {}
) {
  private val exec: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
    Thread(r, "DtmfRelay").apply { isDaemon = true }
  }

  // State below is only touched on [exec].
  private var current: Char? = null

  /** True once the current tone has been asked to end, so a second press of
   *  the same key ("11") is recognised as a new tone, not a repeat. */
  private var endRequested = false
  private var startedAt = 0L
  private var lastStopAt = 0L
  private var generation = 0L
  private var pendingStop: ScheduledFuture<*>? = null
  private var watchdog: ScheduledFuture<*>? = null

  private fun now() = System.nanoTime() / 1_000_000

  /** A key went down (RFC 4733 begin). */
  fun begin(digit: Char) = exec.execute { beginNow(digit) }

  /** A key came up (RFC 4733 end).  Holds the tone to [minToneMs]. */
  fun end(digit: Char) = exec.execute {
    if (current != digit) {
      // The begin was lost or belonged to another key: play it as a pulse.
      beginNow(digit)
    }
    scheduleStop(minToneMs)
  }

  /** A complete key press of known length. */
  fun pulse(digit: Char, durationMs: Int) = exec.execute {
    beginNow(digit)
    scheduleStop(durationMs.toLong().coerceIn(minToneMs, maxToneMs))
  }

  /** Stop immediately and forget everything — call when the bridge ends. */
  fun cancel() = exec.execute {
    pendingStop?.cancel(false)
    watchdog?.cancel(false)
    if (current != null) stopNow()
  }

  /** For tests: wait until every queued operation has run. */
  fun drain(timeoutMs: Long = 5_000) {
    exec.submit {}.get(timeoutMs, TimeUnit.MILLISECONDS)
  }

  private fun beginNow(digit: Char) {
    if (current == digit && !endRequested) return // repeated begin, same press
    if (current != null) stopNow()
    val wait = lastStopAt + interDigitGapMs - now()
    if (wait > 0) Thread.sleep(wait)
    try {
      sink.start(digit)
    } catch (e: Exception) {
      log("DTMF start '$digit' failed: ${e.message}")
      return
    }
    current = digit
    endRequested = false
    startedAt = now()
    val gen = ++generation
    log("DTMF '$digit' → GSM")
    watchdog = exec.schedule({
      if (generation == gen && current != null) {
        log("DTMF '$digit' had no end after ${maxToneMs}ms — stopping")
        stopNow()
      }
    }, maxToneMs, TimeUnit.MILLISECONDS)
  }

  private fun scheduleStop(minDurationMs: Long) {
    if (current == null) return
    endRequested = true
    val gen = generation
    pendingStop?.cancel(false)
    val remaining = startedAt + minDurationMs - now()
    if (remaining <= 0) {
      stopNow()
    } else {
      pendingStop = exec.schedule({
        if (generation == gen && current != null) stopNow()
      }, remaining, TimeUnit.MILLISECONDS)
    }
  }

  private fun stopNow() {
    pendingStop?.cancel(false)
    watchdog?.cancel(false)
    pendingStop = null
    watchdog = null
    try {
      sink.stop()
    } catch (e: Exception) {
      log("DTMF stop failed: ${e.message}")
    }
    current = null
    endRequested = false
    lastStopAt = now()
    generation++
  }
}
