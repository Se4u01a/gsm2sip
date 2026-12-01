package com.callagent.gateway.config

import com.callagent.gateway.logging.LogLevel
import com.callagent.gateway.sip.engine.SipConfigValidator
import com.callagent.gateway.sip.engine.Stage1AudioMode

/**
 * Strict INI parser + schema/range/security validator for `gateway.ini` (TZ §4.1).
 *
 * Guarantees:
 *  - Unknown sections or unknown keys fail validation explicitly (typos are never silently ignored).
 *  - Legacy removed keys (`codec`, `call_monitor`) fail with an explicit migration error.
 *  - Invalid types/ranges/enums fail validation (never silently coerced to defaults).
 *  - Placeholder values (`callagent.pro`, `+49123123123123`) are rejected.
 *  - MMI/USSD sequences (`*`, `#`) in `own_number` / `own_number_slot_N` are rejected.
 *  - TLS/SRTP (`sip_tls=true`, `srtp_enabled=true`) fail explicitly in MVP without silent fallback.
 *  - Pure JVM domain validator — free of Android SDK types.
 */
object GatewayIniValidator {

  sealed class Result {
    data class Valid(
      val config: GatewayIniConfig,
      val warnings: List<String> = emptyList()
    ) : Result()

    data class Invalid(val errors: List<String>) : Result() {
      val summary: String get() = errors.joinToString("; ")
    }
  }

  private val ALLOWED_SECTIONS = setOf(
    "sip", "security", "media", "gsm", "audio", "sms", "logging", "recovery"
  )

  private val ALLOWED_KEYS: Map<String, Set<String>> = mapOf(
    "sip" to setOf(
      "server", "port", "user", "pass", "local_port", "autoconnect", "registration_expires_sec"
    ),
    "security" to setOf("sip_tls", "srtp_enabled", "use_stun"),
    "media" to setOf(
      "rtp_port_start", "rtp_port_range", "rtp_inactivity_timeout_sec",
      "stage1_audio_mode", "stage1_sip_only"
    ),
    "gsm" to setOf("own_number", "dial_timeout_sec"),
    "audio" to setOf("profile", "agent_vol_step", "audio_diag", "dump_audio"),
    "sms" to setOf("sms_forward_sip", "translit_ascii"),
    "logging" to setOf("level", "sip_trace", "max_file_size_kb", "max_files"),
    "recovery" to setOf(
      "reg_backoff_initial_sec", "reg_backoff_max_sec", "screen_off_wifi_rescue"
    )
  )

  private val SLOT_KEY_REGEX = Regex("""^own_number_slot_(\d+)$""")
  private val PLACEHOLDER_NUMBERS = setOf("+49123123123123", "49123123123123")
  private val PLACEHOLDER_SERVERS = setOf("callagent.pro")

  fun parseAndValidate(rawIniText: String): Result {
    val parsed = GatewayIniParser.parse(rawIniText)
    if (parsed is GatewayIniParser.Result.Failure) {
      return Result.Invalid(parsed.errors)
    }
    return validate((parsed as GatewayIniParser.Result.Success).sections)
  }

