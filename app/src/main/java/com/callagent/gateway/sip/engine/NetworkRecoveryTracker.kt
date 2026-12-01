package com.callagent.gateway.sip.engine

/**
 * Pure network-change and in-call Wi-Fi recovery tracker.
 *
 * Tracks whether the SIP-carrying network dropped or changed IP while a call was active
 * (when touching the SIP transport must be deferred), and decides what recovery action
 * to execute immediately or once the bridge returns to [BridgeState.IDLE].
 *
 * Distinguishes benign cellular data SUSPENDED callbacks during a GSM call (where Wi-Fi
 * remains online with the same IP) from genuine Wi-Fi outages or IP address changes.
 */
class NetworkRecoveryTracker {

  sealed class Action {
    data object None : Action()
    data class NotifyIpOrOutageRecovery(val previousIp: String, val newIp: String, val ipChanged: Boolean) : Action()
    data object RetryRegistration : Action()
    data object Reconnect : Action()
  }

  private var currentIp: String = ""
  private var networkWasLost: Boolean = false
  private var deferredCheck: Boolean = false

  val localIp: String
    @Synchronized get() = currentIp

  val isNetworkLost: Boolean
    @Synchronized get() = networkWasLost

  val hasDeferredRecovery: Boolean
    @Synchronized get() = deferredCheck || networkWasLost

  @Synchronized
  fun reset(initialIp: String) {
    currentIp = initialIp
    networkWasLost = false
    deferredCheck = false
  }

  /**
   * Record a ConnectivityManager `onLost` callback.
   *
   * Returns `true` if connectivity actually dropped (no active internet network or IP became
   * `0.0.0.0` / moved away from [currentIp]), as opposed to cellular data suspending while
   * Wi-Fi continues serving SIP.
   */
  @Synchronized
  fun onNetworkLost(activeOnline: Boolean, observedIp: String, callActive: Boolean): Boolean {
    val ipInvalid = observedIp.isEmpty() || observedIp == "0.0.0.0"
    val ipMoved = currentIp.isNotEmpty() && !ipInvalid && observedIp != currentIp
    val genuineOutage = !activeOnline || ipInvalid
    if (genuineOutage || ipMoved) {
      if (genuineOutage) {
        networkWasLost = true
      }
      if (callActive) {
        deferredCheck = true
      }
      return true
    }
    return false
  }

  /**
   * Record `onAvailable`, `onCapabilitiesChanged`, `onLinkPropertiesChanged`, or post-call
   * idle flush. While [callActive] is true, defers recovery instead of disturbing the active
   * call and returns [Action.None].
   */
  @Synchronized
  fun evaluate(
    observedIp: String,
    networkAvailable: Boolean,
    callActive: Boolean,
    hasRuntime: Boolean,
    isRegistered: Boolean,
    managesOwnBackoff: Boolean
  ): Action {
    if (currentIp.isEmpty()) return Action.None

    val validIp = observedIp.isNotEmpty() && observedIp != "0.0.0.0"
    if (callActive) {
      if (networkAvailable || (validIp && observedIp != currentIp) || networkWasLost) {
        deferredCheck = true
      }
      return Action.None
    }

    if (!validIp) {
      return Action.None
    }

    deferredCheck = false
    val ipChanged = observedIp != currentIp
    val recoveredFromOutage = networkAvailable && networkWasLost
    if (recoveredFromOutage) {
      networkWasLost = false
    }

    if (ipChanged || recoveredFromOutage) {
      val prev = currentIp
      currentIp = observedIp
      return Action.NotifyIpOrOutageRecovery(
        previousIp = prev,
        newIp = observedIp,
        ipChanged = ipChanged
      )
    }

    if (!isRegistered) {
      return when {
        hasRuntime && managesOwnBackoff ->
          if (networkAvailable) Action.RetryRegistration else Action.None

        !hasRuntime ->
          if (networkAvailable) Action.Reconnect else Action.None

        else -> Action.Reconnect
      }
    }

    return Action.None
  }
}
