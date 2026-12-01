package com.callagent.gateway.config

import com.callagent.gateway.logging.LogLevel
import com.callagent.gateway.sip.engine.SipConfig
import com.callagent.gateway.sip.engine.Stage1AudioMode

/**
 * Strongly-typed, immutable configuration model for `gateway.ini` (TZ §4.1).
 *
 * Covers all 8 sections: `[sip]`, `[security]`, `[media]`, `[gsm]`,
 * `[audio]`, `[sms]`, `[logging]`, `[recovery]`.
 *
 * Pure JVM domain model — free of Android SDK and PJSUA2 types.
 */
data class GatewayIniConfig(
  val sip: SipSection,
  val security: SecuritySection = SecuritySection(),
  val media: MediaSection = MediaSection(),
  val gsm: GsmSection = GsmSection(),
  val audio: AudioSection = AudioSection(),
  val sms: SmsSection = SmsSection(),
  val logging: LoggingSection = LoggingSection(),
  val recovery: RecoverySection = RecoverySection()
) {

  data class SipSection(
    val server: String,
    val port: Int = 5060,
    val user: String,
    val pass: String = "",
    val localPort: Int = 5062,
    val autoconnect: Boolean = true,
    val registrationExpiresSec: Int = 1800
  )

  data class SecuritySection(
    val sipTls: Boolean = false,
    val srtpEnabled: Boolean = false,
    val useStun: Boolean = false
  )

  data class MediaSection(
    val rtpPortStart: Int = 30000,
    val rtpPortRange: Int = 10000,
    val rtpInactivityTimeoutSec: Int = 30,
    val stage1AudioMode: Stage1AudioMode = Stage1AudioMode.GSM_BRIDGE,
    val stage1SipOnly: Boolean = false
  )

  data class GsmSection(
    val ownNumber: String = "",
    val ownNumberBySlot: Map<Int, String> = emptyMap(),
    val dialTimeoutSec: Int = 45
  ) {
    fun resolveOwnNumberForSlot(slot: Int?): String {
      if (slot != null && slot >= 0) {
        ownNumberBySlot[slot]?.takeIf { it.isNotBlank() }?.let { return it }
      }
      return ownNumber
    }
  }

  data class AudioSection(
    val profile: String = "auto",
    val agentVolStep: Int = 0,
    val audioDiag: Boolean = false,
    val dumpAudio: Boolean = false
  )

  data class SmsSection(
    val smsForwardSip: Boolean = false,
    val translitAscii: Boolean = false
  )

  data class LoggingSection(
    val level: LogLevel = LogLevel.INFO,
    val sipTrace: Boolean = false,
    val maxFileSizeKb: Int = 1024,
    val maxFiles: Int = 5
  )

  data class RecoverySection(
    val regBackoffInitialSec: Int = 15,
    val regBackoffMaxSec: Int = 300,
    val screenOffWifiRescue: Boolean = true
  )

  /** Converts this INI configuration into the SIP engine contract [SipConfig]. */
  fun toSipConfig(localIp: String = ""): SipConfig = SipConfig(
    server = sip.server,
    port = sip.port,
    username = sip.user,
    password = sip.pass,
    localIp = localIp,
    localPort = sip.localPort,
    rtpPortStart = media.rtpPortStart,
    rtpPortRange = media.rtpPortRange,
    registrationExpiresSec = sip.registrationExpiresSec,
    tlsEnabled = security.sipTls,
    srtpEnabled = security.srtpEnabled,
    stunEnabled = security.useStun,
    smsForwardSip = sms.smsForwardSip,
    stage1AudioMode = media.stage1AudioMode,
    regBackoffInitialSec = recovery.regBackoffInitialSec,
    regBackoffMaxSec = recovery.regBackoffMaxSec,
    sipTraceEnabled = logging.sipTrace
  )

  /**
   * Returns true if switching from [other] to `this` requires tearing down and rebuilding
   * the SIP/orchestrator runtime (and therefore MUST be deferred until the active call
   * finishes per TZ §4.2).
   *
   * Non-disruptive parameters (`logging.*`, `audio.agent_vol_step`, `audio.audio_diag`,
   * `sms.translit_ascii`, `recovery.screen_off_wifi_rescue`) can be applied live without
   * disturbing an active call.
   */
  fun requiresRuntimeRestartComparedTo(other: GatewayIniConfig): Boolean {
    if (sip != other.sip) return true
    if (security != other.security) return true
    if (media != other.media) return true
    if (gsm != other.gsm) return true
    if (audio.profile != other.audio.profile) return true
    if (audio.dumpAudio != other.audio.dumpAudio) return true
    if (sms.smsForwardSip != other.sms.smsForwardSip) return true
    if (recovery.regBackoffInitialSec != other.recovery.regBackoffInitialSec) return true
    if (recovery.regBackoffMaxSec != other.recovery.regBackoffMaxSec) return true
    return false
  }

  /**
   * Returns a copy of `this` keeping all restart-requiring fields while overlaying every
   * non-disruptive live-updatable parameter from [source] (`logging.*`, `audio.agent_vol_step`,
   * `audio.audio_diag`, `sms.translit_ascii`, `recovery.screen_off_wifi_rescue`).
   */
  fun withLiveSettingsFrom(source: GatewayIniConfig): GatewayIniConfig = copy(
    audio = audio.copy(
      agentVolStep = source.audio.agentVolStep,
      audioDiag = source.audio.audioDiag
    ),
    sms = sms.copy(
      translitAscii = source.sms.translitAscii
    ),
    logging = source.logging,
    recovery = recovery.copy(
      screenOffWifiRescue = source.recovery.screenOffWifiRescue
    )
  )

  /**
   * Lists `section.key` names that differ from [other] — strictly WITHOUT secret values.
   */
  fun diffKeys(other: GatewayIniConfig): List<String> {
    val changed = mutableListOf<String>()
    if (sip.server != other.sip.server) changed += "sip.server"
    if (sip.port != other.sip.port) changed += "sip.port"
    if (sip.user != other.sip.user) changed += "sip.user"
    if (sip.pass != other.sip.pass) changed += "sip.pass"
    if (sip.localPort != other.sip.localPort) changed += "sip.local_port"
    if (sip.autoconnect != other.sip.autoconnect) changed += "sip.autoconnect"
    if (sip.registrationExpiresSec != other.sip.registrationExpiresSec) changed += "sip.registration_expires_sec"

    if (security.sipTls != other.security.sipTls) changed += "security.sip_tls"
    if (security.srtpEnabled != other.security.srtpEnabled) changed += "security.srtp_enabled"
    if (security.useStun != other.security.useStun) changed += "security.use_stun"

    if (media.rtpPortStart != other.media.rtpPortStart) changed += "media.rtp_port_start"
    if (media.rtpPortRange != other.media.rtpPortRange) changed += "media.rtp_port_range"
    if (media.rtpInactivityTimeoutSec != other.media.rtpInactivityTimeoutSec) changed += "media.rtp_inactivity_timeout_sec"
    if (media.stage1AudioMode != other.media.stage1AudioMode) changed += "media.stage1_audio_mode"
    if (media.stage1SipOnly != other.media.stage1SipOnly) changed += "media.stage1_sip_only"

    if (gsm.ownNumber != other.gsm.ownNumber) changed += "gsm.own_number"
    val allSlots = (gsm.ownNumberBySlot.keys + other.gsm.ownNumberBySlot.keys).sorted()
    for (slot in allSlots) {
      if (gsm.ownNumberBySlot[slot] != other.gsm.ownNumberBySlot[slot]) {
        changed += "gsm.own_number_slot_$slot"
      }
    }
    if (gsm.dialTimeoutSec != other.gsm.dialTimeoutSec) changed += "gsm.dial_timeout_sec"

    if (audio.profile != other.audio.profile) changed += "audio.profile"
    if (audio.agentVolStep != other.audio.agentVolStep) changed += "audio.agent_vol_step"
    if (audio.audioDiag != other.audio.audioDiag) changed += "audio.audio_diag"
    if (audio.dumpAudio != other.audio.dumpAudio) changed += "audio.dump_audio"

    if (sms.smsForwardSip != other.sms.smsForwardSip) changed += "sms.sms_forward_sip"
    if (sms.translitAscii != other.sms.translitAscii) changed += "sms.translit_ascii"

    if (logging.level != other.logging.level) changed += "logging.level"
    if (logging.sipTrace != other.logging.sipTrace) changed += "logging.sip_trace"
    if (logging.maxFileSizeKb != other.logging.maxFileSizeKb) changed += "logging.max_file_size_kb"
    if (logging.maxFiles != other.logging.maxFiles) changed += "logging.max_files"

    if (recovery.regBackoffInitialSec != other.recovery.regBackoffInitialSec) changed += "recovery.reg_backoff_initial_sec"
    if (recovery.regBackoffMaxSec != other.recovery.regBackoffMaxSec) changed += "recovery.reg_backoff_max_sec"
    if (recovery.screenOffWifiRescue != other.recovery.screenOffWifiRescue) changed += "recovery.screen_off_wifi_rescue"

    return changed
  }

  /**
   * Safe single-line summary for logs and status reporting; NEVER contains [SipSection.pass].
   */
  fun toRedactedSummary(): String {
    val passMarker = if (sip.pass.isEmpty()) "<empty>" else "<set>"
    val slots = gsm.ownNumberBySlot.entries.sortedBy { it.key }
      .joinToString(",") { "slot${it.key}=${it.value}" }
    return "sip=${sip.user}@${sip.server}:${sip.port} (local=${sip.localPort}, pass=$passMarker, " +
      "auto=${sip.autoconnect}, regExp=${sip.registrationExpiresSec}s) " +
      "sec=(tls=${security.sipTls}, srtp=${security.srtpEnabled}, stun=${security.useStun}) " +
      "media=(rtp=${media.rtpPortStart}+${media.rtpPortRange}, rtpTimeout=${media.rtpInactivityTimeoutSec}s, mode=${media.stage1AudioMode}) " +
      "gsm=(own=${gsm.ownNumber.ifEmpty { "-" }}${if (slots.isNotEmpty()) ", $slots" else ""}, dialTimeout=${gsm.dialTimeoutSec}s) " +
      "audio=(profile=${audio.profile}, volStep=${audio.agentVolStep}, diag=${audio.audioDiag}, dump=${audio.dumpAudio}) " +
      "log=(level=${logging.level.label}, sipTrace=${logging.sipTrace}, max=${logging.maxFileSizeKb}KBx${logging.maxFiles})"
  }

  /**
   * Serializes this configuration into canonical UTF-8 LF INI text (used for one-time migration).
   */
  fun toIniString(): String = buildString {
    append("# gsm2sip gateway configuration\n")
    append("# Permissions: 0600 (app-private)\n\n")

    append("[sip]\n")
    append("server = ${formatIniValue(sip.server)}\n")
    append("port = ${sip.port}\n")
    append("user = ${formatIniValue(sip.user)}\n")
    append("pass = ${formatIniValue(sip.pass)}\n")
    append("local_port = ${sip.localPort}\n")
    append("autoconnect = ${sip.autoconnect}\n")
    append("registration_expires_sec = ${sip.registrationExpiresSec}\n\n")

    append("[security]\n")
    append("sip_tls = ${security.sipTls}\n")
    append("srtp_enabled = ${security.srtpEnabled}\n")
    append("use_stun = ${security.useStun}\n\n")

    append("[media]\n")
    append("rtp_port_start = ${media.rtpPortStart}\n")
    append("rtp_port_range = ${media.rtpPortRange}\n")
    append("rtp_inactivity_timeout_sec = ${media.rtpInactivityTimeoutSec}\n")
    append("stage1_audio_mode = ${stage1ModeToString(media.stage1AudioMode)}\n")
    append("stage1_sip_only = ${media.stage1SipOnly}\n\n")

    append("[gsm]\n")
    if (gsm.ownNumber.isNotEmpty()) {
      append("own_number = ${formatIniValue(gsm.ownNumber)}\n")
    }
    for ((slot, number) in gsm.ownNumberBySlot.entries.sortedBy { it.key }) {
      append("own_number_slot_$slot = ${formatIniValue(number)}\n")
    }
    append("dial_timeout_sec = ${gsm.dialTimeoutSec}\n\n")

    append("[audio]\n")
    append("profile = ${audio.profile}\n")
    append("agent_vol_step = ${audio.agentVolStep}\n")
    append("audio_diag = ${audio.audioDiag}\n")
    append("dump_audio = ${audio.dumpAudio}\n\n")

    append("[sms]\n")
    append("sms_forward_sip = ${sms.smsForwardSip}\n")
    append("translit_ascii = ${sms.translitAscii}\n\n")

    append("[logging]\n")
    append("level = ${logging.level.label}\n")
    append("sip_trace = ${logging.sipTrace}\n")
    append("max_file_size_kb = ${logging.maxFileSizeKb}\n")
    append("max_files = ${logging.maxFiles}\n\n")

    append("[recovery]\n")
    append("reg_backoff_initial_sec = ${recovery.regBackoffInitialSec}\n")
    append("reg_backoff_max_sec = ${recovery.regBackoffMaxSec}\n")
    append("screen_off_wifi_rescue = ${recovery.screenOffWifiRescue}\n")
  }

  companion object {
    val ALLOWED_AUDIO_PROFILES = setOf(
      "auto",
      "sm6150",
      "msm8930",
      "exynos9820",
      "gs201",
      "mt6753",
      "generic_qualcomm",
      "generic_exynos",
      "generic"
    )

    private fun stage1ModeToString(mode: Stage1AudioMode): String = when (mode) {
      Stage1AudioMode.GSM_BRIDGE -> "gsm"
      Stage1AudioMode.SILENCE -> "silence"
      Stage1AudioMode.TONE -> "tone"
      Stage1AudioMode.LOOPBACK -> "loopback"
    }

    private fun formatIniValue(value: String): String {
      if (value.isEmpty()) return ""
      val needsQuotes = value.startsWith(" ") ||
        value.endsWith(" ") ||
        value.startsWith("\"") ||
        value.contains('\n') ||
        value.contains('\t')
      if (!needsQuotes) return value
      val escaped = value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\t", "\\t")
      return "\"$escaped\""
    }
  }
}
