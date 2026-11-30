package com.callagent.gateway.sip.engine

/**
 * Pure RFC 3261 / RFC 3325 header parsing and construction rules for gsm2sip.
 *
 * Rules (per TZ & PJSIP migration plan):
 *  - Incoming SIP -> GSM destination resolution:
 *      1) X-GSM-Forward header (trimmed, digits / leading '+')
 *      2) Request-URI user part (unless blank or equal to our own SIP username -> self-loop)
 *      If neither yields a valid dialable destination -> return null (caller replies 484 Address Incomplete).
 *  - Incoming SIP -> GSM outbound Caller ID (for dual-SIM selection):
 *      1) P-Asserted-Identity (RFC 3325, trusted only because source IP was validated by C++ filter)
 *      2) From header user part
 *      Remote-Party-ID is intentionally NOT used.
 *  - Outgoing GSM -> SIP Caller ID:
 *      Always sends P-Asserted-Identity: <sip:<caller>@<server>> (or <sip:anonymous@anonymous.invalid>
 *      when caller number is withheld/unknown). Never sends P-Preferred-Identity.
 *      From remains the gateway SIP account.
 */
object SipHeaderParser {

  data class ParsedInvite(
    val destinationNumber: String?,
    val outboundCallerId: String?
  )

  private val ANONYMOUS_TOKENS = setOf("anonymous", "unknown", "restricted", "private", "unavailable")

  fun parseIncomingInvite(rawSipMessage: String, ownSipUsername: String): ParsedInvite {
    val headers = parseHeaders(rawSipMessage)
    val requestUriUser = parseRequestUriUser(rawSipMessage)

    val xGsmForward = headers["x-gsm-forward"]?.firstOrNull()?.let { normalizeDialable(it) }
    val ruriCandidate = requestUriUser
      ?.takeUnless { it.equals(ownSipUsername, ignoreCase = true) }
      ?.let { normalizeDialable(it) }

    val destination = xGsmForward ?: ruriCandidate

    // RFC 3325 P-Asserted-Identity takes precedence over From; Remote-Party-ID is ignored.
    val paiUser = headers["p-asserted-identity"]?.firstOrNull()?.let { extractSipUser(it) }
    val fromUser = (headers["from"] ?: headers["f"])?.firstOrNull()?.let { extractSipUser(it) }
    val outboundCid = (paiUser ?: fromUser)
      ?.takeUnless { it.lowercase() in ANONYMOUS_TOKENS }
      ?.takeIf { it.isNotBlank() }

    return ParsedInvite(
      destinationNumber = destination,
      outboundCallerId = outboundCid
    )
  }

  /**
   * Builds the value of the outgoing P-Asserted-Identity header for a GSM -> SIP call.
   */
  fun buildPAssertedIdentityValue(callerNumber: String?, serverHost: String): String {
    val cleanCaller = callerNumber?.trim().orEmpty()
    val isAnonymous = cleanCaller.isEmpty() || cleanCaller.lowercase() in ANONYMOUS_TOKENS
    if (isAnonymous) {
      return "<sip:anonymous@anonymous.invalid>"
    }
    val safeUser = cleanCaller.filter { it.isDigit() || it == '+' || it == '*' || it == '#' }
    if (safeUser.isEmpty()) {
      return "<sip:anonymous@anonymous.invalid>"
    }
    return "<sip:$safeUser@${serverHost.trim()}>"
  }

  fun buildTargetSipUri(targetNumber: String, serverHost: String, serverPort: Int): String {
    val cleanTarget = targetNumber.trim()
    val cleanHost = serverHost.trim()
    return if (serverPort == 5060) {
      "sip:$cleanTarget@$cleanHost"
    } else {
      "sip:$cleanTarget@$cleanHost:$serverPort"
    }
  }

  fun parseHeaders(rawSipMessage: String): Map<String, List<String>> {
    val result = LinkedHashMap<String, MutableList<String>>()
    val headerBlock = rawSipMessage.substringBefore("\r\n\r\n").substringBefore("\n\n")
    val lines = headerBlock.lines()
    if (lines.size <= 1) return emptyMap()

    var currentName: String? = null
    val currentValue = StringBuilder()

    fun flush() {
      val name = currentName ?: return
      result.getOrPut(name) { mutableListOf() }.add(currentValue.toString().trim())
      currentName = null
      currentValue.setLength(0)
    }

    // Skip start line (index 0)
    for (i in 1 until lines.size) {
      val line = lines[i]
      if (line.isEmpty()) break
      if (line[0] == ' ' || line[0] == '\t') {
        // RFC 3261 header line folding
        if (currentName != null) {
          currentValue.append(' ').append(line.trim())
        }
      } else {
        flush()
        val colon = line.indexOf(':')
        if (colon > 0) {
          currentName = line.substring(0, colon).trim().lowercase()
          currentValue.append(line.substring(colon + 1).trim())
        }
      }
    }
    flush()
    return result
  }

  fun parseRequestUriUser(rawSipMessage: String): String? {
    val firstLine = rawSipMessage.lineSequence().firstOrNull()?.trim() ?: return null
    val parts = firstLine.split(Regex("\\s+"))
    if (parts.size < 2) return null
    return extractSipUser(parts[1])
  }

  fun extractSipUser(headerOrUri: String): String? {
    val s = headerOrUri.trim()
    val uriStart = s.indexOf("sip:", ignoreCase = true)
      .takeIf { it >= 0 }
      ?: s.indexOf("sips:", ignoreCase = true).takeIf { it >= 0 }
      ?: s.indexOf("tel:", ignoreCase = true).takeIf { it >= 0 }
      ?: return null

    val afterScheme = s.substring(s.indexOf(':', uriStart) + 1)
    val endIdx = afterScheme.indexOfAny(charArrayOf('@', ';', '>', ' ', '\t', '?'))
    val rawUser = if (endIdx >= 0) afterScheme.substring(0, endIdx) else afterScheme
    val trimmed = rawUser.trim()
    return trimmed.takeIf { it.isNotEmpty() }
  }

  fun normalizeDialable(raw: String): String? {
    val s = raw.trim()
    if (s.isEmpty() || s.lowercase() in ANONYMOUS_TOKENS) return null
    // Extract SIP user if a full SIP URI was passed in X-GSM-Forward
    val candidate = if (s.contains("sip:", ignoreCase = true) || s.contains("tel:", ignoreCase = true)) {
      extractSipUser(s) ?: return null
    } else {
      s
    }
    val cleaned = buildString {
      for ((idx, ch) in candidate.withIndex()) {
        when {
          ch.isDigit() -> append(ch)
          ch == '+' && idx == 0 -> append(ch)
          ch == '*' || ch == '#' -> append(ch)
          ch == '-' || ch == ' ' || ch == '(' || ch == ')' -> {} // strip formatting
        }
      }
    }
    // Must contain at least one digit
    return cleaned.takeIf { it.any { c -> c.isDigit() } }
  }
}
