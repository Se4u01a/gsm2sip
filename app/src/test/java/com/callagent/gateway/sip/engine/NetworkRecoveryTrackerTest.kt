package com.callagent.gateway.sip.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkRecoveryTrackerTest {

  @Test
  fun ignoresBenignCellularSuspendedDuringCallWhenWifiStaysUpWithSameIp() {
    val tracker = NetworkRecoveryTracker()
    tracker.reset("192.168.1.50")

    // Cellular data suspends during a GSM call while Wi-Fi remains online with same IP.
    val lost = tracker.onNetworkLost(
      activeOnline = true,
      observedIp = "192.168.1.50",
      callActive = true
    )
    assertFalse(lost)
    assertFalse(tracker.isNetworkLost)
    assertFalse(tracker.hasDeferredRecovery)
  }

  @Test
  fun recordsWifiOutageAndSameIpRecoveryDuringCallAndFlushesAtIdle() {
    val tracker = NetworkRecoveryTracker()
    tracker.reset("192.168.1.50")

    // Wi-Fi drops mid-call.
    val lost = tracker.onNetworkLost(
      activeOnline = false,
      observedIp = "0.0.0.0",
      callActive = true
    )
    assertTrue(lost)
    assertTrue(tracker.isNetworkLost)
    assertTrue(tracker.hasDeferredRecovery)

    // Wi-Fi comes back during the call with the SAME IP -> deferred, must not disturb active call.
    val duringCall = tracker.evaluate(
      observedIp = "192.168.1.50",
      networkAvailable = true,
      callActive = true,
      hasRuntime = true,
      isRegistered = true,
      managesOwnBackoff = true
    )
    assertEquals(NetworkRecoveryTracker.Action.None, duringCall)
    assertTrue(tracker.isNetworkLost)
    assertTrue(tracker.hasDeferredRecovery)

    // Call returns to IDLE -> deferred outage recovery fires handleIpChange even with same IP!
    val atIdle = tracker.evaluate(
      observedIp = "192.168.1.50",
      networkAvailable = true,
      callActive = false,
      hasRuntime = true,
      isRegistered = true,
      managesOwnBackoff = true
    )
    assertEquals(
      NetworkRecoveryTracker.Action.NotifyIpOrOutageRecovery(
        previousIp = "192.168.1.50",
        newIp = "192.168.1.50",
        ipChanged = false
      ),
      atIdle
    )
    assertFalse(tracker.isNetworkLost)
    assertFalse(tracker.hasDeferredRecovery)
  }

  @Test
  fun detectsLinkPropertiesIpChangeBothIdleAndDeferredAcrossCall() {
    val tracker = NetworkRecoveryTracker()
    tracker.reset("192.168.1.50")

    // Idle DHCP renewal via onLinkPropertiesChanged (networkAvailable = false).
    val idleRenewal = tracker.evaluate(
      observedIp = "192.168.1.77",
      networkAvailable = false,
      callActive = false,
      hasRuntime = true,
      isRegistered = true,
      managesOwnBackoff = true
    )
    assertEquals(
      NetworkRecoveryTracker.Action.NotifyIpOrOutageRecovery(
        previousIp = "192.168.1.50",
        newIp = "192.168.1.77",
        ipChanged = true
      ),
      idleRenewal
    )
    assertEquals("192.168.1.77", tracker.localIp)

    // Second IP change happens while a call is active -> deferred until IDLE.
    val busyChange = tracker.evaluate(
      observedIp = "192.168.1.99",
      networkAvailable = false,
      callActive = true,
      hasRuntime = true,
      isRegistered = true,
      managesOwnBackoff = true
    )
    assertEquals(NetworkRecoveryTracker.Action.None, busyChange)
    assertTrue(tracker.hasDeferredRecovery)
    assertEquals("192.168.1.77", tracker.localIp)

    val idleFlush = tracker.evaluate(
      observedIp = "192.168.1.99",
      networkAvailable = false,
      callActive = false,
      hasRuntime = true,
      isRegistered = true,
      managesOwnBackoff = true
    )
    assertEquals(
      NetworkRecoveryTracker.Action.NotifyIpOrOutageRecovery(
        previousIp = "192.168.1.77",
        newIp = "192.168.1.99",
        ipChanged = true
      ),
      idleFlush
    )
    assertEquals("192.168.1.99", tracker.localIp)
  }

  @Test
  fun outageStillDownAtIdleStaysLostUntilNetworkReturns() {
    val tracker = NetworkRecoveryTracker()
    tracker.reset("192.168.1.50")

    assertTrue(tracker.onNetworkLost(activeOnline = false, observedIp = "0.0.0.0", callActive = true))

    // Call ends while Wi-Fi is still down -> returns None, keeps networkWasLost=true.
    val stillDown = tracker.evaluate(
      observedIp = "0.0.0.0",
      networkAvailable = false,
      callActive = false,
      hasRuntime = true,
      isRegistered = false,
      managesOwnBackoff = true
    )
    assertEquals(NetworkRecoveryTracker.Action.None, stillDown)
    assertTrue(tracker.isNetworkLost)

    // Later Wi-Fi comes back -> triggers outage recovery.
    val recovered = tracker.evaluate(
      observedIp = "192.168.1.50",
      networkAvailable = true,
      callActive = false,
      hasRuntime = true,
      isRegistered = false,
      managesOwnBackoff = true
    )
    assertEquals(
      NetworkRecoveryTracker.Action.NotifyIpOrOutageRecovery(
        previousIp = "192.168.1.50",
        newIp = "192.168.1.50",
        ipChanged = false
      ),
      recovered
    )
    assertFalse(tracker.isNetworkLost)
  }

  @Test
  fun unregisteredIdlePjsipRetriesRegistrationWhileLegacyReconnects() {
    val tracker = NetworkRecoveryTracker()
    tracker.reset("192.168.1.50")

    val pjsipRetry = tracker.evaluate(
      observedIp = "192.168.1.50",
      networkAvailable = true,
      callActive = false,
      hasRuntime = true,
      isRegistered = false,
      managesOwnBackoff = true
    )
    assertEquals(NetworkRecoveryTracker.Action.RetryRegistration, pjsipRetry)

    val legacyReconnect = tracker.evaluate(
      observedIp = "192.168.1.50",
      networkAvailable = true,
      callActive = false,
      hasRuntime = true,
      isRegistered = false,
      managesOwnBackoff = false
    )
    assertEquals(NetworkRecoveryTracker.Action.Reconnect, legacyReconnect)
  }
}
