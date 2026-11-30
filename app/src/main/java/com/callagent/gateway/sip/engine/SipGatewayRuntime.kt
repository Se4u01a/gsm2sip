package com.callagent.gateway.sip.engine

enum class BridgeState {
  IDLE, GSM_RINGING, GSM_ANSWERED, SIP_CALLING, SIP_RINGING, BRIDGED, GSM_DIALING, TEARING_DOWN
}

interface BridgeListener {
  fun onStateChanged(state: BridgeState, info: String)
  fun onError(error: String)
  fun onRtpStats(stats: String)
}

/**
 * Facade separating GatewayService from the concrete SIP stack compiled into the APK.
 *
 * Exactly one implementation of SipGatewayRuntimeFactory is compiled into each APK flavor:
 *  - flavor `pjsip`  -> app/src/pjsip/.../SipGatewayRuntimeFactory.kt (PjSipEngine + PjCallOrchestrator)
 *  - flavor `legacy` -> app/src/legacy/.../SipGatewayRuntimeFactory.kt (existing untouched SipClient + CallOrchestrator)
 */
interface SipGatewayRuntime {
  val stackName: String
  val isRegistered: Boolean
  val bridgeStateName: String
  val isCallActive: Boolean
  val isMonitoring: Boolean

  /**
   * True when the runtime manages its own registration retry backoff and IP changes
   * in-place (PJSIP) without needing GatewayService to tear down and recreate the
   * entire engine on ConnectivityManager capability updates.
   */
  val managesOwnRegistrationBackoff: Boolean

  fun start()
  fun stop()
  fun retryRegistrationNow()
  fun handleNetworkIpChanged(newLocalIp: String = "")
  fun initiateDiallerCall(number: String)
  fun setAgentMuted(muted: Boolean)
  fun setMonitorEnabled(enabled: Boolean)

  /**
   * Outbound SIP MESSAGE (used only by legacy stack; PJSIP MVP returns 405 and logs warning).
   */
  fun sendSipMessage(
    targetUri: String,
    fromUser: String,
    body: String,
    extraHeaders: List<String>,
    contentType: String = "text/plain;charset=UTF-8"
  ): Int
}
