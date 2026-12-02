package com.callagent.gateway.gsm

import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSubscriptionManager

/**
 * Regression tests for R3-02 & BUG-03:
 * - Dual-SIM outbound selection uses active INI SIM numbers rather than legacy SharedPreferences.
 * - Country-aware matching handles national formats (RU `8...` <-> `+7...`, US 10d <-> `+1...`)
 *   and short/extension CIDs (e.g. `1001`) without matching cross-country last-10 collisions.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
class GsmSimSelectionTest {

  private lateinit var context: Context
  private lateinit var telecom: TelecomManager
  private lateinit var handleSlot0: PhoneAccountHandle
  private lateinit var handleSlot1: PhoneAccountHandle

  @Before
  fun setUp() {
    context = RuntimeEnvironment.getApplication()
    GsmCallManager.configuredSimNumbers = null
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit().clear().commit()

    val sm = context.getSystemService(SubscriptionManager::class.java)
    val sub0 = ShadowSubscriptionManager.SubscriptionInfoBuilder.newBuilder()
      .setId(101)
      .setSimSlotIndex(0)
      .setIccId("8901000000000001")
      .setCountryIso("ru")
      .buildSubscriptionInfo()
    val sub1 = ShadowSubscriptionManager.SubscriptionInfoBuilder.newBuilder()
      .setId(102)
      .setSimSlotIndex(1)
      .setIccId("8901000000000002")
      .setCountryIso("ru")
      .buildSubscriptionInfo()
    Shadows.shadowOf(sm).setActiveSubscriptionInfos(sub0, sub1)

    telecom = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
    val component = ComponentName(context, "com.callagent.gateway.gsm.TestConnectionService")
    handleSlot0 = PhoneAccountHandle(component, "8901000000000001")
    handleSlot1 = PhoneAccountHandle(component, "8901000000000002")
    val shadowTelecom = Shadows.shadowOf(telecom)
    shadowTelecom.setReadPhoneStatePermission(true)
    shadowTelecom.setCallPhonePermission(true)
    telecom.registerPhoneAccount(
      PhoneAccount.builder(handleSlot0, "SIM0")
        .setCapabilities(PhoneAccount.CAPABILITY_CALL_PROVIDER or PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION)
        .build()
    )
    telecom.registerPhoneAccount(
      PhoneAccount.builder(handleSlot1, "SIM1")
        .setCapabilities(PhoneAccount.CAPABILITY_CALL_PROVIDER or PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION)
        .build()
    )
    shadowTelecom.enablePhoneAccount(handleSlot0, true)
    shadowTelecom.enablePhoneAccount(handleSlot1, true)
  }

  @After
  fun tearDown() {
    GsmCallManager.configuredSimNumbers = null
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit().clear().commit()
  }

  @Test
  fun dualSimSelectsSimFromIniWithoutSharedPreferences() {
    val iniLookup = GsmCallManager.SimNumberLookup(
      fallbackOwnNumber = "",
      slotNumbers = mapOf(
        0 to "+79001112233",
        1 to "+79004445566"
      )
    )

    val ok = GsmCallManager.makeCall(
      context = context,
      destination = "+79161234567",
      outboundCid = "+79004445566",
      headless = true,
      simNumberLookup = iniLookup
    )

    assertTrue("Expected dial via SIM slot 1 from INI lookup", ok)
    val calls = Shadows.shadowOf(telecom).allOutgoingCalls
    assertEquals(1, calls.size)
    @Suppress("DEPRECATION")
    val selected = calls.single().extras.getParcelable<PhoneAccountHandle>(
      TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE
    )
    assertEquals(handleSlot1, selected)
  }

  @Test
  fun iniLookupOverridesStaleSharedPreferencesAndUpdatesOnReload() {
    // Stale legacy prefs have the opposite slot mapping.
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putString("own_number_slot_0", "+79004445566")
      .putString("own_number_slot_1", "+79001112233")
      .commit()

    // Active INI config applied via configuredSimNumbers selects slot 0 for +79001112233.
    GsmCallManager.configuredSimNumbers = GsmCallManager.SimNumberLookup(
      slotNumbers = mapOf(
        0 to "+79001112233",
        1 to "+79004445566"
      )
    )
    assertTrue(
      GsmCallManager.makeCall(
        context = context,
        destination = "+79161234567",
        outboundCid = "+79001112233",
        headless = true
      )
    )
    val calls = Shadows.shadowOf(telecom).allOutgoingCalls
    assertEquals(1, calls.size)
    @Suppress("DEPRECATION")
    val firstSelected = calls[0].extras.getParcelable<PhoneAccountHandle>(
      TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE
    )
    assertEquals(handleSlot0, firstSelected)

    // Reload swaps numbers in INI without touching SharedPreferences -> now selects slot 1.
    GsmCallManager.configuredSimNumbers = GsmCallManager.SimNumberLookup(
      slotNumbers = mapOf(
        0 to "+79009998877",
        1 to "+79001112233"
      )
    )
    assertTrue(
      GsmCallManager.makeCall(
        context = context,
        destination = "+79161234568",
        outboundCid = "+79001112233",
        headless = true
      )
    )
    val updatedCalls = Shadows.shadowOf(telecom).allOutgoingCalls
    assertEquals(2, updatedCalls.size)
    @Suppress("DEPRECATION")
    val secondSelected = updatedCalls[1].extras.getParcelable<PhoneAccountHandle>(
      TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE
    )
    assertEquals(handleSlot1, secondSelected)

    // Unconfigured number in INI must NOT fall back to stale SharedPreferences.
    assertFalse(
      GsmCallManager.makeCall(
        context = context,
        destination = "+79161234569",
        outboundCid = "+79004445566",
        headless = true
      )
    )
  }

  @Test
  fun legacyModeWithoutIniLookupStillReadsSharedPreferences() {
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putString("own_number_slot_0", "+79001112233")
      .putString("own_number_slot_1", "+79004445566")
      .commit()

    val ok = GsmCallManager.makeCall(
      context = context,
      destination = "+79161234567",
      outboundCid = "+79001112233",
      headless = true
    )

    assertTrue("Legacy mode must keep reading SharedPreferences", ok)
    val calls = Shadows.shadowOf(telecom).allOutgoingCalls
    assertEquals(1, calls.size)
    @Suppress("DEPRECATION")
    val selected = calls.single().extras.getParcelable<PhoneAccountHandle>(
      TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE
    )
    assertEquals(handleSlot0, selected)
  }

  @Test
  fun russianNationalCidMatchesInternationalConfiguredSimNumber() {
    val iniLookup = GsmCallManager.SimNumberLookup(
      slotNumbers = mapOf(
        0 to "+79001112233",
        1 to "+79004445566"
      )
    )

    val ok = GsmCallManager.makeCall(
      context = context,
      destination = "+79161234567",
      outboundCid = "89004445566",
      headless = true,
      simNumberLookup = iniLookup
    )

    assertTrue("RU national CID 8900... must match +7900... on RU SIM", ok)
    val calls = Shadows.shadowOf(telecom).allOutgoingCalls
    assertEquals(1, calls.size)
    @Suppress("DEPRECATION")
    val selected = calls.single().extras.getParcelable<PhoneAccountHandle>(
      TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE
    )
    assertEquals(handleSlot1, selected)
  }

  @Test
  fun usNationalCidMatchesPlusOneConfiguredNumber() {
    assertTrue(GsmCallManager.samePhoneNumber("4155550100", "+14155550100", "US"))
    assertTrue(GsmCallManager.samePhoneNumber("+1 (415) 555-0100", "415-555-0100", "US"))
    assertTrue(GsmCallManager.samePhoneNumber("4155550100", "+14155550100", null))
  }

  @Test
  fun shortExtensionCidMatchesExactDigitsOnDualSim() {
    val iniLookup = GsmCallManager.SimNumberLookup(
      slotNumbers = mapOf(
        0 to "1001",
        1 to "1002"
      )
    )

    val ok = GsmCallManager.makeCall(
      context = context,
      destination = "+79161234567",
      outboundCid = "1002",
      headless = true,
      simNumberLookup = iniLookup
    )

    assertTrue("Short extension CID 1002 must select matching SIM slot", ok)
    val calls = Shadows.shadowOf(telecom).allOutgoingCalls
    assertEquals(1, calls.size)
    @Suppress("DEPRECATION")
    val selected = calls.single().extras.getParcelable<PhoneAccountHandle>(
      TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE
    )
    assertEquals(handleSlot1, selected)
    assertFalse(GsmCallManager.samePhoneNumber("1001", "+79001231001", "RU"))
  }

  @Test
  fun crossCountryLastTenDigitsNeverMatch() {
    assertFalse(GsmCallManager.samePhoneNumber("+79001234567", "+19001234567", "RU"))
    assertFalse(GsmCallManager.samePhoneNumber("+79001234567", "+19001234567", "US"))
    assertFalse(GsmCallManager.samePhoneNumber("+79001234567", "+19001234567", null))
    assertFalse(GsmCallManager.samePhoneNumber("89001234567", "+79001234567", "US"))
    assertTrue(GsmCallManager.samePhoneNumber("0079001234567", "+79001234567", null))
  }
}
