package com.callagent.gateway.sms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [Transliterate], including SMS ASCII transliteration cases
 * ported from linux/tests/test_main.c (`test_sms_ascii`) before Stage 5 removal.
 */
class TransliterateTest {

  @Test
  fun toAsciiOrNullConvertsGermanAndTypographyToPlainAscii() {
    assertEquals(
      "Gruesse aus Muenchen - cafe",
      Transliterate.toAsciiOrNull("Grüße aus München — café")
    )
    assertEquals(
      "plain\ntext",
      Transliterate.toAsciiOrNull("plain\ntext")
    )
    assertEquals(
      "\"Lodz\" 5 EUR",
      Transliterate.toAsciiOrNull("„Łódź“ 5 €")
    )
  }

  @Test
  fun toAsciiOrNullReturnsNullForNonLatinScriptsSoModemUsesUcs2() {
    assertNull(Transliterate.toAsciiOrNull("Привет"))
    assertNull(Transliterate.toAsciiOrNull("ok 日本"))
  }

  @Test
  fun toAsciiAndIsPlainAsciiHandlePlainAndFallbackChars() {
    assertTrue(Transliterate.isPlainAscii("Hello 123\r\n"))
    assertFalse(Transliterate.isPlainAscii("Grüße"))
    assertEquals("ok ??", Transliterate.toAscii("ok 日本"))
  }
}
