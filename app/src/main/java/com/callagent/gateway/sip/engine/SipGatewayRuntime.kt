package com.callagent.gateway.sip.engine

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

  fun start()
  fun stop()
  fun retryRegistrationNow()
  fun handleNetworkIpChanged()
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
