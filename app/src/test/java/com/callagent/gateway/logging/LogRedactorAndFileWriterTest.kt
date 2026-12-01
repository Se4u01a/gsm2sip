package com.callagent.gateway.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.TimeZone

class LogRedactorAndFileWriterTest {

  @get:Rule
  val tempFolder = TemporaryFolder()

  @Test
  fun redactsPasswordsDigestAuthSrtpInlineKeysAndSmsBodies() {
    val line = "Connecting pass=MySecret123 password=\"QuotedPass\" " +
      "Authorization: Digest username=\"gsm2sip\", realm=\"fs\", nonce=\"abc123\", response=\"deadbeefcafe\" " +
      "a=crypto:1 AES_CM_128_HMAC_SHA1_80 inline:WVNfX19zZW1jdGwgKCkgewkyMjA7fQp9CnVubGVz|2^20 " +
      "sms_text=Your bank OTP is 482910"

    val redacted = LogRedactor.redact(line)
    assertFalse(redacted.contains("MySecret123"))
    assertFalse(redacted.contains("QuotedPass"))
    assertFalse(redacted.contains("abc123"))
    assertFalse(redacted.contains("deadbeefcafe"))
    assertFalse(redacted.contains("WVNfX19z"))
    assertFalse(redacted.contains("482910"))
    assertTrue(redacted.contains("pass=<REDACTED>"))
    assertTrue(redacted.contains("response=\"<REDACTED>\""))
    assertTrue(redacted.contains("inline:<REDACTED>"))
    assertTrue(redacted.contains("sms_text=<REDACTED>"))
  }

  @Test
  fun redactSipTraceMasksAuthAndStripsSipMessageBodyButPreservesInviteSdp() {
    val sipMessage = (
      "MESSAGE sip:gsm2sip@172.16.10.113 SIP/2.0\r\n" +
        "Proxy-Authorization: Digest username=\"gsm2sip\", nonce=\"n1\", response=\"secretresp\"\r\n" +
        "CSeq: 10 MESSAGE\r\n" +
        "Content-Type: text/plain\r\n" +
        "\r\n" +
        "Confidential SMS OTP 991122"
      )
    val redactedMsg = LogRedactor.redactSipTrace(sipMessage)
    assertFalse(redactedMsg.contains("secretresp"))
    assertFalse(redactedMsg.contains("991122"))
    assertFalse(redactedMsg.contains("Confidential SMS"))
    assertTrue(redactedMsg.contains("<SMS BODY REDACTED"))

    val sipInvite = (
      "INVITE sip:+79048526868@172.16.10.113 SIP/2.0\r\n" +
        "CSeq: 1 INVITE\r\n" +
        "Content-Type: application/sdp\r\n" +
        "\r\n" +
        "v=0\r\n" +
        "m=audio 30000 RTP/AVP 8 0 9\r\n" +
        "a=crypto:1 AES_CM_128_HMAC_SHA1_80 inline:TOPSECRETKEY12345\r\n"
      )
    val redactedInvite = LogRedactor.redactSipTrace(sipInvite)
    assertTrue(redactedInvite.contains("m=audio 30000 RTP/AVP 8 0 9"))
    assertFalse(redactedInvite.contains("TOPSECRETKEY12345"))
    assertTrue(redactedInvite.contains("inline:<REDACTED>"))
  }

