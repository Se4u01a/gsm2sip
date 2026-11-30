package com.callagent.gateway.sip.engine

/**
 * Validates gateway SIP configuration according to the MVP security & protocol rules:
 *  - TLS and SRTP are explicitly NOT supported in MVP; enabling either MUST fail fast
 *    with a clear error (never silently fall back to cleartext).
 *  - Server host and username must be non-blank and must not rely on foreign placeholder defaults.
 *  - Ports and registration TTL must be in valid ranges.
 *  - STUN is always forced disabled in MVP (direct LAN/VPN FreeSWITCH deployment).
 *  - localIp is normalized to a clean IPv4/IPv6 literal or empty string (auto-detect).
 */
object SipConfigValidator {

  sealed class Result {
    data class Valid(
      val normalized: SipConfig,
      val warnings: List<String> = emptyList()
    ) : Result()

    data class Invalid(val errors: List<String>) : Result() {
      val summary: String get() = errors.joinToString("; ")
    }
  }

  private val PLACEHOLDER_SERVERS = setOf("callagent.pro")
  private val IPV4_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
  private val IPV6_REGEX = Regex("""^[0-9a-fA-F:]+$""")

  /**
   * Normalizes an advertised local IP address for SIP/RTP transport publicAddress.
   * Returns "" for blank, unspecified ("0.0.0.0", "::"), or syntactically invalid values.
   */
  fun normalizeLocalIp(raw: String): String {
    var trimmed = raw.trim()
    if (trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length > 2) {
      trimmed = trimmed.substring(1, trimmed.length - 1).trim()
    }
    if (trimmed.isEmpty() || trimmed == "0.0.0.0" || trimmed == "::" || trimmed == "0:0:0:0:0:0:0:0") {
      return ""
    }
    if (IPV4_REGEX.matches(trimmed)) {
      val parts = trimmed.split('.')
      if (parts.all { it.toIntOrNull()?.let { n -> n in 0..255 } == true }) {
        return trimmed
      }
      return ""
    }
    if (trimmed.contains(':') && IPV6_REGEX.matches(trimmed) && !trimmed.contains(":::")) {
      return trimmed
    }
    return ""
  }

  fun validate(config: SipConfig): Result {
    val errors = mutableListOf<String>()
    val warnings = mutableListOf<String>()

    if (config.tlsEnabled) {
      errors += "SIP TLS is disabled in MVP (refusing cleartext fallback)"
    }
    if (config.srtpEnabled) {
      errors += "SRTP is disabled in MVP (refusing cleartext fallback)"
    }

    val server = config.server.trim()
    val user = config.username.trim()
    if (server.isEmpty()) {
      errors += "SIP server address is empty"
    } else if (server.lowercase() in PLACEHOLDER_SERVERS) {
      errors += "Refusing placeholder SIP server '$server'"
    }

    if (user.isEmpty()) {
      errors += "SIP username is empty"
    }
    if (config.port !in 1..65535) {
      errors += "SIP server port out of range: ${config.port}"
    }
    if (config.localPort !in 1..65535) {
      errors += "Local SIP port out of range: ${config.localPort}"
    }
    if (config.rtpPortStart !in 1024..65000 || config.rtpPortRange < 4) {
      errors += "Invalid RTP port range: ${config.rtpPortStart}+${config.rtpPortRange}"
    }
    if (config.registrationExpiresSec < 60) {
      errors += "Registration expires too low: ${config.registrationExpiresSec}s (min 60s)"
    }

    if (config.stunEnabled) {
      warnings += "STUN is disabled in MVP; ignoring stunEnabled=true"
    }
    if (config.smsForwardSip) {
      warnings += "SMS forwarding over SIP MESSAGE is disabled in MVP; forcing off"
    }

    if (errors.isNotEmpty()) {
      return Result.Invalid(errors)
    }

    val normalized = config.copy(
      server = server,
      username = user,
      localIp = normalizeLocalIp(config.localIp),
      stunEnabled = false,
      smsForwardSip = false
    )
    return Result.Valid(normalized, warnings)
  }
}
