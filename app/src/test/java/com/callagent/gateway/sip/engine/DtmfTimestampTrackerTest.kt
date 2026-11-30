package com.callagent.gateway.sip.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class DtmfTimestampTrackerTest {

  private val handle = SipCallHandle(callId = 1, generation = 10L)

  private fun ev(
    digit: Char,
    ts: Long,
    isUpdate: Boolean = false,
    isEnd: Boolean = false,
    isRfc4733: Boolean = true
  ) = SipDtmfEvent(
    handle = handle,
    digit = digit,
    timestampMs = ts,
    durationMs = 160,
    isUpdate = isUpdate,
    isEnd = isEnd,
    isRfc4733 = isRfc4733
  )

  @Test
  fun deduplicatesRepeatedEndPacketsAndIgnoresSipInfo() {
    val events = mutableListOf<String>()
    val tracker = DtmfTimestampTracker(
      onBegin = { events += "B:$it" },
      onEnd = { events += "E:$it" }
    )

    // SIP INFO must be ignored completely in MVP.
    tracker.onEvent(ev('9', ts = 100L, isEnd = true, isRfc4733 = false))
    assertEquals(emptyList<String>(), events)

    // Normal RFC 4733 press with 3 repeated END packets.
    tracker.onEvent(ev('5', ts = 1000L, isUpdate = false, isEnd = false))
    tracker.onEvent(ev('5', ts = 1000L, isUpdate = true, isEnd = false))
    tracker.onEvent(ev('5', ts = 1000L, isUpdate = true, isEnd = true))
    tracker.onEvent(ev('5', ts = 1000L, isUpdate = true, isEnd = true))
    tracker.onEvent(ev('5', ts = 1000L, isUpdate = true, isEnd = true))

    assertEquals(listOf("B:5", "E:5"), events)
  }

  @Test
  fun treatsNewTimestampAsNewKeypressEvenWhenIsUpdateFlagIsSet() {
    val events = mutableListOf<String>()
    val tracker = DtmfTimestampTracker(
      onBegin = { events += "B:$it" },
      onEnd = { events += "E:$it" }
    )

    // Initial packet lost -> first observed packet already has isUpdate=true.
    tracker.onEvent(ev('1', ts = 2000L, isUpdate = true, isEnd = false))
    // END packet for '1' lost -> next press of same digit '1' arrives with new timestamp!
    tracker.onEvent(ev('1', ts = 2400L, isUpdate = true, isEnd = true))

    assertEquals(listOf("B:1", "E:1", "B:1", "E:1"), events)
  }

  @Test
  fun flushReleasesHeldDigitOnCallTeardown() {
    val events = mutableListOf<String>()
    val tracker = DtmfTimestampTracker(
      onBegin = { events += "B:$it" },
      onEnd = { events += "E:$it" }
    )

    tracker.onEvent(ev('#', ts = 5000L, isEnd = false))
    tracker.flush()
    tracker.flush() // Idempotent

    assertEquals(listOf("B:#", "E:#"), events)
  }
}
