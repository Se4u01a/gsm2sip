package com.callagent.gateway.service

import android.content.Context
import android.net.Network
import com.callagent.gateway.config.GatewayIniConfig
import com.callagent.gateway.gsm.GsmCallManager
import com.callagent.gateway.pjsip.PjCallOrchestrator
import com.callagent.gateway.pjsip.PjSipEngine
import com.callagent.gateway.sip.engine.BridgeListener
import com.callagent.gateway.sip.engine.SipConfig
import com.callagent.gateway.sip.engine.SipGatewayRuntime
import com.callagent.gateway.sip.engine.Stage1AudioMode

/**
 * Flavor `pjsip` runtime factory (Stage 4 INI-driven).
 *
 * Single-stack guarantee: this flavor NEVER imports or instantiates legacy
 * SipClient / SipCall / SipBuilder / RtpSession / StunClient.
 */
object SipGatewayRuntimeFactory {
  const val supportsSipMessages = false
  const val usesIniConfig = true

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
    @Suppress("UNUSED_PARAMETER") onConnectionLost: () -> Unit,
    iniConfig: GatewayIniConfig? = null
  ): SipGatewayRuntime {
    val config: SipConfig
    val audioMode: Stage1AudioMode
    val gsmDialTimeoutMs: Long
    val rtpInactivityTimeoutMs: Long
    val ownNumberProvider: ((Int?) -> String)?
    val simNumberLookup: GsmCallManager.SimNumberLookup?
    val stage1SipOnlyProvider: (() -> Boolean)?
    val dumpAudioProvider: (() -> Boolean)?
    val initialAudioDiag: Boolean

    if (iniConfig != null) {
      config = iniConfig.toSipConfig(localIp = localIp)
      audioMode = iniConfig.media.stage1AudioMode
      gsmDialTimeoutMs = iniConfig.gsm.dialTimeoutSec * 1000L
      rtpInactivityTimeoutMs = iniConfig.media.rtpInactivityTimeoutSec * 1000L
      ownNumberProvider = { slot -> iniConfig.gsm.resolveOwnNumberForSlot(slot) }
      simNumberLookup = GsmCallManager.SimNumberLookup(
        fallbackOwnNumber = iniConfig.gsm.ownNumber,
        slotNumbers = iniConfig.gsm.ownNumberBySlot
      )
      stage1SipOnlyProvider = { iniConfig.media.stage1SipOnly }
      dumpAudioProvider = { iniConfig.audio.dumpAudio }
      initialAudioDiag = iniConfig.audio.audioDiag
    } else {
      val prefs = service.getSharedPreferences("gateway", Context.MODE_PRIVATE)
      audioMode = when (prefs.getString("stage1_audio_mode", "gsm")?.lowercase()) {
        "silence" -> Stage1AudioMode.SILENCE
        "loopback" -> Stage1AudioMode.LOOPBACK
        "tone" -> Stage1AudioMode.TONE
        else -> Stage1AudioMode.GSM_BRIDGE
      }
      val tlsEnabled = prefs.getBoolean("sip_tls", false)
      val srtpEnabled = tlsEnabled && prefs.getBoolean("srtp_enabled", false)
      config = SipConfig(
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
      gsmDialTimeoutMs = 45_000L
      rtpInactivityTimeoutMs = 30_000L
      ownNumberProvider = null
      simNumberLookup = null
      stage1SipOnlyProvider = null
      dumpAudioProvider = { false }
      initialAudioDiag = prefs.getBoolean("audio_diag", false)
    }

    val engine = PjSipEngine()
    val orchestrator = PjCallOrchestrator(
      context = service,
      sipEngine = engine,
      audioMode = audioMode,
      dumpAudioProvider = dumpAudioProvider,
      initialAudioDiag = initialAudioDiag,
      ownNumberProvider = ownNumberProvider,
      simNumberLookup = simNumberLookup,
      stage1SipOnlyProvider = stage1SipOnlyProvider,
      gsmDialTimeoutMs = gsmDialTimeoutMs,
      rtpInactivityTimeoutMs = rtpInactivityTimeoutMs
    )
    orchestrator.listener = orchestratorListener
    orchestrator.logListener = { msg -> logCallback("SIP: $msg") }

    logCallback(
      "Stack: PJSIP 2.18 (localIp=${localIp.ifEmpty { "auto" }}, localPort=${config.localPort}, " +
        "audioMode=$audioMode, rtpTimeout=${rtpInactivityTimeoutMs / 1000}s)"
    )

    return object : SipGatewayRuntime {
      override val stackName: String = "pjsip-2.18"
      override val isRegistered: Boolean get() = engine.isRegistered
      override val bridgeStateName: String get() = orchestrator.bridgeState.name
      override val isCallActive: Boolean
        get() = orchestrator.hasActiveOrPendingCall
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

      override fun setAudioDiagEnabled(enabled: Boolean) {
        orchestrator.setAudioDiagEnabled(enabled)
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
