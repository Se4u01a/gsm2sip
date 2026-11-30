package com.callagent.gateway.sip.engine

import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Exponential registration retry policy:
 *   15 s -> 30 s -> 60 s -> 120 s -> 240 s -> 300 s (cap 5 min)
 *
 * PJSIP's built-in retry is flat (`retryIntervalSec`), so we disable it and drive
 * retries via this policy, resetting immediately upon 200 OK or explicit network recovery.
 */
class RegistrationBackoffPolicy(
  private val initialDelayMs: Long = 15_000L,
  private val maxDelayMs: Long = 300_000L,
  private val jitterFraction: Double = 0.1,
  /** Deterministic jitter source in [-1.0, +1.0] for unit tests; defaults to Math.random(). */
  private val randomSignedUnit: () -> Double = { (Math.random() * 2.0) - 1.0 }
) {
  private var attemptCount: Int = 0

  @Synchronized
  fun nextDelayMs(): Long {
    val shift = min(attemptCount, 10)
    val raw = initialDelayMs shl shift
    val capped = min(raw, maxDelayMs)
    attemptCount++

    if (jitterFraction <= 0.0) {
      return capped
    }
    val unit = randomSignedUnit().coerceIn(-1.0, 1.0)
    val delta = (capped * jitterFraction * unit).roundToLong()
    return (capped + delta).coerceIn(1_000L, maxDelayMs)
  }

  @Synchronized
  fun reset() {
    attemptCount = 0
  }

  @Synchronized
  fun attempts(): Int = attemptCount
}
