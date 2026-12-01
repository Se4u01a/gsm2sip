package com.callagent.gateway.service

import android.content.Context
import android.net.Network
import android.util.Log
import com.callagent.gateway.bridge.CallOrchestrator
import com.callagent.gateway.config.GatewayIniConfig
import com.callagent.gateway.net.StunClient
import com.callagent.gateway.sip.SipBuilder
import com.callagent.gateway.sip.SipClient
import com.callagent.gateway.sip.engine.BridgeListener
import com.callagent.gateway.sip.engine.BridgeState
import com.callagent.gateway.sip.engine.SipGatewayRuntime
import java.util.UUID

/**
 * Flavor `legacy` runtime factory.
 *
 * Wraps the existing untouched SipClient + CallOrchestrator + StunClient stack
 * so the legacy APK remains 100% intact for rollback until Stage 5 cleanup.
 */
object SipGatewayRuntimeFactory {
  const val supportsSipMessages = true
  const val usesIniConfig = false

  private const val TAG = "LegacySipRuntime"

  fun create(
    service: GatewayService,
    server: String,
    port: Int,
    username: String,
    password: String,
    localIp: String,
    activeNetwork: Network?,
    orchestratorListener: BridgeListener,
    logCallback: (String) -> Unit,
    onConnectionLost: () -> Unit,
    @Suppress("UNUSED_PARAMETER") iniConfig: GatewayIniConfig? = null
  ): SipGatewayRuntime {
    val prefs = service.getSharedPreferences("gateway", Context.MODE_PRIVATE)
    SipBuilder.codecMode = prefs.getString("codec", "g722") ?: "g722"

    val useStun = prefs.getBoolean("use_stun", true)
    val stunResult = if (!useStun) null else try {
      StunClient.discover(network = activeNetwork)
    } catch (e: Exception) {
      Log.e(TAG, "STUN exception: ${e.javaClass.simpleName}: ${e.message}")
      null
    }
    val publicIp = stunResult?.publicIp ?: localIp
    when {
      !useStun ->
        logCallback("STUN off — direct SIP, advertising $localIp")

      stunResult != null ->
        logCallback("STUN public IP: ${stunResult.publicIp}:${stunResult.publicPort}")

      else ->
        logCallback("STUN failed, using local IP for SDP")
    }

    val useTls = prefs.getBoolean("sip_tls", false)
    if (useTls) logCallback("SIP transport: TLS to $server:$port")

    val sip = SipClient(
      username = username,
      password = password,
      serverDomain = server,
      serverPort = port,
      localIp = localIp,
      localPort = 5062,
      network = activeNetwork,
      publicIp = publicIp,
      useTls = useTls,
      srtpRequested = prefs.getBoolean("srtp_enabled", false)
    )
    val orch = CallOrchestrator(service, sip)
    orch.listener = object : CallOrchestrator.OrchestratorListener {
      override fun onStateChanged(state: CallOrchestrator.BridgeState, info: String) =
        orchestratorListener.onStateChanged(BridgeState.valueOf(state.name), info)

      override fun onError(error: String) = orchestratorListener.onError(error)
      override fun onRtpStats(stats: String) = orchestratorListener.onRtpStats(stats)
    }
    sip.logListener = { msg -> logCallback("SIP: $msg") }
    sip.onSmsRequest = { msg ->
      // Retransmissions without X-SMS-Id retain the same transaction identity.
      val id = msg.header("x-sms-id")?.trim()?.takeIf { it.isNotEmpty() }
        ?: msg.callId?.trim()?.takeIf { it.isNotEmpty() }?.let {
          "sip-" + UUID.nameUUIDFromBytes("$it ${msg.cseq}".toByteArray())
        }
      service.onSmsSendRequest(
        SmsSendRequest(
          contentType = msg.contentType,
          target = msg.header("x-sms-to") ?: msg.requestUri?.let(msg::extractUser)
          ?: msg.to?.let(msg::extractUser),
          text = msg.body,
          id = id,
          subId = msg.header("x-sms-sim-sub")?.trim()?.toIntOrNull(),
          slot = msg.header("x-sms-sim-slot")?.trim()?.toIntOrNull()
        )
      )
    }
    sip.onConnectionLost = onConnectionLost

    return object : SipGatewayRuntime {
      override val stackName: String = "legacy"
      override val isRegistered: Boolean get() = sip.registered
      override val bridgeStateName: String get() = orch.bridgeState.name
      override val isCallActive: Boolean
        get() = orch.bridgeState != CallOrchestrator.BridgeState.IDLE
      override val isMonitoring: Boolean get() = orch.isMonitoring
      override val managesOwnRegistrationBackoff: Boolean = false

      override fun start() {
        orch.start()
        sip.start()
      }

      override fun stop() {
        orch.stop()
        sip.stop()
      }

      override fun retryRegistrationNow() {
        sip.retryNow()
      }

      override fun handleNetworkIpChanged(newLocalIp: String) {
        onConnectionLost()
      }

      override fun initiateDiallerCall(number: String) {
        orch.initiateDiallerCall(number)
      }

      override fun setAgentMuted(muted: Boolean) {
        orch.setAgentMuted(muted)
      }

      override fun setMonitorEnabled(enabled: Boolean) {
        orch.setMonitorEnabled(enabled)
      }

      override fun sendSipMessage(
        targetUri: String,
        fromUser: String,
        body: String,
        extraHeaders: List<String>,
        contentType: String
      ): Int {
        return sip.sendSipMessage(
          targetUri = targetUri,
          fromUser = fromUser,
          body = body,
          extraHeaders = extraHeaders,
          contentType = contentType
        )
      }
    }
  }
}
