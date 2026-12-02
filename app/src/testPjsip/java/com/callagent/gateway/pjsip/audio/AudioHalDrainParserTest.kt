package com.callagent.gateway.pjsip.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioHalDrainParserTest {

  @Test
  fun `blank or empty dumpsys returns false`() {
    assertFalse(AudioHalDrainParser.hasUsableOutput(""))
    assertFalse(AudioHalDrainParser.isTelephonyTxReady(""))
    assertFalse(AudioHalDrainParser.isTelephonyTxReady("   \n\t  "))
  }

  @Test
  fun `dumpsys with no TELEPHONY_TX block returns true`() {
    val dump = """
      Output thread 0x7a12340000, name AudioOut_D:
        Output devices: AUDIO_DEVICE_OUT_SPEAKER
        Blocked in write: no
        Hal stream dump:
          Standby: yes
    """.trimIndent()
    assertTrue(AudioHalDrainParser.hasUsableOutput(dump))
    assertTrue(AudioHalDrainParser.isTelephonyTxReady(dump))
  }

  @Test
  fun `TELEPHONY_TX block in standby and unblocked returns true`() {
    val dump = """
      Output thread 0x7a12340000, name AudioOut_15:
        Output devices: AUDIO_DEVICE_OUT_SPEAKER
        Blocked in write: no
        Hal stream dump:
          Standby: no
      Output thread 0x7a56780000, name AudioOut_21:
        Output devices: AUDIO_DEVICE_OUT_TELEPHONY_TX
        Blocked in write: no
        Hal stream dump:
          Standby: yes
    """.trimIndent()
    assertTrue(AudioHalDrainParser.isTelephonyTxReady(dump))
  }

  @Test
  fun `TELEPHONY_TX block still blocked in write or not in standby returns false`() {
    val blocked = """
      Output thread 0x7a56780000, name AudioOut_21:
        Output devices: AUDIO_DEVICE_OUT_TELEPHONY_TX
        Blocked in write: yes
        Hal stream dump:
          Standby: yes
    """.trimIndent()
    assertFalse(AudioHalDrainParser.isTelephonyTxReady(blocked))

    val active = """
      Output thread 0x7a56780000, name AudioOut_21:
        Output devices: AUDIO_DEVICE_OUT_TELEPHONY_TX
        Blocked in write: no
        Hal stream dump:
          Standby: no
    """.trimIndent()
    assertFalse(AudioHalDrainParser.isTelephonyTxReady(active))
  }

  @Test
  fun `multiple TELEPHONY_TX blocks require every block to be drained`() {
    val dump = """
      Output thread 0x1:
        Output devices: AUDIO_DEVICE_OUT_TELEPHONY_TX
        Blocked in write: no
        Hal stream dump:
          Standby: yes
      Output thread 0x2:
        Output devices: AUDIO_DEVICE_OUT_TELEPHONY_TX
        Blocked in write: no
        Hal stream dump:
          Standby: no
    """.trimIndent()
    assertFalse(AudioHalDrainParser.isTelephonyTxReady(dump))
  }

  @Test
  fun `android 15 multi-line Hal stream dump and truncated trailing earpiece thread returns true`() {
    val dump = """
      Output thread 0x7a11110000, name AudioOut_1D:
        Standby: yes
        Output devices: 0x10000 (AUDIO_DEVICE_OUT_TELEPHONY_TX)
        Blocked in write: no
        Hal stream dump:
          StreamOut:
            Sample rate: 48000
            Standby: yes
         12-01 18:37:19.998 CFG_EVENT_CREATE_AUDIO_PATCH: new device 0x10000 (AUDIO_DEVICE_OUT_TELEPHONY_TX)
      Output thread 0x7a22220000, name AudioOut_25:
        Standby: yes
        Output devices: 0x10000 (AUDIO_DEVICE_OUT_TELEPHONY_TX)
        Blocked in write: no
        Hal stream dump:
            Standby: yes
      Output thread 0x7a33330000, name AudioOut_D:
        Standby: no
        Output devices: 0x1 (AUDIO_DEVICE_OUT_EARPIECE)
    """.trimIndent()
    assertTrue(AudioHalDrainParser.isTelephonyTxReady(dump))
  }

  @Test
  fun `busy TELEPHONY_TX block is not masked by next thread Standby yes`() {
    val dump = """
      Output thread 0x7a11110000, name AudioOut_1D:
        Standby: no
        Output devices: 0x10000 (AUDIO_DEVICE_OUT_TELEPHONY_TX)
        Blocked in write: no
        Hal stream dump:
          StreamOut:
            Standby: no
      Output thread 0x7a22220000, name AudioOut_D:
        Standby: yes
        Output devices: 0x1 (AUDIO_DEVICE_OUT_EARPIECE)
        Blocked in write: no
        Hal stream dump:
          Standby: yes
    """.trimIndent()
    assertFalse(AudioHalDrainParser.isTelephonyTxReady(dump))
  }

  @Test
  fun `non-TELEPHONY_TX thread mentioning TELEPHONY_TX only in patch history is ignored`() {
    val dump = """
      Output thread 0x7a11110000, name AudioOut_D:
        Standby: no
        Output devices: 0x2 (AUDIO_DEVICE_OUT_SPEAKER)
        Blocked in write: yes
        Hal stream dump:
          Standby: no
         12-01 18:37:19.998 CFG_EVENT_CREATE_AUDIO_PATCH: old device 0x10000 (AUDIO_DEVICE_OUT_TELEPHONY_TX) new device 0x2 (AUDIO_DEVICE_OUT_SPEAKER)
    """.trimIndent()
    assertTrue(AudioHalDrainParser.isTelephonyTxReady(dump))
  }

  @Test
  fun `error-only or timeout-only dumpsys without output threads is not ready and surfaces reason`() {
    val timeoutOnly = "\n*** SERVICE 'media.audio_flinger' DUMP TIMEOUT (1000ms) EXPIRED ***\n"
    assertFalse(AudioHalDrainParser.hasUsableOutput(timeoutOnly))
    assertFalse(AudioHalDrainParser.isTelephonyTxReady(timeoutOnly))
    val timeoutSummary = AudioHalDrainParser.describeTelephonyTxState(timeoutOnly)
    assertTrue(
      "Expected no-output-threads diagnostic in '$timeoutSummary'",
      timeoutSummary.startsWith("dump=no-output-threads [")
    )
    assertTrue("Expected DUMP TIMEOUT text in '$timeoutSummary'", timeoutSummary.contains("DUMP TIMEOUT"))

    val serviceErr = "Can't find service: media.audio_flinger"
    assertFalse(AudioHalDrainParser.isTelephonyTxReady(serviceErr))
    assertEquals(
      "dump=no-output-threads [Can't find service: media.audio_flinger]",
      AudioHalDrainParser.describeTelephonyTxState(serviceErr)
    )
  }

  @Test
  fun `timeout before reaching TELEPHONY_TX is not ready while trailing timeout after drained TELEPHONY_TX is ready`() {
    val timedOutBeforeTx = """
      Output thread 0x7a11110000, name AudioOut_D:
        Standby: yes
        Output devices: 0x1 (AUDIO_DEVICE_OUT_EARPIECE)
        Blocked in write: no
        Hal stream dump:
          Standby: yes

      *** SERVICE 'media.audio_flinger' DUMP TIMEOUT (1000ms) EXPIRED ***
    """.trimIndent()
    assertTrue(AudioHalDrainParser.hasUsableOutput(timedOutBeforeTx))
    assertFalse(AudioHalDrainParser.isTelephonyTxReady(timedOutBeforeTx))
    assertEquals(
      "blocks=0 (dump timeout before TELEPHONY_TX)",
      AudioHalDrainParser.describeTelephonyTxState(timedOutBeforeTx)
    )

    val timedOutAfterDrainedTx = """
      Output thread 0x7a11110000, name AudioOut_1D:
        Standby: yes
        Output devices: 0x10000 (AUDIO_DEVICE_OUT_TELEPHONY_TX)
        Blocked in write: no
        Hal stream dump:
          StreamOut:
            Standby: yes
      Output thread 0x7a33330000, name AudioOut_D:
        Standby: no
        Output devices: 0x1 (AUDIO_DEVICE_OUT_EARPIECE)

      *** SERVICE 'media.audio_flinger' DUMP TIMEOUT (1000ms) EXPIRED ***
    """.trimIndent()
    assertTrue(AudioHalDrainParser.isTelephonyTxReady(timedOutAfterDrainedTx))
  }

  @Test
  fun `describeTelephonyTxState summarizes empty, missing, and busy dumps cleanly`() {
    assertEquals("dump=empty", AudioHalDrainParser.describeTelephonyTxState("  \n"))
    assertEquals(
      "blocks=0 (ready)",
      AudioHalDrainParser.describeTelephonyTxState("Output devices: AUDIO_DEVICE_OUT_SPEAKER")
    )

    val busy = """
      Output thread 0x7a56780000, name AudioOut_21:
        Output devices: AUDIO_DEVICE_OUT_TELEPHONY_TX
        Blocked in write: yes
        Hal stream dump:
          Standby: no
    """.trimIndent()
    val summary = AudioHalDrainParser.describeTelephonyTxState(busy)
    assertTrue("Expected block count in '$summary'", summary.startsWith("blocks=1 "))
    assertTrue("Expected Blocked in write in '$summary'", summary.contains("Blocked in write: yes"))
    assertTrue("Expected Standby: no in '$summary'", summary.contains("Standby: no"))

    val truncated = AudioHalDrainParser.describeTelephonyTxState(busy, maxChars = 40)
    assertEquals(40, truncated.length)
    assertTrue(truncated.endsWith("..."))
  }
}
