package com.callagent.gateway.config

import com.callagent.gateway.logging.LogLevel
import com.callagent.gateway.sip.engine.Stage1AudioMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class GatewayIniParserAndValidatorTest {

  private fun minimalValidIni(extra: String = ""): String = """
    # comment line
    ; another comment
    [sip]
    server = 172.16.10.113
    port = 5160
    user = gsm2sip
    pass = Super#Secret;Pass!
    $extra
  """.trimIndent()

  @Test
  fun validFullEightSectionIniParsesAndRoundTrips() {
    val raw = """
      [sip]
      server = 172.16.10.113
      port = 5160
      user = gsm2sip
      pass = "p@ss#word;\"quoted\"\\end"
      local_port = 5064
      autoconnect = true
      registration_expires_sec = 900

      [security]
      sip_tls = false
      srtp_enabled = false
      use_stun = false

      [media]
      rtp_port_start = 32000
      rtp_port_range = 4000
      rtp_inactivity_timeout_sec = 45
      stage1_audio_mode = gsm
      stage1_sip_only = false

      [gsm]
      own_number = +79001112233
      own_number_slot_0 = +79001112233
      own_number_slot_1 = +79004445566
      dial_timeout_sec = 40

      [audio]
      profile = sm6150
      agent_vol_step = -2
      audio_diag = true
      dump_audio = false

      [sms]
      sms_forward_sip = false
      translit_ascii = true

      [logging]
      level = DEBUG
      sip_trace = true
      max_file_size_kb = 2048
      max_files = 7

      [recovery]
      reg_backoff_initial_sec = 10
      reg_backoff_max_sec = 180
      screen_off_wifi_rescue = false
    """.trimIndent()

    val res = GatewayIniValidator.parseAndValidate(raw)
    assertTrue("Expected Valid, got $res", res is GatewayIniValidator.Result.Valid)
    val cfg = (res as GatewayIniValidator.Result.Valid).config

    assertEquals("172.16.10.113", cfg.sip.server)
    assertEquals(5160, cfg.sip.port)
    assertEquals("gsm2sip", cfg.sip.user)
    assertEquals("p@ss#word;\"quoted\"\\end", cfg.sip.pass)
    assertEquals(5064, cfg.sip.localPort)
    assertEquals(900, cfg.sip.registrationExpiresSec)
    assertEquals(32000, cfg.media.rtpPortStart)
    assertEquals(4000, cfg.media.rtpPortRange)
    assertEquals(45, cfg.media.rtpInactivityTimeoutSec)
    assertEquals(Stage1AudioMode.GSM_BRIDGE, cfg.media.stage1AudioMode)
    assertEquals("+79001112233", cfg.gsm.resolveOwnNumberForSlot(0))
    assertEquals("+79004445566", cfg.gsm.resolveOwnNumberForSlot(1))
    assertEquals("+79001112233", cfg.gsm.resolveOwnNumberForSlot(2))
    assertEquals("sm6150", cfg.audio.profile)
    assertEquals(-2, cfg.audio.agentVolStep)
    assertTrue(cfg.audio.audioDiag)
    assertFalse(cfg.audio.dumpAudio)
    assertTrue(cfg.sms.translitAscii)
    assertEquals(LogLevel.DEBUG, cfg.logging.level)
    assertTrue(cfg.logging.sipTrace)
    assertEquals(2048, cfg.logging.maxFileSizeKb)
    assertEquals(7, cfg.logging.maxFiles)
    assertEquals(10, cfg.recovery.regBackoffInitialSec)
    assertEquals(180, cfg.recovery.regBackoffMaxSec)
    assertFalse(cfg.recovery.screenOffWifiRescue)

    // Round-trip through toIniString() must preserve exact equality.
    val roundTrip = GatewayIniValidator.parseAndValidate(cfg.toIniString())
    assertTrue(roundTrip is GatewayIniValidator.Result.Valid)
    assertEquals(cfg, (roundTrip as GatewayIniValidator.Result.Valid).config)

    // Summary must NEVER leak the password.
    val summary = cfg.toRedactedSummary()
    assertFalse(summary.contains("p@ss"))
    assertFalse(summary.contains("quoted"))
    assertTrue(summary.contains("pass=<set>"))
  }

  @Test
  fun unquotedPasswordPreservesHashAndSemicolonAndHandlesCrlf() {
    val crlf = minimalValidIni().replace("\n", "\r\n")
    val res = GatewayIniValidator.parseAndValidate(crlf)
    assertTrue(res is GatewayIniValidator.Result.Valid)
    assertEquals("Super#Secret;Pass!", (res as GatewayIniValidator.Result.Valid).config.sip.pass)
  }

  @Test
  fun syntaxErrorsAndDuplicateKeysAreRejected() {
    val badSyntax = """
      orphan = 1
      [sip
      server = 10.0.0.1
      bad line without equals
      [sip]
      user = a
      user = b
      pass = "unterminated
    """.trimIndent()
    val res = GatewayIniValidator.parseAndValidate(badSyntax)
    assertTrue(res is GatewayIniValidator.Result.Invalid)
    val errs = (res as GatewayIniValidator.Result.Invalid).errors
    assertTrue(errs.any { it.contains("outside any [section]") })
    assertTrue(errs.any { it.contains("unclosed section") })
    assertTrue(errs.any { it.contains("expected 'key = value'") })
    assertTrue(errs.any { it.contains("duplicate key 'user'") })
    assertTrue(errs.any { it.contains("unterminated double-quoted") })
  }

  @Test
  fun unknownSectionUnknownKeyAndRemovedLegacyKeysFailValidation() {
    val raw = minimalValidIni(
      """
      servr = typo
      codec = g722
      [audio]
      call_monitor = true
      [mystery]
      foo = bar
      """.trimIndent()
    )
    val res = GatewayIniValidator.parseAndValidate(raw)
    assertTrue(res is GatewayIniValidator.Result.Invalid)
    val summary = (res as GatewayIniValidator.Result.Invalid).summary
    assertTrue(summary.contains("unknown key 'servr'"))
    assertTrue(summary.contains("legacy key 'codec'"))
    assertTrue(summary.contains("legacy key 'call_monitor'"))
    assertTrue(summary.contains("unknown section '[mystery]'"))
  }

  @Test
  fun tlsSrtpPlaceholdersMmiAndOutOfRangeValuesFailValidation() {
    val raw = """
      [sip]
      server = callagent.pro
      port = 70000
      user =
      local_port = 80
      autoconnect = maybe
      [security]
      sip_tls = true
      srtp_enabled = true
      [media]
      rtp_port_start = 60000
      rtp_port_range = 10000
      stage1_audio_mode = bogus
      [gsm]
      own_number = +49123123123123
      own_number_slot_0 = *100#
      [audio]
      profile = nonexistent_soc
      agent_vol_step = 9
      [logging]
      level = TRACE
      max_files = 99
      [recovery]
      reg_backoff_initial_sec = 200
      reg_backoff_max_sec = 60
    """.trimIndent()

    val res = GatewayIniValidator.parseAndValidate(raw)
    assertTrue(res is GatewayIniValidator.Result.Invalid)
    val errs = (res as GatewayIniValidator.Result.Invalid).errors
    assertTrue(errs.any { it.contains("callagent.pro") })
    assertTrue(errs.any { it.contains("[sip].port") })
    assertTrue(errs.any { it.contains("[sip].user") })
    assertTrue(errs.any { it.contains("[sip].local_port") })
    assertTrue(errs.any { it.contains("[sip].autoconnect") })
    assertTrue(errs.any { it.contains("sip_tls=true") })
    assertTrue(errs.any { it.contains("srtp_enabled=true") })
    assertTrue(errs.any { it.contains("exceeds 65535") })
    assertTrue(errs.any { it.contains("stage1_audio_mode") })
    assertTrue(errs.any { it.contains("+49123123123123") })
    assertTrue(errs.any { it.contains("MMI/USSD") })
    assertTrue(errs.any { it.contains("[audio].profile") })
    assertTrue(errs.any { it.contains("[audio].agent_vol_step") })
    assertTrue(errs.any { it.contains("[logging].level") })
    assertTrue(errs.any { it.contains("[logging].max_files") })
    assertTrue(errs.any { it.contains("reg_backoff_initial_sec") })
  }

  @Test
  fun liveVsRestartClassificationAndDiffKeysAreAccurate() {
    val base = (GatewayIniValidator.parseAndValidate(minimalValidIni()) as GatewayIniValidator.Result.Valid).config
    val liveOnly = base.copy(
      logging = base.logging.copy(level = LogLevel.DEBUG, sipTrace = true),
      audio = base.audio.copy(agentVolStep = 2),
      recovery = base.recovery.copy(screenOffWifiRescue = false)
    )
    assertFalse(liveOnly.requiresRuntimeRestartComparedTo(base))
    assertEquals(
      listOf("audio.agent_vol_step", "logging.level", "logging.sip_trace", "recovery.screen_off_wifi_rescue"),
      liveOnly.diffKeys(base)
    )

    val sipPassChanged = base.copy(sip = base.sip.copy(pass = "NewUltraSecret999"))
    assertTrue(sipPassChanged.requiresRuntimeRestartComparedTo(base))
    val diff = sipPassChanged.diffKeys(base)
    assertEquals(listOf("sip.pass"), diff)
    assertFalse(diff.joinToString().contains("NewUltraSecret999"))
  }

  @Test
  fun convertedXmlFromOfflinePythonToolPassesRealGatewayIniValidator() {
    // R4-01 regression: real output of tools/ini-from-android-xml.py on a representative
    // SharedPreferences gateway.xml (including out-of-range agent_vol_step=6 and legacy keys)
    // MUST pass GatewayIniValidator.parseAndValidate() with zero errors.
    var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
    var script: File? = null
    while (dir != null) {
      val candidate = File(dir, "tools/ini-from-android-xml.py")
      if (candidate.isFile) {
        script = candidate
        break
      }
      dir = dir.parentFile
    }
    assertTrue("Could not locate tools/ini-from-android-xml.py from user.dir", script != null)

    val tmpDir = Files.createTempDirectory("gsm2sip-xml-conv-test").toFile()
    try {
      val xmlFile = File(tmpDir, "gateway.xml")
      val iniFile = File(tmpDir, "gateway.ini")
      xmlFile.writeText(
        """
        <?xml version='1.0' encoding='utf-8' standalone='yes' ?>
        <map>
            <string name="server">172.16.10.113</string>
            <int name="port" value="5160" />
            <string name="user">gw01</string>
            <string name="pass">Super#Secret;99!</string>
            <boolean name="autoconnect" value="true" />
            <boolean name="sip_tls" value="false" />
            <boolean name="srtp_enabled" value="true" />
            <boolean name="use_stun" value="true" />
            <string name="codec">g722</string>
            <boolean name="call_monitor" value="true" />
            <string name="own_number">+49123123123123</string>
            <string name="own_number_slot_0">+79001112233</string>
            <string name="own_number_slot_1">+79004445566</string>
            <int name="agent_vol_step" value="6" />
            <boolean name="audio_diag" value="true" />
            <boolean name="translit_ascii" value="true" />
        </map>
        """.trimIndent()
      )

      val pythonBin = listOf("python3", "python").firstOrNull { bin ->
        try {
          val p = ProcessBuilder(bin, "--version").redirectErrorStream(true).start()
          p.waitFor() == 0
        } catch (_: Exception) {
          false
        }
      }
      assertTrue("python3/python must be available in test environment", pythonBin != null)

      val proc = ProcessBuilder(pythonBin!!, script!!.absolutePath, xmlFile.absolutePath, iniFile.absolutePath)
        .redirectErrorStream(true)
        .start()
      val output = proc.inputStream.bufferedReader().readText()
      val exitCode = proc.waitFor()
      assertEquals("Converter exited with $exitCode: $output", 0, exitCode)
      assertFalse("Converter leaked password to stdout", output.contains("Super#Secret;99!"))

      val generatedIni = iniFile.readText()
      val validated = GatewayIniValidator.parseAndValidate(generatedIni)
      assertTrue(
        "Generated INI failed GatewayIniValidator: $validated",
        validated is GatewayIniValidator.Result.Valid
      )
      val cfg = (validated as GatewayIniValidator.Result.Valid).config
      assertEquals("172.16.10.113", cfg.sip.server)
      assertEquals(5160, cfg.sip.port)
      assertEquals("gw01", cfg.sip.user)
      assertEquals("Super#Secret;99!", cfg.sip.pass)
      assertEquals(30000, cfg.media.rtpPortStart)
      assertEquals(10000, cfg.media.rtpPortRange)
      assertEquals(Stage1AudioMode.GSM_BRIDGE, cfg.media.stage1AudioMode)
      assertEquals("", cfg.gsm.ownNumber)
      assertEquals(mapOf(0 to "+79001112233", 1 to "+79004445566"), cfg.gsm.ownNumberBySlot)
      assertEquals(3, cfg.audio.agentVolStep)
      assertTrue(cfg.audio.audioDiag)
      assertTrue(cfg.sms.translitAscii)
    } finally {
      tmpDir.deleteRecursively()
    }
  }
}
