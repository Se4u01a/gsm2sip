package com.callagent.gateway.sip.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SipConfigValidatorTest {

  private fun validBase() = SipConfig(
    server = "172.16.10.113",
    port = 5160,
    username = "gateway1",
    password = "secret"
  )

  @Test
  fun acceptsValidMvpConfig() {
    val res = SipConfigValidator.validate(validBase())
    assertTrue(res is SipConfigValidator.Result.Valid)
    val valid = res as SipConfigValidator.Result.Valid
    assertEquals("172.16.10.113", valid.normalized.server)
    assertEquals(5160, valid.normalized.port)
    assertFalse(valid.normalized.stunEnabled)
    assertFalse(valid.normalized.smsForwardSip)
    assertTrue(valid.warnings.isEmpty())
  }

  @Test
  fun refusesTlsWithoutCleartextFallback() {
    val res = SipConfigValidator.validate(validBase().copy(tlsEnabled = true))
    assertTrue(res is SipConfigValidator.Result.Invalid)
    val invalid = res as SipConfigValidator.Result.Invalid
    assertTrue(invalid.summary.contains("TLS", ignoreCase = true))
  }

  @Test
  fun refusesSrtpWithoutCleartextFallback() {
    val res = SipConfigValidator.validate(validBase().copy(srtpEnabled = true))
    assertTrue(res is SipConfigValidator.Result.Invalid)
    val invalid = res as SipConfigValidator.Result.Invalid
    assertTrue(invalid.summary.contains("SRTP", ignoreCase = true))
  }

  @Test
  fun refusesPlaceholderServerAndEmptyCredentials() {
    val placeholder = SipConfigValidator.validate(validBase().copy(server = "callagent.pro"))
    assertTrue(placeholder is SipConfigValidator.Result.Invalid)

    val emptyUser = SipConfigValidator.validate(validBase().copy(username = "   "))
    assertTrue(emptyUser is SipConfigValidator.Result.Invalid)
  }

  @Test
  fun forcesStunAndSmsForwardOffWithWarnings() {
    val res = SipConfigValidator.validate(
      validBase().copy(stunEnabled = true, smsForwardSip = true)
    )
    assertTrue(res is SipConfigValidator.Result.Valid)
    val valid = res as SipConfigValidator.Result.Valid
    assertFalse(valid.normalized.stunEnabled)
    assertFalse(valid.normalized.smsForwardSip)
    assertEquals(2, valid.warnings.size)
  }
}
