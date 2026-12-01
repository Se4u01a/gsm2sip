package com.callagent.gateway.config

import com.callagent.gateway.sip.engine.Stage1AudioMode

/**
 * Pure one-time migrator from legacy `SharedPreferences("gateway")` to `gateway.ini` (TZ §4.1).
 *
 * Rules:
 *  - Migrates carried-over keys (`server`, `port`, `user`, `pass`, `autoconnect`, `use_stun`,
 *    `sip_tls`, `srtp_enabled`, `own_number`, `own_number_slot_N`, `translit_ascii`,
 *    `agent_vol_step`, `audio_diag`, `sms_forward_sip`, plus diagnostic `stage1_audio_mode` /
 *    `stage1_sip_only`).
 *  - Deliberately skips removed keys (`codec`, `call_monitor`) and UI-only preferences.
 *  - Refuses foreign placeholder defaults (`callagent.pro`, `+49123123123123`).
 *  - Does not touch SMS queues (`SmsStore`, `SmsOutbox`) or call history (`CallLogStore`).
 *  - Pure JVM domain class — free of Android SDK types.
 */
object SharedPrefsMigrator {

  sealed class Outcome {
    data object NothingToMigrate : Outcome()

    data class Migrated(
      val config: GatewayIniConfig,
      val iniText: String,
      val skippedKeys: List<String>,
      val warnings: List<String>
    ) : Outcome()
  }

  private val SLOT_KEY_REGEX = Regex("""^own_number_slot_(\d+)$""")
  private val PLACEHOLDER_SERVERS = setOf("callagent.pro")
  private val PLACEHOLDER_NUMBERS = setOf("+49123123123123", "49123123123123")
  private val DROPPED_LEGACY_KEYS = setOf("codec", "call_monitor")

  fun migrate(prefs: Map<String, Any?>): Outcome {
    if (prefs.isEmpty()) return Outcome.NothingToMigrate

    val server = (prefs["server"] as? String)?.trim().orEmpty()
    val user = (prefs["user"] as? String)?.trim().orEmpty()
    if (server.isEmpty() || user.isEmpty() || server.lowercase() in PLACEHOLDER_SERVERS) {
      return Outcome.NothingToMigrate
    }

    val warnings = mutableListOf<String>()
    val skippedKeys = mutableListOf<String>()

    val portRaw = asInt(prefs["port"], 5060)
    val port = if (portRaw in 1..65535) portRaw else {
      warnings += "Legacy port=$portRaw out of range; reset to 5060 during migration"
      5060
    }
    val pass = (prefs["pass"] as? String) ?: ""
    val autoconnect = asBoolean(prefs["autoconnect"], true)

    val sipTls = asBoolean(prefs["sip_tls"], false)
    // Match Stage 2.3 rule: stale srtp_enabled=true when sip_tls=false was inactive in legacy UI.
    val rawSrtp = asBoolean(prefs["srtp_enabled"], false)
    val srtpEnabled = sipTls && rawSrtp
    if (rawSrtp && !sipTls) {
      warnings += "Cleared inactive legacy srtp_enabled=true (sip_tls=false) during migration"
    }
    val useStun = asBoolean(prefs["use_stun"], false)

    val audioModeRaw = (prefs["stage1_audio_mode"] as? String)?.trim()?.lowercase().orEmpty()
    val stage1AudioMode = when (audioModeRaw) {
      "silence" -> Stage1AudioMode.SILENCE
      "loopback" -> Stage1AudioMode.LOOPBACK
      "tone" -> Stage1AudioMode.TONE
      else -> Stage1AudioMode.GSM_BRIDGE
    }
    val stage1SipOnly = asBoolean(prefs["stage1_sip_only"], false)

    val ownNumber = sanitizeMigratedNumber(
      (prefs["own_number"] as? String)?.trim().orEmpty(),
      "own_number",
      warnings
    )
    val ownNumberBySlot = LinkedHashMap<Int, String>()
    for ((key, value) in prefs) {
      val match = SLOT_KEY_REGEX.matchEntire(key) ?: continue
      val slot = match.groupValues[1].toIntOrNull() ?: continue
      if (slot !in 0..7) continue
      val num = sanitizeMigratedNumber(
        (value as? String)?.trim().orEmpty(),
        key,
        warnings
      )
      if (num.isNotEmpty()) {
        ownNumberBySlot[slot] = num
      }
    }

    val rawVolStep = asInt(prefs["agent_vol_step"], 0)
    val agentVolStep = rawVolStep.coerceIn(-3, 3)
    if (agentVolStep != rawVolStep) {
      warnings += "Clamped legacy agent_vol_step=$rawVolStep to $agentVolStep during migration"
    }
    val audioDiag = asBoolean(prefs["audio_diag"], false)

    val smsForwardSip = asBoolean(prefs["sms_forward_sip"], false)
    val translitAscii = asBoolean(prefs["translit_ascii"], false)

    for (key in prefs.keys.sorted()) {
      if (key in DROPPED_LEGACY_KEYS) {
        skippedKeys += key
      }
    }

    val config = GatewayIniConfig(
      sip = GatewayIniConfig.SipSection(
        server = server,
        port = port,
        user = user,
        pass = pass,
        autoconnect = autoconnect
      ),
      security = GatewayIniConfig.SecuritySection(
        sipTls = sipTls,
        srtpEnabled = srtpEnabled,
        useStun = useStun
      ),
      media = GatewayIniConfig.MediaSection(
        stage1AudioMode = stage1AudioMode,
        stage1SipOnly = stage1SipOnly
      ),
      gsm = GatewayIniConfig.GsmSection(
        ownNumber = ownNumber,
        ownNumberBySlot = ownNumberBySlot
      ),
      audio = GatewayIniConfig.AudioSection(
        agentVolStep = agentVolStep,
        audioDiag = audioDiag,
        dumpAudio = false
      ),
      sms = GatewayIniConfig.SmsSection(
        smsForwardSip = smsForwardSip,
        translitAscii = translitAscii
      )
    )

    return Outcome.Migrated(
      config = config,
      iniText = config.toIniString(),
      skippedKeys = skippedKeys,
      warnings = warnings
    )
  }

  private fun sanitizeMigratedNumber(
    raw: String,
    key: String,
    warnings: MutableList<String>
  ): String {
    if (raw.isEmpty()) return ""
    if (raw in PLACEHOLDER_NUMBERS) {
      warnings += "Dropped placeholder $key='$raw' during migration"
      return ""
    }
    if (raw.contains('*') || raw.contains('#')) {
      warnings += "Dropped invalid MMI $key during migration"
      return ""
    }
    return raw
  }

  private fun asBoolean(value: Any?, default: Boolean): Boolean = when (value) {
    is Boolean -> value
    is String -> when (value.trim().lowercase()) {
      "true", "1", "yes", "on" -> true
      "false", "0", "no", "off" -> false
      else -> default
    }

    is Number -> value.toInt() != 0
    else -> default
  }

  private fun asInt(value: Any?, default: Int): Int = when (value) {
    is Number -> value.toInt()
    is String -> value.trim().toIntOrNull() ?: default
    else -> default
  }
}
