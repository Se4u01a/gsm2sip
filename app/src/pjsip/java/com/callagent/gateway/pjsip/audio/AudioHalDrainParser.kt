package com.callagent.gateway.pjsip.audio

/**
 * Pure parser for `dumpsys media.audio_flinger` output used to check whether Qualcomm's
 * deep-buffer `AUDIO_DEVICE_OUT_TELEPHONY_TX` output has returned to standby after a call ends.
 */
object AudioHalDrainParser {

  private val OUTPUT_BLOCK_SPLIT = Regex("(?=\\r?\\n\\s*Output devices:)")
  private val OUTPUT_DEVICES_LINE = Regex("(?m)^\\s*Output devices:")
  private val DUMP_TIMEOUT_MARKER = Regex("DUMP TIMEOUT", RegexOption.IGNORE_CASE)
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
   * Returns true iff [audioFlingerDump] contains at least one `Output devices:` thread header
   * (as opposed to an empty response, shell/binder error, or timeout before any output thread).
   */
  fun hasUsableOutput(audioFlingerDump: String): Boolean {
    if (audioFlingerDump.isBlank()) return false
    return OUTPUT_DEVICES_LINE.containsMatchIn(audioFlingerDump)
  }

  /**
   * Returns true iff [audioFlingerDump] contains usable output-thread sections and either:
   *  - has `AUDIO_DEVICE_OUT_TELEPHONY_TX` blocks and every such block reports
   *    `Blocked in write: no` and `Standby: yes` inside its `Hal stream dump:` section
   *    (even if a later trailing thread hit `DUMP TIMEOUT`), or
   *  - has no `AUDIO_DEVICE_OUT_TELEPHONY_TX` blocks and did not hit `DUMP TIMEOUT` before
   *    finishing the thread list.
   */
  fun isTelephonyTxReady(audioFlingerDump: String): Boolean {
    if (!hasUsableOutput(audioFlingerDump)) return false
    val blocks = extractTelephonyTxBlocks(audioFlingerDump)
    if (blocks.isEmpty()) {
      return !DUMP_TIMEOUT_MARKER.containsMatchIn(audioFlingerDump)
    }
    return blocks.all { block ->
      block.contains("Blocked in write: no") && isHalStandbyYes(block)
    }
  }

  /**
   * Build a compact one-line diagnostic summary of `AUDIO_DEVICE_OUT_TELEPHONY_TX`
   * blocks (or dump failure reason) in [audioFlingerDump] for timeout logging.
   */
  fun describeTelephonyTxState(audioFlingerDump: String, maxChars: Int = 240): String {
    if (audioFlingerDump.isBlank()) return "dump=empty"
    if (!hasUsableOutput(audioFlingerDump)) {
      val snippet = audioFlingerDump.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .take(2)
        .joinToString("; ")
      val full = "dump=no-output-threads [$snippet]"
      return if (full.length <= maxChars) full else full.take(maxChars - 3) + "..."
    }
    val blocks = extractTelephonyTxBlocks(audioFlingerDump)
    if (blocks.isEmpty()) {
      return if (DUMP_TIMEOUT_MARKER.containsMatchIn(audioFlingerDump)) {
        "blocks=0 (dump timeout before TELEPHONY_TX)"
      } else {
        "blocks=0 (ready)"
      }
    }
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
