package com.callagent.gateway.pjsip

import android.app.Application
import com.callagent.gateway.logging.LogLevel
import com.callagent.gateway.service.GatewayLog
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File

/**
 * R4-05 regression: verifies end-to-end SIP wire trace routing through GatewayLog
 * (both logcat and rotating file log) with mandatory redaction when enabled and
 * total suppression when disabled.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class GatewayLogSipTraceTest {

  private val sampleRegisterTx = """
    TX 612 bytes Request msg REGISTER/cseq=42 (tdta0x7a01234000) to UDP 172.16.10.113:5160:
    REGISTER sip:172.16.10.113:5160 SIP/2.0
    Via: SIP/2.0/UDP 192.168.105.92:5062;rport;branch=z9hG4bK-test
    From: <sip:gw01@172.16.10.113>;tag=abc
    To: <sip:gw01@172.16.10.113>
    Call-ID: reg-test-42@192.168.105.92
    CSeq: 42 REGISTER
    Authorization: Digest username="gw01", realm="172.16.10.113", nonce="n123", uri="sip:172.16.10.113", response="deadbeefcafebabe0123456789abcdef"
    Content-Length: 0
  """.trimIndent()

  @Test
  fun sipTraceWritesRedactedPacketToLogcatAndFileWhenEnabledAndSuppressesBothWhenDisabled() {
    val app = RuntimeEnvironment.getApplication()
    val logsDir = File(app.filesDir, GatewayLog.LOGS_SUBDIR)
    logsDir.deleteRecursively()
    GatewayLog.close()

    try {
      GatewayLog.init(app)

      // 1. Disabled: packet must be absent from BOTH logcat and gateway.log.
      ShadowLog.clear()
      GatewayLog.configure(
        level = LogLevel.INFO,
        sipTrace = false,
        maxFileSizeKb = 256,
        maxFiles = 3
      )
      assertTrue(PjSipEngine.isSipWireTrace(sampleRegisterTx))
      GatewayLog.sipTrace("PJSIP", sampleRegisterTx)

      val logcatOff = ShadowLog.getLogsForTag("PJSIP")
      assertTrue("Expected zero PJSIP logcat traces when sip_trace=false, got $logcatOff", logcatOff.isEmpty())
      val logFile = File(logsDir, "gateway.log")
      val fileTextOff = if (logFile.exists()) logFile.readText() else ""
      assertFalse(
        "Expected no REGISTER wire dump in gateway.log when sip_trace=false",
        fileTextOff.contains("REGISTER sip:")
      )

      // 2. Enabled: packet must appear in BOTH logcat and gateway.log with Digest response redacted.
      ShadowLog.clear()
      GatewayLog.configure(
        level = LogLevel.INFO,
        sipTrace = true,
        maxFileSizeKb = 256,
        maxFiles = 3
      )
      GatewayLog.sipTrace("PJSIP", sampleRegisterTx)

      val logcatOn = ShadowLog.getLogsForTag("PJSIP")
      assertTrue("Expected PJSIP logcat trace when sip_trace=true", logcatOn.isNotEmpty())
      val logcatCombined = logcatOn.joinToString("\n") { it.msg }
      assertTrue(logcatCombined.contains("REGISTER sip:172.16.10.113:5160 SIP/2.0"))
      assertFalse("Digest response leaked to logcat", logcatCombined.contains("deadbeefcafebabe0123456789abcdef"))
      assertTrue("Expected redaction marker in logcat", logcatCombined.contains("<REDACTED>"))

      val fileTextOn = logFile.readText()
      assertTrue(
        "Expected REGISTER wire dump in gateway.log when sip_trace=true",
        fileTextOn.contains("REGISTER sip:172.16.10.113:5160 SIP/2.0")
      )
      assertFalse("Digest response leaked to gateway.log", fileTextOn.contains("deadbeefcafebabe0123456789abcdef"))
      assertTrue("Expected redaction marker in gateway.log", fileTextOn.contains("<REDACTED>"))
    } finally {
      GatewayLog.configure(level = LogLevel.INFO, sipTrace = false, maxFileSizeKb = 1024, maxFiles = 5)
      GatewayLog.close()
      logsDir.deleteRecursively()
    }
  }
}
