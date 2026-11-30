package com.callagent.gateway.pjsip.audio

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
}
