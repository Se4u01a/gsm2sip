package com.callagent.gateway.pjsip.audio

/**
 * Pure parser for `dumpsys media.audio_flinger` output used to check whether Qualcomm's
 * deep-buffer `AUDIO_DEVICE_OUT_TELEPHONY_TX` output has returned to standby after a call ends.
 */
object AudioHalDrainParser {

  private val OUTPUT_BLOCK_SPLIT = Regex("(?=\\n\\s*Output devices:)")
  private val HAL_STANDBY_YES = Regex("Hal stream dump:\\s*Standby: yes")

  /**
   * Returns true iff [audioFlingerDump] is non-blank and either contains no
   * `AUDIO_DEVICE_OUT_TELEPHONY_TX` output blocks, or every such block reports
   * `Blocked in write: no` and `Hal stream dump: Standby: yes`.
   */
  fun isTelephonyTxReady(audioFlingerDump: String): Boolean {
    if (audioFlingerDump.isBlank()) return false
    val blocks = audioFlingerDump.split(OUTPUT_BLOCK_SPLIT)
      .filter { it.contains("AUDIO_DEVICE_OUT_TELEPHONY_TX") }
    return blocks.isEmpty() || blocks.all { block ->
      block.contains("Blocked in write: no") && HAL_STANDBY_YES.containsMatchIn(block)
    }
  }
}
