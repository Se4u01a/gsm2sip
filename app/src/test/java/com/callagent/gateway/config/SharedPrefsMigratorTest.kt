package com.callagent.gateway.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedPrefsMigratorTest {

  @Test
  fun migratesCarriedOverKeysAndSkipsRemovedKeysAndPlaceholders() {
    val legacyPrefs: Map<String, Any?> = mapOf(
      "server" to "172.16.10.113",
      "port" to 5160,
      "user" to "gsm2sip",
      "pass" to "s3cr3t#pass",
      "autoconnect" to true,
      "use_stun" to false,
      "sip_tls" to false,
      "srtp_enabled" to true, // stale inactive value from legacy UI
      "own_number" to "+49123123123123", // foreign placeholder -> must be dropped
      "own_number_slot_0" to "+79048526868",
      "own_number_slot_1" to "+79040001122",
      "translit_ascii" to true,
      "agent_vol_step" to 2,
      "audio_diag" to true,
      "sms_forward_sip" to false,
      "codec" to "g722", // removed in Stage 4
      "call_monitor" to true // removed in Stage 4
    )

    val outcome = SharedPrefsMigrator.migrate(legacyPrefs)
    assertTrue(outcome is SharedPrefsMigrator.Outcome.Migrated)
    val migrated = outcome as SharedPrefsMigrator.Outcome.Migrated

    assertEquals(listOf("call_monitor", "codec"), migrated.skippedKeys)
    assertEquals("172.16.10.113", migrated.config.sip.server)
    assertEquals(5160, migrated.config.sip.port)
    assertEquals("gsm2sip", migrated.config.sip.user)
    assertEquals("s3cr3t#pass", migrated.config.sip.pass)
    assertFalse(migrated.config.security.sipTls)
    assertFalse(migrated.config.security.srtpEnabled)
    assertEquals("", migrated.config.gsm.ownNumber)
    assertEquals("+79048526868", migrated.config.gsm.ownNumberBySlot[0])
    assertEquals("+79040001122", migrated.config.gsm.ownNumberBySlot[1])
    assertEquals(2, migrated.config.audio.agentVolStep)
    assertTrue(migrated.config.audio.audioDiag)
    assertFalse(migrated.config.audio.dumpAudio)
    assertTrue(migrated.config.sms.translitAscii)

    // Resulting INI must NOT mention removed keys or placeholder numbers and must pass strict validation.
    assertFalse(migrated.iniText.contains("codec"))
    assertFalse(migrated.iniText.contains("call_monitor"))
    assertFalse(migrated.iniText.contains("+49123123123123"))

    val validated = GatewayIniValidator.parseAndValidate(migrated.iniText)
    assertTrue("Migrated INI must validate cleanly: $validated", validated is GatewayIniValidator.Result.Valid)
  }

  @Test
  fun refusesPlaceholderOrIncompletePrefs() {
    assertEquals(
      SharedPrefsMigrator.Outcome.NothingToMigrate,
      SharedPrefsMigrator.migrate(emptyMap())
    )
    assertEquals(
      SharedPrefsMigrator.Outcome.NothingToMigrate,
      SharedPrefsMigrator.migrate(mapOf("server" to "callagent.pro", "user" to "demo"))
    )
    assertEquals(
      SharedPrefsMigrator.Outcome.NothingToMigrate,
      SharedPrefsMigrator.migrate(mapOf("server" to "10.0.0.1", "user" to ""))
    )
  }
}
