package com.callagent.gateway.config

/**
 * Strict INI parser for `gateway.ini` (TZ §4.1).
 *
 * Syntax rules:
 *  - Blank lines and full-line comments starting with `#` or `;` are ignored.
 *  - Every key must belong to a `[section]` header (`[A-Za-z0-9_]+`, case-insensitive).
 *  - Entries have the form `key = value` (`key` matches `[A-Za-z0-9_]+`, case-insensitive).
 *  - Duplicate keys within the same section are rejected with exact line numbers.
 *  - Values starting with `"` are parsed as double-quoted strings supporting `\"` and `\\`
 *    escapes; unquoted values are trimmed and preserve `#` / `;` characters so SIP passwords
 *    containing punctuation are never silently truncated.
 *  - Pure JVM domain parser — free of Android SDK types.
 */
object GatewayIniParser {

  data class EntryValue(
    val value: String,
    val lineNumber: Int
  )

  data class ParsedSection(
    val name: String,
    val lineNumber: Int,
    val entries: Map<String, EntryValue>
  )

  sealed class Result {
    data class Success(val sections: Map<String, ParsedSection>) : Result()
    data class Failure(val errors: List<String>) : Result() {
      val summary: String get() = errors.joinToString("; ")
    }
  }

  private val IDENTIFIER_REGEX = Regex("""^[a-z0-9_]+$""")

  fun parse(rawText: String): Result {
    val text = rawText.removePrefix("\uFEFF")
    val errors = mutableListOf<String>()
    val sectionOrder = LinkedHashMap<String, MutableMap<String, EntryValue>>()
    val sectionLines = HashMap<String, Int>()

    var currentSection: String? = null
    val lines = text.lineSequence().toList()

    for (idx in lines.indices) {
      val lineNumber = idx + 1
      val rawLine = lines[idx]
      val trimmed = rawLine.trim()
      if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith(";")) {
        continue
      }

      if (trimmed.startsWith("[")) {
        val closeIdx = trimmed.indexOf(']')
        if (closeIdx < 0) {
          errors += "Line $lineNumber: unclosed section header '$trimmed'"
          continue
        }
        val trailing = trimmed.substring(closeIdx + 1).trim()
        if (trailing.isNotEmpty() && !trailing.startsWith("#") && !trailing.startsWith(";")) {
          errors += "Line $lineNumber: unexpected trailing text after section header: '$trailing'"
          continue
        }
        val sectionName = trimmed.substring(1, closeIdx).trim().lowercase()
        if (sectionName.isEmpty() || !IDENTIFIER_REGEX.matches(sectionName)) {
          errors += "Line $lineNumber: invalid section name '[$sectionName]'"
          continue
        }
        currentSection = sectionName
        if (!sectionOrder.containsKey(sectionName)) {
          sectionOrder[sectionName] = LinkedHashMap()
          sectionLines[sectionName] = lineNumber
        }
        continue
      }

      val eqIdx = trimmed.indexOf('=')
      if (eqIdx < 0) {
        errors += "Line $lineNumber: expected 'key = value' syntax"
        continue
      }
      val section = currentSection
      if (section == null) {
        errors += "Line $lineNumber: key-value entry outside any [section]"
        continue
      }

      val key = trimmed.substring(0, eqIdx).trim().lowercase()
      if (key.isEmpty() || !IDENTIFIER_REGEX.matches(key)) {
        errors += "Line $lineNumber: invalid key name '$key' in [$section]"
        continue
      }

      val rawVal = trimmed.substring(eqIdx + 1).trim()
      val parsedVal = parseValue(rawVal, lineNumber, errors) ?: continue

      val map = sectionOrder.getValue(section)
      val existing = map[key]
      if (existing != null) {
        errors += "Line $lineNumber: duplicate key '$key' in [$section] (first defined on line ${existing.lineNumber})"
        continue
      }
      map[key] = EntryValue(value = parsedVal, lineNumber = lineNumber)
    }

    if (errors.isNotEmpty()) {
      return Result.Failure(errors)
    }

    val sections = LinkedHashMap<String, ParsedSection>()
    for ((name, entries) in sectionOrder) {
      sections[name] = ParsedSection(
        name = name,
        lineNumber = sectionLines.getValue(name),
        entries = entries.toMap()
      )
    }
    return Result.Success(sections)
  }

  private fun parseValue(rawVal: String, lineNumber: Int, errors: MutableList<String>): String? {
    if (!rawVal.startsWith("\"")) {
      return rawVal
    }
    val sb = StringBuilder()
    var i = 1
    var closed = false
    while (i < rawVal.length) {
      val ch = rawVal[i]
      if (ch == '\\' && i + 1 < rawVal.length) {
        val next = rawVal[i + 1]
        when (next) {
          '"', '\\' -> {
            sb.append(next)
            i += 2
            continue
          }

          'n' -> {
            sb.append('\n')
            i += 2
            continue
          }

          't' -> {
            sb.append('\t')
            i += 2
            continue
          }

          else -> {
            sb.append('\\').append(next)
            i += 2
            continue
          }
        }
      }
      if (ch == '"') {
        closed = true
        val trailing = rawVal.substring(i + 1).trim()
        if (trailing.isNotEmpty() && !trailing.startsWith("#") && !trailing.startsWith(";")) {
          errors += "Line $lineNumber: unexpected characters after closing quote: '$trailing'"
          return null
        }
        break
      }
      sb.append(ch)
      i++
    }
    if (!closed) {
      errors += "Line $lineNumber: unterminated double-quoted string"
      return null
    }
    return sb.toString()
  }
}
