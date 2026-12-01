package com.callagent.gateway.sip.engine

/**
 * Hold-aware RTP inactivity detector (TZ §3.4: drop an active call after 30 s
 * without incoming RTP packets; NEVER drop a call while on hold or during media
 * renegotiation, and reset the window cleanly on resume or stream replacement).
 *
 * Pure domain state machine with injected timestamps (`nowMs`) for deterministic
 * JVM unit tests.
 */
class RtpInactivityMonitor(
  val timeoutMs: Long = DEFAULT_TIMEOUT_MS
) {
  init {
    require(timeoutMs > 0L) { "timeoutMs must be positive" }
  }

  private var armed: Boolean = false
  private var onHold: Boolean = false
  private var lastRxPackets: Long = -1L
  private var lastActivityMs: Long = 0L

  val isArmed: Boolean
    @Synchronized get() = armed

  val isOnHold: Boolean
    @Synchronized get() = onHold

  @Synchronized
  fun reset() {
    armed = false
    onHold = false
    lastRxPackets = -1L
    lastActivityMs = 0L
  }

  /**
   * Arm the monitor when a call enters `BRIDGED` state.
   */
  @Synchronized
  fun arm(nowMs: Long, initialOnHold: Boolean = false, initialRxPackets: Long? = null) {
    armed = true
    onHold = initialOnHold
    lastRxPackets = if (initialRxPackets != null && initialRxPackets >= 0L) initialRxPackets else -1L
    lastActivityMs = nowMs
  }

  /**
   * Update hold/media-inactive status.
   *
   * - Entering hold pauses inactivity detection indefinitely.
   * - Leaving hold grants a fresh [timeoutMs] grace window from [nowMs].
   * - If [currentRxPackets] is provided on transition (e.g. snapshot taken right at
   *   resume), [lastRxPackets] is re-baselined without extending the window beyond [nowMs],
   *   so MOH packets received while on hold never look like fresh post-resume activity.
   * - A recreated stream (`rxPackets < lastRxPackets`) resets the baseline cleanly.
   */
  @Synchronized
  fun setHold(hold: Boolean, nowMs: Long, currentRxPackets: Long? = null) {
    val wasOnHold = onHold
    onHold = hold
    if (hold || wasOnHold) {
      lastActivityMs = nowMs
      if (currentRxPackets != null && currentRxPackets >= 0L) {
        lastRxPackets = currentRxPackets
      }
    }
  }

  /**
   * Evaluate a fresh RTP receive packet counter sample at [nowMs].
   *
   * @param rxPackets cumulative received RTP packets from the active media stream,
   *   or `null` if stats could not be queried for this tick.
   * @return `true` if the call is armed, NOT on hold, and no new RTP packet has
   *   arrived for at least [timeoutMs].
   */
  @Synchronized
  fun evaluate(rxPackets: Long?, nowMs: Long): Boolean {
    if (!armed) return false
    if (onHold) {
      lastActivityMs = nowMs
      if (rxPackets != null && rxPackets >= 0L) {
        // Keep tracking MOH packets while held so resuming only counts new packets.
        lastRxPackets = rxPackets
      }
      return false
    }

    if (rxPackets != null && rxPackets >= 0L) {
      when {
        lastRxPackets < 0L -> {
          // Record initial baseline without advancing lastActivityMs so pre-existing
          // early-media packet counts do not extend the initial window if media stalls.
          lastRxPackets = rxPackets
        }

        rxPackets > lastRxPackets -> {
          lastRxPackets = rxPackets
          lastActivityMs = nowMs
        }

        rxPackets < lastRxPackets -> {
          // Stream was recreated across re-INVITE / UPDATE / codec change.
          lastRxPackets = rxPackets
          lastActivityMs = nowMs
        }
      }
    }

    val silentMs = nowMs - lastActivityMs
    return silentMs >= timeoutMs
  }

  companion object {
    const val DEFAULT_TIMEOUT_MS = 30_000L
  }
}
