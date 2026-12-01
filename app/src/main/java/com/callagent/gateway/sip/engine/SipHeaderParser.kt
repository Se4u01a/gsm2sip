package com.callagent.gateway.sip.engine

/**
 * Pure RFC 3261 / RFC 3325 header parsing and construction rules for gsm2sip.
 *
 * Rules (per TZ & PJSIP migration plan):
 *  - Incoming SIP -> GSM destination resolution:
 *      1) X-GSM-Forward header (trimmed, digits / leading '+')
 *      2) Request-URI user part (unless blank or equal to our own SIP username -> self-loop)
 *      If the selected destination contains '*' or '#' (MMI/USSD code), flag `isMmiCode = true`
 *      and `destinationNumber = null` so the orchestrator replies `403 Forbidden` instead of `484`.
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
    val outboundCallerId: String?,
    val isMmiCode: Boolean = false
  )

  private val ANONYMOUS_TOKENS = setOf("anonymous", "unknown", "restricted", "private", "unavailable")

  fun parseIncomingInvite(rawSipMessage: String, ownSipUsername: String): ParsedInvite {
    val headers = parseHeaders(rawSipMessage)
    val requestUriUser = parseRequestUriUser(rawSipMessage)

    val rawXForward = headers["x-gsm-forward"]?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    val rawRuri = requestUriUser?.takeUnless { it.equals(ownSipUsername, ignoreCase = true) }

    val destination: String?
    val isMmi: Boolean
    if (rawXForward != null && isMmiCandidate(rawXForward)) {
      destination = null
      isMmi = true
    } else {
      val xGsmForward = rawXForward?.let { normalizeDialable(it) }
      if (xGsmForward != null) {
        destination = xGsmForward
        isMmi = false
      } else if (rawRuri != null && isMmiCandidate(rawRuri)) {
        destination = null
        isMmi = true
      } else {
        destination = rawRuri?.let { normalizeDialable(it) }
        isMmi = false
      }
    }

    // RFC 3325 P-Asserted-Identity takes precedence over From; Remote-Party-ID is ignored.
    val paiUser = headers["p-asserted-identity"]?.firstOrNull()?.let { extractSipUser(it) }
    val fromUser = (headers["from"] ?: headers["f"])?.firstOrNull()?.let { extractSipUser(it) }
    val outboundCid = (paiUser ?: fromUser)
      ?.takeUnless { it.lowercase() in ANONYMOUS_TOKENS }
      ?.takeIf { it.isNotBlank() }

    return ParsedInvite(
      destinationNumber = destination,
      outboundCallerId = outboundCid,
      isMmiCode = isMmi
    )
  }

  /**
   * Returns true if [raw] (or the SIP user extracted from it) contains MMI/USSD markers ('*' or '#').
   */
  fun isMmiCandidate(raw: String): Boolean {
    val s = raw.trim()
    if (s.isEmpty() || s.lowercase() in ANONYMOUS_TOKENS) return false
    val candidate = extractSipUser(s) ?: s
    return candidate.contains('*') || candidate.contains('#')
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
    // RFC 3261 SIP userinfo: ASCII digits with optional leading '+' only (never unescaped '#').
    val safeUser = buildString {
      for (ch in cleanCaller) {
        when {
          ch in '0'..'9' -> append(ch)
          ch == '+' && isEmpty() -> append(ch)
        }
      }
    }
    if (!safeUser.any { it in '0'..'9' }) {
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
    val trimmed = headerOrUri.trim()
    val lt = trimmed.lastIndexOf('<')
    val uri = if (lt >= 0) {
      val gt = trimmed.indexOf('>', lt + 1)
      if (gt > lt) trimmed.substring(lt + 1, gt).trim() else trimmed.substring(lt + 1).trim()
    } else {
      trimmed
    }
    val address = uri.substringAfter(':', "").substringBefore('?').substringBefore(';')
    val user = when (uri.substringBefore(':').lowercase()) {
      "sip", "sips" -> address.substringBefore('@', "")
      "tel" -> address
      else -> return null
    }
    return user.takeIf { it.isNotEmpty() }
  }

  fun normalizeDialable(raw: String): String? {
    val s = raw.trim()
    if (s.isEmpty() || s.lowercase() in ANONYMOUS_TOKENS) return null
    // Extract SIP user if a full SIP URI was passed in X-GSM-Forward
    val candidate = extractSipUser(s) ?: s
    // Reject MMI/USSD strings ('*' / '#') so they can never reach TelecomManager.placeCall().
    val cleaned = buildString {
      for ((idx, ch) in candidate.withIndex()) {
        when {
          ch in '0'..'9' -> append(ch)
          ch == '+' && idx == 0 -> append(ch)
          ch == '-' || ch == ' ' || ch == '(' || ch == ')' -> {} // strip formatting
          else -> return null
        }
      }
    }
    // Must contain at least one ASCII digit
    return cleaned.takeIf { it.any { c -> c in '0'..'9' } }
  }
}
