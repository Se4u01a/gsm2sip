package com.callagent.gateway.sip.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SipHeaderParserTest {

  @Test
  fun prefersXGsmForwardOverRequestUri() {
    val raw = """
            INVITE sip:gateway1@172.16.10.113:5160 SIP/2.0
            Via: SIP/2.0/UDP 172.16.10.113:5160;branch=z9hG4bK1
            From: <sip:+79001112233@172.16.10.113>;tag=abc
            To: <sip:gateway1@172.16.10.113>
            X-GSM-Forward: +7 (999) 123-45-67
            P-Asserted-Identity: "SIM1" <sip:+79005556677@172.16.10.113>
            Remote-Party-ID: <sip:+79009999999@172.16.10.113>

        """.trimIndent()

    val parsed = SipHeaderParser.parseIncomingInvite(raw, ownSipUsername = "gateway1")
    assertEquals("+79991234567", parsed.destinationNumber)
    assertFalse(parsed.isMmiCode)
    // P-Asserted-Identity wins over From; Remote-Party-ID is ignored.
    assertEquals("+79005556677", parsed.outboundCallerId)
  }

  @Test
  fun fallsBackToRequestUriWhenXGsmForwardAbsent() {
    val raw = """
            INVITE sip:+79161234567@172.16.10.113:5160 SIP/2.0
            From: <sip:1001@172.16.10.113>;tag=1
            Remote-Party-ID: <sip:9999@172.16.10.113>

        """.trimIndent()

    val parsed = SipHeaderParser.parseIncomingInvite(raw, ownSipUsername = "gateway1")
    assertEquals("+79161234567", parsed.destinationNumber)
    assertFalse(parsed.isMmiCode)
    // Without PAI, falls back to From (NOT Remote-Party-ID).
    assertEquals("1001", parsed.outboundCallerId)
  }

  @Test
  fun returnsNullDestinationForSelfLoopOrMissingNumberSoCallerReplies484() {
    val selfLoop = """
            INVITE sip:gateway1@172.16.10.113:5160 SIP/2.0
            From: <sip:1001@172.16.10.113>;tag=1

        """.trimIndent()

    val parsed = SipHeaderParser.parseIncomingInvite(selfLoop, ownSipUsername = "gateway1")
    assertNull(parsed.destinationNumber)
    assertFalse(parsed.isMmiCode)

    val nonNumeric = """
            INVITE sip:anonymous@172.16.10.113:5160 SIP/2.0
            X-GSM-Forward: unknown
            From: <sip:anonymous@anonymous.invalid>;tag=2

        """.trimIndent()

    val parsedAnon = SipHeaderParser.parseIncomingInvite(nonNumeric, ownSipUsername = "gateway1")
    assertNull(parsedAnon.destinationNumber)
    assertFalse(parsedAnon.isMmiCode)
    assertNull(parsedAnon.outboundCallerId)
  }

  @Test
  fun neverDialsDigitsFromHostNamesOrAccountNamesOrMmiCodes() {
    for (uri in listOf(
      "sip:192.0.2.10:5060", "sip:pbx2.example;transport=tcp",
      "sip:desk42@pbx.example", "sip:12+3@pbx.example",
      "sip:*132#@pbx.example", "sip:*#06#@pbx.example"
    )) {
      val invite = "INVITE $uri SIP/2.0\r\nX-GSM-Forward: desk5\r\n\r\n"
      assertNull(uri, SipHeaderParser.parseIncomingInvite(invite, "gateway").destinationNumber)
    }
    assertNull(SipHeaderParser.normalizeDialable("*132#"))
    assertNull(SipHeaderParser.normalizeDialable("*#06#"))
    assertEquals("+123", SipHeaderParser.normalizeDialable("<sips:+123@pbx.example>"))
    assertEquals("+123", SipHeaderParser.extractSipUser("\"sip:desk42\" <tel:+123>"))
    assertEquals("+79161234567", SipHeaderParser.extractSipUser("\"A<B\" <sip:+79161234567@pbx.example>"))
  }

  @Test
  fun flagsMmiCodesInXGsmForwardOrRequestUriSoOrchestratorReplies403InsteadOf484() {
    val mmiHeaderWithOwnUri = """
            INVITE sip:gateway1@172.16.10.113:5160 SIP/2.0
            From: <sip:1001@172.16.10.113>;tag=1
            X-GSM-Forward: *100#

        """.trimIndent()
    val parsedHeader = SipHeaderParser.parseIncomingInvite(mmiHeaderWithOwnUri, ownSipUsername = "gateway1")
    assertNull(parsedHeader.destinationNumber)
    assertTrue("X-GSM-Forward: *100# must set isMmiCode=true", parsedHeader.isMmiCode)

    // Explicit X-GSM-Forward MMI must NOT fall back to a dialable Request-URI.
    val mmiHeaderOverridesDialableUri = """
            INVITE sip:+79991234567@172.16.10.113:5160 SIP/2.0
            From: <sip:1001@172.16.10.113>;tag=2
            X-GSM-Forward: *#06#

        """.trimIndent()
    val parsedOverride = SipHeaderParser.parseIncomingInvite(mmiHeaderOverridesDialableUri, ownSipUsername = "gateway1")
    assertNull(parsedOverride.destinationNumber)
    assertTrue("X-GSM-Forward MMI must override Request-URI and flag isMmiCode=true", parsedOverride.isMmiCode)

    // MMI code in Request-URI when X-GSM-Forward is absent.
    val mmiRequestUri = """
            INVITE sip:*132#@172.16.10.113:5160 SIP/2.0
            From: <sip:1001@172.16.10.113>;tag=3

        """.trimIndent()
    val parsedUri = SipHeaderParser.parseIncomingInvite(mmiRequestUri, ownSipUsername = "gateway1")
    assertNull(parsedUri.destinationNumber)
    assertTrue("Request-URI *132# must set isMmiCode=true", parsedUri.isMmiCode)
  }

  @Test
  fun buildsOutgoingPAssertedIdentityForNormalAndAnonymousCallers() {
    assertEquals(
      "<sip:+79161234567@172.16.10.113>",
      SipHeaderParser.buildPAssertedIdentityValue("+7 916 123-45-67", "172.16.10.113")
    )
    // Strips unescaped SIP delimiters ('#', '*') and non-leading '+' / non-ASCII digits.
    assertEquals(
      "<sip:+7916123@172.16.10.113>",
      SipHeaderParser.buildPAssertedIdentityValue("+7916#12+3*", "172.16.10.113")
    )
    assertEquals(
      "<sip:anonymous@anonymous.invalid>",
      SipHeaderParser.buildPAssertedIdentityValue("+#*", "172.16.10.113")
    )
    assertEquals(
      "<sip:anonymous@anonymous.invalid>",
      SipHeaderParser.buildPAssertedIdentityValue("\u0661\u0662\u0663", "172.16.10.113")
    )
    assertEquals(
      "<sip:anonymous@anonymous.invalid>",
      SipHeaderParser.buildPAssertedIdentityValue(null, "172.16.10.113")
    )
    assertEquals(
      "<sip:anonymous@anonymous.invalid>",
      SipHeaderParser.buildPAssertedIdentityValue("restricted", "172.16.10.113")
    )
    assertEquals(
      "<sip:anonymous@anonymous.invalid>",
      SipHeaderParser.buildPAssertedIdentityValue("unknown", "172.16.10.113")
    )
  }

  @Test
  fun buildsTargetSipUriWithAndWithoutDefaultPort() {
    assertEquals(
      "sip:+79001234567@172.16.10.113:5160",
      SipHeaderParser.buildTargetSipUri("+79001234567", "172.16.10.113", 5160)
    )
    assertEquals(
      "sip:+79001234567@172.16.10.113",
      SipHeaderParser.buildTargetSipUri("+79001234567", "172.16.10.113", 5060)
    )
  }
}
