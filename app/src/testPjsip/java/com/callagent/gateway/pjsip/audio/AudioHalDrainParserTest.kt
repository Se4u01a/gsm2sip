package com.callagent.gateway.pjsip.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioHalDrainParserTest {

  @Test
  fun `blank or empty dumpsys returns false`() {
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
