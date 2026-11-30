package com.callagent.gateway.sip.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RegistrationBackoffPolicyTest {

  @Test
  fun doublesFrom15sUpTo5MinCapAndResetsOnSuccess() {
    val policy = RegistrationBackoffPolicy(
      initialDelayMs = 15_000L,
      maxDelayMs = 300_000L,
      jitterFraction = 0.0
    )

    assertEquals(15_000L, policy.nextDelayMs())
    assertEquals(30_000L, policy.nextDelayMs())
    assertEquals(60_000L, policy.nextDelayMs())
    assertEquals(120_000L, policy.nextDelayMs())
    assertEquals(240_000L, policy.nextDelayMs())
    assertEquals(300_000L, policy.nextDelayMs())
    assertEquals(300_000L, policy.nextDelayMs())
    assertEquals(7, policy.attempts())

    policy.reset()
    assertEquals(0, policy.attempts())
    assertEquals(15_000L, policy.nextDelayMs())
  }

  @Test
  fun appliesBoundedJitterWithinConfiguredFraction() {
    val policyLow = RegistrationBackoffPolicy(jitterFraction = 0.1) { -1.0 }
    assertEquals(13_500L, policyLow.nextDelayMs())

    val policyHigh = RegistrationBackoffPolicy(jitterFraction = 0.1) { 1.0 }
    assertEquals(16_500L, policyHigh.nextDelayMs())

    // Jitter must never exceed maxDelayMs cap
    val capped = RegistrationBackoffPolicy(
      initialDelayMs = 300_000L,
      maxDelayMs = 300_000L,
      jitterFraction = 0.1
    ) { 1.0 }
    assertTrue(capped.nextDelayMs() <= 300_000L)
  }
}
