package com.callagent.gateway.pjsip.audio

/**
 * Pure parser for `dumpsys media.audio_flinger` output used to check whether Qualcomm's
 * deep-buffer `AUDIO_DEVICE_OUT_TELEPHONY_TX` output has returned to standby after a call ends.
 */
object AudioHalDrainParser {

  private val OUTPUT_BLOCK_SPLIT = Regex("(?=\\n\\s*Output devices:)")
  private val HAL_STANDBY_YES = Regex("Hal stream dump:\\s*Standby: yes")
  private val INTERESTING_LINE = Regex(
    "(Output devices:|Blocked in write:|Hal stream dump:|Standby:|Suspended:|Active tracks|Fast tracks|MixerThread|DirectOutputThread)",
    RegexOption.IGNORE_CASE
  )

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

  /**
   * Build a compact one-line diagnostic summary of `AUDIO_DEVICE_OUT_TELEPHONY_TX`
   * blocks in [audioFlingerDump] for timeout logging.
   */
  fun describeTelephonyTxState(audioFlingerDump: String, maxChars: Int = 240): String {
    if (audioFlingerDump.isBlank()) return "dump=empty"
    val blocks = audioFlingerDump.split(OUTPUT_BLOCK_SPLIT)
      .filter { it.contains("AUDIO_DEVICE_OUT_TELEPHONY_TX") }
    if (blocks.isEmpty()) return "blocks=0 (ready)"
    val summary = blocks.mapIndexed { idx, block ->
      val keyLines = block.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && INTERESTING_LINE.containsMatchIn(it) }
        .take(6)
        .joinToString("; ")
      val content = keyLines.ifEmpty {
        block.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.take(3).joinToString("; ")
      }
      "#$idx[$content]"
    }.joinToString(" ")
    val prefix = "blocks=${blocks.size} "
    val full = prefix + summary
    return if (full.length <= maxChars) full else full.take(maxChars - 3) + "..."
  }
}
