package com.callagent.gateway.sip.engine

/**
 * Deduplicates and tracks RFC 4733 DTMF events delivered by PJSIP `onDtmfEvent()`.
 *
 * Per PJSIP migration plan:
 *  - Only RFC 4733 / RFC 2833 events are forwarded (`isRfc4733 == true`); SIP INFO is ignored.
 *  - A new keypress is identified strictly by a new RTP timestamp (`timestampMs`), regardless
 *    of whether the `IS_UPDATE` flag is set (handles lost initial packets cleanly).
 *  - Repeated END packets for an already finished timestamp are ignored.
 *  - When a new timestamp arrives while a previous digit is still held (lost END packet),
 *    the previous digit is ended before beginning the new one.
 *  - [flush] releases any held digit on call teardown.
 */
class DtmfTimestampTracker(
  private val onBegin: (Char) -> Unit,
  private val onEnd: (Char) -> Unit
) {
  private var activeTimestamp: Long? = null
  private var activeDigit: Char? = null
  private var activeEnded: Boolean = true
  private val recentCompleted = ArrayDeque<Long>()

  @Synchronized
  fun onEvent(event: SipDtmfEvent) {
    if (!event.isRfc4733) {
      return
    }
    val digit = normalizeDigit(event.digit) ?: return
    val ts = event.timestampMs

    if (ts != activeTimestamp) {
      if (ts in recentCompleted) {
        return
      }
      // Close any previous unclosed digit (lost END packet)
      finishActiveLocked()

      activeTimestamp = ts
      activeDigit = digit
      activeEnded = false
      onBegin(digit)
    } else if (activeEnded) {
      // Duplicate END packet for the same keypress
      return
    }

    if (event.isEnd) {
      finishActiveLocked()
    }
  }

  @Synchronized
  fun flush() {
    finishActiveLocked()
  }

  @Synchronized
  fun reset() {
    finishActiveLocked()
    activeTimestamp = null
    recentCompleted.clear()
  }

  private fun finishActiveLocked() {
    val digit = activeDigit
    val ts = activeTimestamp
    if (!activeEnded && digit != null) {
      activeEnded = true
      if (ts != null) {
        recentCompleted.addLast(ts)
        while (recentCompleted.size > MAX_RECENT) {
          recentCompleted.removeFirst()
        }
      }
      onEnd(digit)
    }
    activeDigit = null
  }

  companion object {
    private const val MAX_RECENT = 16

    fun normalizeDigit(c: Char): Char? {
      val upper = c.uppercaseChar()
      return when (upper) {
        in '0'..'9', '*', '#', 'A', 'B', 'C', 'D' -> upper
        else -> null
      }
    }
  }
}
