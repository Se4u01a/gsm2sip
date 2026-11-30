package com.callagent.gateway.service

import android.content.Context
import android.net.Network
import com.callagent.gateway.pjsip.PjCallOrchestrator
import com.callagent.gateway.pjsip.PjSipEngine
import com.callagent.gateway.sip.engine.BridgeListener
import com.callagent.gateway.sip.engine.BridgeState
import com.callagent.gateway.sip.engine.SipConfig
import com.callagent.gateway.sip.engine.SipGatewayRuntime
import com.callagent.gateway.sip.engine.Stage1AudioMode

/**
 * Flavor `pjsip` runtime factory.
 *
 * Single-stack guarantee: this flavor NEVER imports or instantiates legacy
 * SipClient / SipCall / SipBuilder / RtpSession / StunClient.
 */
object SipGatewayRuntimeFactory {
  const val supportsSipMessages = false

  fun create(
    service: GatewayService,
    server: String,
    port: Int,
    username: String,
    password: String,
    localIp: String,
    @Suppress("UNUSED_PARAMETER") activeNetwork: Network?,
    orchestratorListener: BridgeListener,
    logCallback: (String) -> Unit,
    @Suppress("UNUSED_PARAMETER") onConnectionLost: () -> Unit
  ): SipGatewayRuntime {
    val prefs = service.getSharedPreferences("gateway", Context.MODE_PRIVATE)
    val audioMode = when (prefs.getString("stage1_audio_mode", "gsm")?.lowercase()) {
      "silence" -> Stage1AudioMode.SILENCE
      "loopback" -> Stage1AudioMode.LOOPBACK
      "tone" -> Stage1AudioMode.TONE
      else -> Stage1AudioMode.GSM_BRIDGE
    }

    // Match MainActivity UI & legacy SipClient: SRTP checkbox is disabled when TLS is off,
    // so a stale persisted srtp_enabled=true must only take effect while sip_tls=true.
    // SipConfigValidator still rejects explicit tlsEnabled=true or srtpEnabled=true without fallback.
    val tlsEnabled = prefs.getBoolean("sip_tls", false)
    val srtpEnabled = tlsEnabled && prefs.getBoolean("srtp_enabled", false)

    val config = SipConfig(
      server = server,
      port = port,
      username = username,
      password = password,
      localIp = localIp,
      localPort = 5062,
      rtpPortStart = 30000,
      rtpPortRange = 10000,
      registrationExpiresSec = 1800,
      tlsEnabled = tlsEnabled,
      srtpEnabled = srtpEnabled,
      stunEnabled = prefs.getBoolean("use_stun", false),
      smsForwardSip = prefs.getBoolean("sms_forward_sip", false),
      stage1AudioMode = audioMode
    )

    val engine = PjSipEngine()
    val orchestrator = PjCallOrchestrator(service, engine, audioMode = audioMode)
    orchestrator.listener = orchestratorListener
    orchestrator.logListener = { msg -> logCallback("SIP: $msg") }

    logCallback("Stack: PJSIP 2.18 (localIp=$localIp, audioMode=$audioMode)")

    return object : SipGatewayRuntime {
      override val stackName: String = "pjsip-2.18"
      override val isRegistered: Boolean get() = engine.isRegistered
      override val bridgeStateName: String get() = orchestrator.bridgeState.name
      override val isCallActive: Boolean
        get() = orchestrator.bridgeState != BridgeState.IDLE
      override val isMonitoring: Boolean get() = orchestrator.isMonitoring
      override val managesOwnRegistrationBackoff: Boolean = true

      override fun start() {
        orchestrator.start()
        engine.start(config)
      }

      override fun stop() {
        orchestrator.stop()
        engine.stop()
      }

      override fun retryRegistrationNow() {
        engine.retryRegistrationNow()
      }

      override fun handleNetworkIpChanged(newLocalIp: String) {
        engine.handleIpChange(newLocalIp)
      }

      override fun initiateDiallerCall(number: String) {
        orchestrator.initiateDiallerCall(number)
      }

      override fun setAgentMuted(muted: Boolean) {
        orchestrator.setAgentMuted(muted)
      }

      override fun setMonitorEnabled(enabled: Boolean) {
        orchestrator.setMonitorEnabled(enabled)
      }

      override fun sendSipMessage(
        targetUri: String,
        fromUser: String,
        body: String,
        extraHeaders: List<String>,
        contentType: String
      ): Int {
        logCallback("WARN: Outbound SIP MESSAGE disabled in PJSIP MVP (target=$targetUri)")
        return 405
      }
    }
  }
}