  fun validate(sections: Map<String, GatewayIniParser.ParsedSection>): Result {
    val errors = mutableListOf<String>()
    val warnings = mutableListOf<String>()

    // 1. Check unknown sections & unknown/removed keys.
    for ((sectionName, section) in sections) {
      if (sectionName !in ALLOWED_SECTIONS) {
        errors += "Line ${section.lineNumber}: unknown section '[$sectionName]'"
        continue
      }
      val allowedKeys = ALLOWED_KEYS.getValue(sectionName)
      for ((key, entry) in section.entries) {
        if (key == "codec") {
          errors += "Line ${entry.lineNumber}: legacy key 'codec' is not supported in gateway.ini " +
            "(server negotiates from PCMA, PCMU, G722 automatically)"
          continue
        }
        if (key == "call_monitor") {
          errors += "Line ${entry.lineNumber}: legacy key 'call_monitor' (Snoop) was removed with the GUI"
          continue
        }
        val isSlotKey = sectionName == "gsm" && SLOT_KEY_REGEX.matches(key)
        if (key !in allowedKeys && !isSlotKey) {
          errors += "Line ${entry.lineNumber}: unknown key '$key' in [$sectionName]"
        }
      }
    }

    // 2. [sip]
    val sipEntries = sections["sip"]?.entries.orEmpty()
    if (!sections.containsKey("sip")) {
      errors += "Missing required [sip] section"
    }
    val server = sipEntries["server"]?.value?.trim().orEmpty()
    if (server.isEmpty()) {
      errors += "[sip].server is required and must be non-empty"
    } else if (server.lowercase() in PLACEHOLDER_SERVERS) {
      errors += "[sip].server refuses placeholder value '$server'"
    }

    val user = sipEntries["user"]?.value?.trim().orEmpty()
    if (user.isEmpty()) {
      errors += "[sip].user is required and must be non-empty"
    }

    val pass = sipEntries["pass"]?.value ?: ""
    val port = parseIntInRange(sipEntries["port"], "[sip].port", 1, 65535, 5060, errors)
    val localPort = parseIntInRange(sipEntries["local_port"], "[sip].local_port", 1024, 65535, 5062, errors)
    val autoconnect = parseBoolean(sipEntries["autoconnect"], "[sip].autoconnect", true, errors)
    val registrationExpiresSec = parseIntInRange(
      sipEntries["registration_expires_sec"], "[sip].registration_expires_sec", 60, 86400, 1800, errors
    )

    // 3. [security]
    val secEntries = sections["security"]?.entries.orEmpty()
    val sipTls = parseBoolean(secEntries["sip_tls"], "[security].sip_tls", false, errors)
    val srtpEnabled = parseBoolean(secEntries["srtp_enabled"], "[security].srtp_enabled", false, errors)
    val useStun = parseBoolean(secEntries["use_stun"], "[security].use_stun", false, errors)
    if (srtpEnabled && !sipTls) {
      errors += "[security].srtp_enabled=true requires [security].sip_tls=true"
    }
    if (sipTls) {
      errors += "[security].sip_tls=true is not supported in MVP (refusing cleartext fallback)"
    }
    if (srtpEnabled) {
      errors += "[security].srtp_enabled=true is not supported in MVP (refusing cleartext fallback)"
    }

    // 4. [media]
    val mediaEntries = sections["media"]?.entries.orEmpty()
    val rtpPortStart = parseIntInRange(
      mediaEntries["rtp_port_start"], "[media].rtp_port_start", 1024, 65000, 30000, errors
    )
    val rtpPortRange = parseIntInRange(
      mediaEntries["rtp_port_range"], "[media].rtp_port_range", 4, 32768, 10000, errors
    )
    if (rtpPortStart + rtpPortRange > 65535) {
      errors += "[media].rtp_port_start ($rtpPortStart) + rtp_port_range ($rtpPortRange) exceeds 65535"
    }
    val rtpInactivityTimeoutSec = parseIntInRange(
      mediaEntries["rtp_inactivity_timeout_sec"], "[media].rtp_inactivity_timeout_sec", 5, 600, 30, errors
    )
    val stage1AudioMode = parseStage1AudioMode(mediaEntries["stage1_audio_mode"], errors)
    val stage1SipOnly = parseBoolean(
      mediaEntries["stage1_sip_only"], "[media].stage1_sip_only", false, errors
    )

    // 5. [gsm]
    val gsmEntries = sections["gsm"]?.entries.orEmpty()
    val ownNumber = validatePhoneNumber(
      gsmEntries["own_number"], "[gsm].own_number", errors
    )
    val ownNumberBySlot = LinkedHashMap<Int, String>()
    for ((key, entry) in gsmEntries) {
      val match = SLOT_KEY_REGEX.matchEntire(key) ?: continue
      val slot = match.groupValues[1].toIntOrNull()
      if (slot == null || slot < 0 || slot > 7) {
        errors += "Line ${entry.lineNumber}: invalid SIM slot index in '[gsm].$key' (expected 0..7)"
        continue
      }
      val num = validatePhoneNumber(entry, "[gsm].$key", errors)
      if (num.isNotEmpty()) {
        ownNumberBySlot[slot] = num
      }
    }
    val dialTimeoutSec = parseIntInRange(
      gsmEntries["dial_timeout_sec"], "[gsm].dial_timeout_sec", 10, 120, 45, errors
    )

    // 6. [audio]
    val audioEntries = sections["audio"]?.entries.orEmpty()
    val profile = parseAudioProfile(audioEntries["profile"], errors)
    val agentVolStep = parseIntInRange(
      audioEntries["agent_vol_step"], "[audio].agent_vol_step", -3, 3, 0, errors
    )
    val audioDiag = parseBoolean(audioEntries["audio_diag"], "[audio].audio_diag", false, errors)
    val dumpAudio = parseBoolean(audioEntries["dump_audio"], "[audio].dump_audio", false, errors)

    // 7. [sms]
    val smsEntries = sections["sms"]?.entries.orEmpty()
    val smsForwardSip = parseBoolean(
      smsEntries["sms_forward_sip"], "[sms].sms_forward_sip", false, errors
    )
    val translitAscii = parseBoolean(
      smsEntries["translit_ascii"], "[sms].translit_ascii", false, errors
    )

    // 8. [logging]
    val logEntries = sections["logging"]?.entries.orEmpty()
    val logLevel = parseLogLevel(logEntries["level"], errors)
    val sipTrace = parseBoolean(logEntries["sip_trace"], "[logging].sip_trace", false, errors)
    val maxFileSizeKb = parseIntInRange(
      logEntries["max_file_size_kb"], "[logging].max_file_size_kb", 64, 16384, 1024, errors
    )
    val maxFiles = parseIntInRange(
      logEntries["max_files"], "[logging].max_files", 1, 20, 5, errors
    )

    // 9. [recovery]
    val recEntries = sections["recovery"]?.entries.orEmpty()
    val regBackoffInitialSec = parseIntInRange(
      recEntries["reg_backoff_initial_sec"], "[recovery].reg_backoff_initial_sec", 5, 300, 15, errors
    )
    val regBackoffMaxSec = parseIntInRange(
      recEntries["reg_backoff_max_sec"], "[recovery].reg_backoff_max_sec", 15, 3600, 300, errors
    )
    if (regBackoffInitialSec > regBackoffMaxSec) {
      errors += "[recovery].reg_backoff_initial_sec ($regBackoffInitialSec) must be <= reg_backoff_max_sec ($regBackoffMaxSec)"
    }
    val screenOffWifiRescue = parseBoolean(
      recEntries["screen_off_wifi_rescue"], "[recovery].screen_off_wifi_rescue", true, errors
    )

    if (errors.isNotEmpty()) {
      return Result.Invalid(errors)
    }

    val config = GatewayIniConfig(
      sip = GatewayIniConfig.SipSection(
        server = server,
        port = port,
        user = user,
        pass = pass,
        localPort = localPort,
        autoconnect = autoconnect,
        registrationExpiresSec = registrationExpiresSec
      ),
      security = GatewayIniConfig.SecuritySection(
        sipTls = sipTls,
        srtpEnabled = srtpEnabled,
        useStun = useStun
      ),
      media = GatewayIniConfig.MediaSection(
        rtpPortStart = rtpPortStart,
        rtpPortRange = rtpPortRange,
        rtpInactivityTimeoutSec = rtpInactivityTimeoutSec,
        stage1AudioMode = stage1AudioMode,
        stage1SipOnly = stage1SipOnly
      ),
      gsm = GatewayIniConfig.GsmSection(
        ownNumber = ownNumber,
        ownNumberBySlot = ownNumberBySlot.toMap(),
        dialTimeoutSec = dialTimeoutSec
      ),
      audio = GatewayIniConfig.AudioSection(
        profile = profile,
        agentVolStep = agentVolStep,
        audioDiag = audioDiag,
        dumpAudio = dumpAudio
      ),
      sms = GatewayIniConfig.SmsSection(
        smsForwardSip = smsForwardSip,
        translitAscii = translitAscii
      ),
      logging = GatewayIniConfig.LoggingSection(
        level = logLevel,
        sipTrace = sipTrace,
        maxFileSizeKb = maxFileSizeKb,
        maxFiles = maxFiles
      ),
      recovery = GatewayIniConfig.RecoverySection(
        regBackoffInitialSec = regBackoffInitialSec,
        regBackoffMaxSec = regBackoffMaxSec,
        screenOffWifiRescue = screenOffWifiRescue
      )
    )

    // Cross-check against SipConfigValidator so domain rules never drift.
    when (val sipCheck = SipConfigValidator.validate(config.toSipConfig())) {
      is SipConfigValidator.Result.Invalid -> return Result.Invalid(sipCheck.errors)
      is SipConfigValidator.Result.Valid -> warnings += sipCheck.warnings
    }

    return Result.Valid(config, warnings)
  }