  @Test
  fun rotatingFileLogWriterFormatsLinesEnforcesMaxFilesAndPrunesOnReconfigure() {
    val dir = File(tempFolder.root, "logs")
    var nowMs = 1_700_000_000_000L // 2023-11-14 22:13:20.000 UTC
    val writer = RotatingFileLogWriter(
      logDir = dir,
      maxFileSizeBytes = 300L,
      maxFiles = 3,
      clockMillis = { nowMs },
      timeZone = TimeZone.getTimeZone("UTC")
    )

    val formatted = writer.formatLine(
      level = LogLevel.INFO,
      tag = "GatewayService",
      message = "Started pass=HideMe",
      callId = "sip-42-g1"
    )
    assertEquals(
      "2023-11-14 22:13:20.000 INFO [call=sip-42-g1] [GatewayService] Started pass=<REDACTED>",
      formatted
    )

    // Write enough entries to trigger multiple rotations beyond maxFiles=3.
    repeat(20) { i ->
      nowMs += 1_000L
      assertTrue(writer.write(LogLevel.INFO, "Test", "Entry #$i payload=0123456789abcdef pass=Leak$i", callId = "c$i"))
    }

    val files = writer.listLogFiles()
    assertEquals("Total rotating files must be capped at maxFiles=3", 3, files.size)
    assertFalse(File(dir, "gateway.log.3").exists())
    for (f in files) {
      val content = f.readText(Charsets.UTF_8)
      assertFalse("Secret must never appear in ${f.name}", content.contains("Leak"))
      assertTrue("File ${f.name} size=${f.length()} must stay bounded", f.length() <= 300L)
    }

    // Lower maxFiles to 2 dynamically -> gateway.log.2 must be pruned immediately.
    writer.updatePolicy(maxFileSizeBytes = 300L, maxFiles = 2)
    assertEquals(2, writer.listLogFiles().size)
    assertFalse(File(dir, "gateway.log.2").exists())
    writer.close()
  }

  @Test
  fun shrinkingMaxFileSizeEnforcesTotalBudgetImmediatelyAcrossActiveAndBackups() {
    // R3-08 regression: shrinking max_file_size_kb with unchanged max_files must immediately
    // bring active + all backups within maxFileSizeBytes and total <= maxFileSizeBytes * maxFiles.
    val dir = File(tempFolder.root, "logs-shrink")
    var nowMs = 1_700_000_000_000L
    val oldMaxPerFile = 256L * 1024L
    val newMaxPerFile = 64L * 1024L
    val maxFiles = 3
    val writer = RotatingFileLogWriter(
      logDir = dir,
      maxFileSizeBytes = oldMaxPerFile,
      maxFiles = maxFiles,
      clockMillis = { nowMs },
      timeZone = TimeZone.getTimeZone("UTC")
    )

    val payload = "X".repeat(900)
    // Populate 3 files (~200 KiB each, ~600 KiB total) under the old 256 KiB x 3 policy.
    repeat(750) { i ->
      nowMs += 10L
      assertTrue(writer.write(LogLevel.INFO, "Shrink", "seq=$i $payload", callId = "c1"))
    }
    val beforeFiles = writer.listLogFiles()
    assertEquals(3, beforeFiles.size)
    val totalBefore = beforeFiles.sumOf { it.length() }
    assertTrue("Expected > 400 KiB before shrink, got $totalBefore", totalBefore > 400L * 1024L)

    // Shrink per-file cap to 64 KiB while keeping maxFiles=3 -> total budget is 192 KiB.
    writer.updatePolicy(maxFileSizeBytes = newMaxPerFile, maxFiles = maxFiles)
    val afterFiles = writer.listLogFiles()
    val totalAfter = afterFiles.sumOf { it.length() }
    assertTrue("Expected <= $maxFiles files, got ${afterFiles.size}", afterFiles.size <= maxFiles)
    assertTrue(
      "Total bytes after shrink ($totalAfter) must be <= ${newMaxPerFile * maxFiles}",
      totalAfter <= newMaxPerFile * maxFiles
    )
    for (f in afterFiles) {
      assertTrue("File ${f.name} size=${f.length()} must be <= $newMaxPerFile", f.length() <= newMaxPerFile)
      val lines = f.readLines(Charsets.UTF_8)
      assertTrue("Trimmed file ${f.name} should preserve clean timestamped lines", lines.all { it.startsWith("2023-") })
    }
    // Newest entry must still be present in the active log.
    assertTrue(writer.activeFile.readText(Charsets.UTF_8).contains("seq=749"))

    // Subsequent writes continue to honor the smaller 64 KiB x 3 budget.
    repeat(100) { i ->
      nowMs += 10L
      assertTrue(writer.write(LogLevel.INFO, "Shrink", "after=$i $payload", callId = "c2"))
    }
    val finalFiles = writer.listLogFiles()
    assertTrue(finalFiles.size <= maxFiles)
    assertTrue(finalFiles.sumOf { it.length() } <= newMaxPerFile * maxFiles)
    for (f in finalFiles) {
      assertTrue("Post-write file ${f.name} size=${f.length()} must be <= $newMaxPerFile", f.length() <= newMaxPerFile)
    }
    writer.close()
  }
}
