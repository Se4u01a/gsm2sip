package com.callagent.gateway.sip.engine

/**
 * Stack-agnostic SIP engine interface.
 *
 * All PJSUA2 / native details stay strictly behind this interface in app/src/pjsip/.
 */
interface SipEngine {
  interface Listener {
    fun onRegistrationChanged(state: SipRegistrationState)
    fun onIncomingCall(invite: SipIncomingInvite)
    fun onCallProgress(handle: SipCallHandle, state: SipCallProgressState, statusCode: Int, reason: String)
    fun onCallMediaActive(
      handle: SipCallHandle,
      callConfSlot: Int,
      codecName: String,
      clockRateHz: Int,
      onHold: Boolean = false
    )

    fun onCallMediaInactive(handle: SipCallHandle)

    /**
     * Terminal media bridge connection failure (e.g., PJMEDIA conference slot connect failure),
     * distinct from intentional SDP hold / inactive renegotiation ([onCallMediaInactive]).
     */
    fun onCallMediaConnectFailed(handle: SipCallHandle, reason: String) {}

    fun onCallEnded(info: SipCallEndInfo)
    fun onDtmfReceived(event: SipDtmfEvent)
    fun onLog(message: String)
    fun onFatalError(message: String)
  }

  val isRegistered: Boolean
  val username: String
  val serverDomain: String

  var listener: Listener?

  fun start(config: SipConfig)
  fun stop()
  fun retryRegistrationNow()
  fun handleIpChange(newLocalIp: String = "")

  /**
   * Place an outgoing GSM -> SIP call to [targetNumber] (SIM MSISDN or account fallback).
   * Automatically adds P-Asserted-Identity for [callerNumber] (or anonymous@anonymous.invalid).
   */
  fun makeCall(targetNumber: String, callerNumber: String?): SipCallHandle?

  fun sendRinging(handle: SipCallHandle)
  fun answer(handle: SipCallHandle)
  fun reject(handle: SipCallHandle, statusCode: Int, reason: String = "")
  fun hangup(handle: SipCallHandle, statusCode: Int = 0, reason: String = "")

  /**
   * Structured RTP/RTCP/jitter-buffer stats for the call's active audio stream.
   * Must be safe to call from background diagnostics/watchdog threads without deadlocking.
   */
  fun getCallStreamStats(handle: SipCallHandle): SipStreamStats? = null

  /**
   * Optional compact RTP/RTCP/jitter-buffer summary for periodic call diagnostics.
   */
  fun getCallStreamStatSummary(handle: SipCallHandle): String? =
    getCallStreamStats(handle)?.formatCompact()
}