  private fun parseBoolean(
    entry: GatewayIniParser.EntryValue?,
    name: String,
    default: Boolean,
    errors: MutableList<String>
  ): Boolean {
    if (entry == null) return default
    return when (entry.value.trim().lowercase()) {
      "true", "1", "yes", "on" -> true
      "false", "0", "no", "off" -> false
      else -> {
        errors += "Line ${entry.lineNumber}: $name must be a boolean (true/false), got '${entry.value}'"
        default
      }
    }
  }

  private fun parseIntInRange(
    entry: GatewayIniParser.EntryValue?,
    name: String,
    min: Int,
    max: Int,
    default: Int,
    errors: MutableList<String>
  ): Int {
    if (entry == null) return default
    val parsed = entry.value.trim().toIntOrNull()
    if (parsed == null) {
      errors += "Line ${entry.lineNumber}: $name must be an integer, got '${entry.value}'"
      return default
    }
    if (parsed !in min..max) {
      errors += "Line ${entry.lineNumber}: $name=$parsed out of range ($min..$max)"
      return default
    }
    return parsed
  }

  private fun parseStage1AudioMode(
    entry: GatewayIniParser.EntryValue?,
    errors: MutableList<String>
  ): Stage1AudioMode {
    if (entry == null) return Stage1AudioMode.GSM_BRIDGE
    return when (entry.value.trim().lowercase()) {
      "gsm", "gsm_bridge" -> Stage1AudioMode.GSM_BRIDGE
      "silence" -> Stage1AudioMode.SILENCE
      "tone" -> Stage1AudioMode.TONE
      "loopback" -> Stage1AudioMode.LOOPBACK
      else -> {
        errors += "Line ${entry.lineNumber}: [media].stage1_audio_mode must be one of gsm|silence|tone|loopback, got '${entry.value}'"
        Stage1AudioMode.GSM_BRIDGE
      }
    }
  }

