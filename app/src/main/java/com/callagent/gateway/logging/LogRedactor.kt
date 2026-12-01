package com.callagent.gateway.logging

/**
 * Secret and sensitive payload redactor for gateway logs and diagnostic SIP traces (TZ §4.3).
 *
 * Strictly ensures the following never reach logcat or rotating log files:
 *  - SIP passwords and config/key-value secrets (`pass`, `password`, `secret`, `auth_pass`)
 *  - SIP Digest auth tokens (`Authorization` / `Proxy-Authorization` `response`, `nonce`, `cnonce`, `opaque`)
 *  - SRTP SDP inline keying material (`a=crypto:... inline:<key>`)
 *  - SMS text bodies in logs or SIP `MESSAGE` payloads
 */
object LogRedactor {

  private const val REDACTED = "<REDACTED>"

  // Matches Authorization / Proxy-Authorization digest fields.
  private val AUTH_PARAM_REGEX = Regex(
    """(?i)\b(response|nonce|cnonce|opaque)\s*=\s*"([^"]*)" """.trim()
  )
  private val AUTH_PARAM_UNQUOTED_REGEX = Regex(
    """(?i)\b(response|nonce|cnonce|opaque)\s*=\s*([^,\s;\r\n"]+)"""
  )
  private val AUTH_HEADER_LINE_REGEX = Regex(
    """(?im)^((?:Proxy-)?Authorization\s*:\s*)(.+)$"""
  )

  // Matches SRTP inline keys in SDP: a=crypto:1 AES_CM_128_HMAC_SHA1_80 inline:<base64key>...
  private val SRTP_INLINE_REGEX = Regex(
    """(?i)\b(inline:)([^\s|;\r\n]+)"""
  )

  // Matches key=value or key: value password/secret tokens.
  private val SECRET_KV_QUOTED_REGEX = Regex(
    """(?i)\b(pass|password|secret|auth_pass|sip_pass)\s*([=:])\s*"([^"]*)""""
  )
  private val SECRET_KV_UNQUOTED_REGEX = Regex(
    """(?i)\b(pass|password|secret|auth_pass|sip_pass)\s*([=:])\s*([^\s,;\r\n)}\]]+)"""
  )
  private val SECRET_JSON_REGEX = Regex(
    """(?i)"(pass|password|secret|auth_pass|sip_pass|sms_text|body)"\s*:\s*"((?:\\.|[^"\\])*)""""
  )

  // Matches SMS text fields logged as sms_text=... / sms_body=...
  private val SMS_KV_REGEX = Regex(
    """(?i)\b(sms_text|sms_body)\s*=\s*(.+)$"""
  )

  private val SIP_MESSAGE_START_REGEX = Regex("""(?im)^MESSAGE\s+sips?:""")
  private val SIP_MESSAGE_CSEQ_REGEX = Regex("""(?im)^CSeq\s*:\s*\d+\s+MESSAGE\b""")

  /**
   * Redacts secrets in an ordinary log line.
   */
  fun redact(message: String): String {
    if (message.isEmpty()) return message
    var out = message
    out = AUTH_HEADER_LINE_REGEX.replace(out) { m ->
      val prefix = m.groupValues[1]
      val body = redactAuthHeaderValue(m.groupValues[2])
      prefix + body
    }
    out = AUTH_PARAM_REGEX.replace(out) { m ->
      "${m.groupValues[1]}=\"$REDACTED\""
    }
    out = SRTP_INLINE_REGEX.replace(out) { m ->
      "${m.groupValues[1]}$REDACTED"
    }
    out = SECRET_JSON_REGEX.replace(out) { m ->
      "\"${m.groupValues[1]}\":\"$REDACTED\""
    }
    out = SECRET_KV_QUOTED_REGEX.replace(out) { m ->
      "${m.groupValues[1]}${m.groupValues[2]}\"$REDACTED\""
    }
    out = SECRET_KV_UNQUOTED_REGEX.replace(out) { m ->
      val value = m.groupValues[3]
      // Preserve explicit non-secret status tokens like pass=<set> / pass=<empty>.
      if (value == "<set>" || value == "<empty>" || value == REDACTED) {
        m.value
      } else {
        "${m.groupValues[1]}${m.groupValues[2]}$REDACTED"
      }
    }
    out = SMS_KV_REGEX.replace(out) { m ->
      "${m.groupValues[1]}=$REDACTED"
    }
    return out
  }

  /**
   * Redacts a multi-line SIP wire trace (only emitted when `logging.sip_trace = true`).
   * In addition to standard secret redaction, strips the message body of any SIP `MESSAGE`
   * request/response so SMS text is never written to logs.
   */
  fun redactSipTrace(rawSipMessage: String): String {
    if (rawSipMessage.isEmpty()) return rawSipMessage
    val sepCrlf = rawSipMessage.indexOf("\r\n\r\n")
    val sepLf = rawSipMessage.indexOf("\n\n")
    val splitIdx: Int
    val sepLen: Int
    when {
      sepCrlf >= 0 && (sepLf < 0 || sepCrlf < sepLf) -> {
        splitIdx = sepCrlf
        sepLen = 4
      }

      sepLf >= 0 -> {
        splitIdx = sepLf
        sepLen = 2
      }

      else -> {
        splitIdx = -1
        sepLen = 0
      }
    }

    if (splitIdx >= 0) {
      val headers = rawSipMessage.substring(0, splitIdx)
      val separator = rawSipMessage.substring(splitIdx, splitIdx + sepLen)
      val body = rawSipMessage.substring(splitIdx + sepLen)
      val isSipMessage =
        SIP_MESSAGE_START_REGEX.containsMatchIn(headers) ||
          SIP_MESSAGE_CSEQ_REGEX.containsMatchIn(headers)
      val redactedHeaders = redact(headers)
      val redactedBody = if (isSipMessage && body.isNotEmpty()) {
        "<SMS BODY REDACTED (${body.toByteArray(Charsets.UTF_8).size} bytes)>"
      } else {
        redact(body)
      }
      return redactedHeaders + separator + redactedBody
    }

    return redact(rawSipMessage)
  }

  private fun redactAuthHeaderValue(value: String): String {
    var out = AUTH_PARAM_REGEX.replace(value) { m ->
      "${m.groupValues[1]}=\"$REDACTED\""
    }
    out = AUTH_PARAM_UNQUOTED_REGEX.replace(out) { m ->
      val v = m.groupValues[2]
      if (v == REDACTED) m.value else "${m.groupValues[1]}=$REDACTED"
    }
    // If Basic/Bearer or non-Digest auth scheme is ever seen, redact the credential blob.
    if (out.trimStart().startsWith("Basic ", ignoreCase = true) ||
      out.trimStart().startsWith("Bearer ", ignoreCase = true)
    ) {
      val scheme = out.trimStart().substringBefore(' ')
      return "$scheme $REDACTED"
    }
    return out
  }
}
