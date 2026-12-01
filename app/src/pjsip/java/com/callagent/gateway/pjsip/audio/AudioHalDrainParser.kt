package com.callagent.gateway.pjsip.audio

/**
 * Pure parser for `dumpsys media.audio_flinger` output used to check whether Qualcomm's
 * deep-buffer `AUDIO_DEVICE_OUT_TELEPHONY_TX` output has returned to standby after a call ends.
 */
object AudioHalDrainParser {

  private val OUTPUT_BLOCK_SPLIT = Regex("(?=\\r?\\n\\s*Output devices:)")
  private val NEXT_THREAD_SECTION = Regex(
    "(?m)^(?:Output|Input|Direct output|Offload|Mmap|Duplicating)\\s+thread\\b"
  )
  private val STANDBY_VALUE = Regex("(?m)^\\s+Standby:\\s*(yes|no)\\b")
  private val INTERESTING_LINE = Regex(
    "(Output devices:|Blocked in write:|Hal stream dump:|Standby:|Suspended:|Active tracks|Fast tracks|MixerThread|DirectOutputThread)",
    RegexOption.IGNORE_CASE
  )

  private fun extractTelephonyTxBlocks(audioFlingerDump: String): List<String> {
    return audioFlingerDump.split(OUTPUT_BLOCK_SPLIT)
      .map { raw ->
        val trimmed = raw.trimStart('\r', '\n')
        val nextSection = NEXT_THREAD_SECTION.find(trimmed)
        if (nextSection != null && nextSection.range.first > 0) {
          trimmed.substring(0, nextSection.range.first)
        } else {
          trimmed
        }
      }
      .filter { block ->
        val headerLine = block.lineSequence()
          .map { it.trim() }
          .firstOrNull { it.startsWith("Output devices:") }
        headerLine?.contains("AUDIO_DEVICE_OUT_TELEPHONY_TX") == true
      }
  }

  private fun isHalStandbyYes(block: String): Boolean {
    val halIdx = block.indexOf("Hal stream dump:")
    if (halIdx < 0) return false
    val halSection = block.substring(halIdx + "Hal stream dump:".length)
    val match = STANDBY_VALUE.find(halSection) ?: return false
    return match.groupValues[1] == "yes"
  }

  /**
   * Returns true iff [audioFlingerDump] is non-blank and either contains no
   * `AUDIO_DEVICE_OUT_TELEPHONY_TX` output blocks, or every such block reports
   * `Blocked in write: no` and `Standby: yes` inside its `Hal stream dump:` section.
   */
  fun isTelephonyTxReady(audioFlingerDump: String): Boolean {
    if (audioFlingerDump.isBlank()) return false
    val blocks = extractTelephonyTxBlocks(audioFlingerDump)
    return blocks.isEmpty() || blocks.all { block ->
      block.contains("Blocked in write: no") && isHalStandbyYes(block)
    }
  }

  /**
   * Build a compact one-line diagnostic summary of `AUDIO_DEVICE_OUT_TELEPHONY_TX`
   * blocks in [audioFlingerDump] for timeout logging.
   */
  fun describeTelephonyTxState(audioFlingerDump: String, maxChars: Int = 240): String {
    if (audioFlingerDump.isBlank()) return "dump=empty"
    val blocks = extractTelephonyTxBlocks(audioFlingerDump)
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