  private fun parseAudioProfile(
    entry: GatewayIniParser.EntryValue?,
    errors: MutableList<String>
  ): String {
    if (entry == null) return "auto"
    val normalized = entry.value.trim().lowercase()
    if (normalized !in GatewayIniConfig.ALLOWED_AUDIO_PROFILES) {
      errors += "Line ${entry.lineNumber}: [audio].profile='$normalized' is unknown " +
        "(allowed: ${GatewayIniConfig.ALLOWED_AUDIO_PROFILES.sorted().joinToString()})"
      return "auto"
    }
    return normalized
  }

  private fun parseLogLevel(
    entry: GatewayIniParser.EntryValue?,
    errors: MutableList<String>
  ): LogLevel {
    if (entry == null) return LogLevel.INFO
    val parsed = LogLevel.parseOrNull(entry.value)
    if (parsed == null) {
      errors += "Line ${entry.lineNumber}: [logging].level must be DEBUG|INFO|WARN|ERROR, got '${entry.value}'"
      return LogLevel.INFO
    }
    return parsed
  }

  private fun validatePhoneNumber(
    entry: GatewayIniParser.EntryValue?,
    name: String,
    errors: MutableList<String>
  ): String {
    if (entry == null) return ""
    val value = entry.value.trim()
    if (value.isEmpty()) return ""
    if (value in PLACEHOLDER_NUMBERS) {
      errors += "Line ${entry.lineNumber}: $name refuses placeholder number '$value'"
      return ""
    }
    if (value.contains('*') || value.contains('#')) {
      errors += "Line ${entry.lineNumber}: $name must not contain MMI/USSD characters (* or #)"
      return ""
    }
    val digits = value.filter { it in '0'..'9' }
    val validChars = value.all { it in '0'..'9' || it == '+' || it == '-' || it == ' ' }
    if (!validChars || digits.length < 3 || digits.length > 20) {
      errors += "Line ${entry.lineNumber}: $name has invalid phone number format '$value'"
      return ""
    }
    return value
  }
}
