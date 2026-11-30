package com.callagent.gateway.pjsip

import android.annotation.SuppressLint
import android.content.Context
import android.telecom.Call
import android.telecom.DisconnectCause
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import com.callagent.gateway.bridge.CallOrchestrator
import com.callagent.gateway.gsm.GsmCallManager
import com.callagent.gateway.sip.engine.CallMediaReadinessTracker
import com.callagent.gateway.sip.engine.DtmfTimestampTracker
import com.callagent.gateway.sip.engine.SipCallEndInfo
import com.callagent.gateway.sip.engine.SipCallHandle
import com.callagent.gateway.sip.engine.SipCallProgressState
import com.callagent.gateway.sip.engine.SipDtmfEvent
import com.callagent.gateway.sip.engine.SipEngine
import com.callagent.gateway.sip.engine.SipIncomingInvite
import com.callagent.gateway.sip.engine.SipRegistrationState
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Stage 1 call orchestrator for PJSIP 2.18 (signaling, single-call arbitration,
 * timeouts, DTMF RFC 4733 -> Telecom relay, and Stage 1 tone/loopback/silence verification
 * without GSM audio bridge wiring yet — GSM audio is connected in Stage 2).
 */
class PjCallOrchestrator(
  private val context: Context,
  private val sipEngine: SipEngine
) : SipEngine.Listener, GsmCallManager.Listener {

  @Volatile
  var bridgeState: CallOrchestrator.BridgeState = CallOrchestrator.BridgeState.IDLE
    private set

  @Volatile
  var listener: CallOrchestrator.OrchestratorListener? = null
  @Volatile
  var logListener: ((String) -> Unit)? = null
  @Volatile
  var isMonitoring: Boolean = false
    private set

  private val timers: ScheduledExecutorService =
    Executors.newSingleThreadScheduledExecutor { r ->
      Thread(r, "pj-bridge-timers").apply { isDaemon = true }
    }

  private val callGeneration = AtomicLong(0L)
  private val mediaReadiness = CallMediaReadinessTracker()
  private val dtmfTracker = DtmfTimestampTracker(
    onBegin = { digit -> GsmCallManager.dtmfRelay.begin(digit) },
    onEnd = { digit -> GsmCallManager.dtmfRelay.end(digit) }
  )

  @Volatile
  private var activeSipCall: SipCallHandle? = null
  @Volatile
  private var activeGsmCall: Call? = null
  @Volatile
  private var sipRetryCount: Int = 0
  @Volatile
  private var currentIncomingCaller: String? = null

  fun start() {
    sipEngine.listener = this
    GsmCallManager.listener = this
    Log.i(TAG, "PjCallOrchestrator started")
  }

  fun stop() {
    tearDown("Orchestrator stopped")
    sipEngine.listener = null
    if (GsmCallManager.listener === this) {
      GsmCallManager.listener = null
    }
    timers.shutdownNow()
  }

  fun initiateDiallerCall(number: String) {
    if (bridgeState != CallOrchestrator.BridgeState.IDLE) {
      emitLog("Dialler call ignored — gateway busy ($bridgeState)")
      return
    }
    val gen = callGeneration.incrementAndGet()
    mediaReadiness.reset()
    dtmfTracker.reset()
    setState(CallOrchestrator.BridgeState.GSM_DIALING, "Dialing $number")
    val ok = GsmCallManager.makeCall(context, number, outboundCid = null, headless = false)
    if (!ok) {
      tearDown("Failed to place GSM call to $number")
    } else {
      scheduleForGeneration(gen, GSM_DIAL_TIMEOUT_MS) {
        if (bridgeState == CallOrchestrator.BridgeState.GSM_DIALING) {
          tearDown("GSM dial timeout (45s)")
        }
      }
    }
  }

  fun setAgentMuted(muted: Boolean) {
    emitLog("Stage 1: setAgentMuted($muted) recorded (GSM audio bridge wired in Stage 2)")
  }

  fun setMonitorEnabled(enabled: Boolean) {
    isMonitoring = enabled
    emitLog("Stage 1: setMonitorEnabled($enabled) recorded (GSM audio bridge wired in Stage 2)")
  }

  // ── SipEngine.Listener ──────────────────────────────────────────────

  override fun onRegistrationChanged(state: SipRegistrationState) {
    val info = if (state.registered) {
      "SIP registered"
    } else {
      "SIP offline (${state.statusCode} ${state.reason})".trim()
    }
    listener?.onStateChanged(bridgeState, info)
  }

  override fun onIncomingCall(invite: SipIncomingInvite) {
    // Single-call policy: if already in a call, reply 486 Busy Here.
    if (bridgeState != CallOrchestrator.BridgeState.IDLE || activeSipCall != null) {
      emitLog("Rejecting incoming SIP call ${invite.handle.callId} with 486 Busy Here (state=$bridgeState)")
      sipEngine.reject(invite.handle, 486, "Busy Here")
      return
    }

    val destination = invite.destinationNumber
    if (destination.isNullOrBlank()) {
      emitLog("Rejecting incoming SIP call ${invite.handle.callId} with 484 Address Incomplete (no destination)")
      sipEngine.reject(invite.handle, 484, "Address Incomplete")
      return
    }

    val gen = callGeneration.incrementAndGet()
    activeSipCall = invite.handle
    mediaReadiness.reset()
    dtmfTracker.reset()
    sipEngine.sendRinging(invite.handle)

    // Stage 1 option: if prefs `stage1_sip_only` is enabled, answer SIP directly
    // without touching GSM (for pure SIP/tone/loopback verification on Poco X3 NFC).
    val sipOnly = context.getSharedPreferences("gateway", Context.MODE_PRIVATE)
      .getBoolean("stage1_sip_only", false)
    if (sipOnly) {
      emitLog("Stage 1 SIP-only mode: answering callId=${invite.handle.callId} (dst=$destination) directly")
      setState(CallOrchestrator.BridgeState.SIP_RINGING, "Stage 1 SIP-only ($destination)")
      sipEngine.answer(invite.handle)
      return
    }

    setState(CallOrchestrator.BridgeState.GSM_DIALING, "Dialing $destination")
    val dialed = GsmCallManager.makeCall(
      context = context,
      destination = destination,
      outboundCid = invite.outboundCallerId,
      headless = true
    )
    if (!dialed) {
      emitLog("GSM dial failed for $destination -> replying 503 Service Unavailable")
      sipEngine.reject(invite.handle, 503, "Service Unavailable")
      tearDown("GSM dial refused")
      return
    }

    scheduleForGeneration(gen, GSM_DIAL_TIMEOUT_MS) {
      if (bridgeState == CallOrchestrator.BridgeState.GSM_DIALING) {
        emitLog("GSM dial timeout (45s) -> replying 408 Request Timeout")
        activeSipCall?.let { sipEngine.reject(it, 408, "Request Timeout") }
        tearDown("GSM dial timeout")
      }
    }
  }

  override fun onCallProgress(
    handle: SipCallHandle,
    state: SipCallProgressState,
    statusCode: Int,
    reason: String
  ) {
    if (activeSipCall?.callId != handle.callId) return

    when (state) {
      SipCallProgressState.EARLY -> {
        if (bridgeState == CallOrchestrator.BridgeState.SIP_CALLING) {
          setState(CallOrchestrator.BridgeState.SIP_RINGING, "SIP ringing ($statusCode)")
        }
      }

      SipCallProgressState.CONFIRMED -> {
        val snap = mediaReadiness.onCallConfirmed()
        if (bridgeState == CallOrchestrator.BridgeState.SIP_CALLING ||
          bridgeState == CallOrchestrator.BridgeState.SIP_RINGING
        ) {
          // Inbound GSM -> SIP was answered by FreeSWITCH: answer GSM leg if present.
          val gsm = activeGsmCall
          if (gsm != null && gsm.state == Call.STATE_RINGING) {
            setState(CallOrchestrator.BridgeState.GSM_ANSWERED, "SIP answered, answering GSM")
            GsmCallManager.answerCall(gsm)
          } else if (snap.isReadyForBridge) {
            setState(
              CallOrchestrator.BridgeState.BRIDGED,
              "Bridged (${snap.codecName}/${snap.clockRateHz}Hz)"
            )
          } else {
            setState(CallOrchestrator.BridgeState.BRIDGED, "SIP confirmed")
          }
        }
      }

      else -> {}
    }
  }

  override fun onCallMediaActive(
    handle: SipCallHandle,
    callConfSlot: Int,
    codecName: String,
    clockRateHz: Int
  ) {
    if (activeSipCall?.callId != handle.callId) return
    val snap = mediaReadiness.onMediaActive(callConfSlot, codecName, clockRateHz)
    emitLog("Media ready: slot=$callConfSlot codec=$codecName/${clockRateHz}Hz confirmed=${snap.callConfirmed}")
    if (snap.isReadyForBridge && bridgeState != CallOrchestrator.BridgeState.BRIDGED) {
      setState(CallOrchestrator.BridgeState.BRIDGED, "Bridged ($codecName/${clockRateHz}Hz)")
    }
  }

  override fun onCallMediaInactive(handle: SipCallHandle) {
    if (activeSipCall?.callId != handle.callId) return
    mediaReadiness.onMediaInactive()
  }

  override fun onCallEnded(info: SipCallEndInfo) {
    if (activeSipCall?.callId != info.handle.callId) return
    activeSipCall = null

    val gsm = activeGsmCall
    // Retry GSM -> SIP on transient failure (0 / 408 / 500 / 503 / 504) while GSM is still ringing.
    val isTransient = info.statusCode in TRANSIENT_SIP_CODES
    if (gsm != null &&
      gsm.state == Call.STATE_RINGING &&
      isTransient &&
      sipRetryCount < MAX_SIP_RETRIES &&
      (bridgeState == CallOrchestrator.BridgeState.SIP_CALLING ||
        bridgeState == CallOrchestrator.BridgeState.SIP_RINGING)
    ) {
      sipRetryCount++
      val attempt = sipRetryCount
      val gen = callGeneration.get()
      emitLog("SIP attempt failed (${info.statusCode} ${info.reason}); scheduling retry $attempt/$MAX_SIP_RETRIES")
      scheduleForGeneration(gen, SIP_RETRY_DELAY_MS) {
        if (activeGsmCall === gsm && gsm.state == Call.STATE_RINGING) {
          placeInboundSipLeg(gen, currentIncomingCaller)
        }
      }
      return
    }

    tearDown("SIP ended (${info.statusCode} ${info.reason})".trim())
  }

  override fun onDtmfReceived(event: SipDtmfEvent) {
    if (activeSipCall?.callId != event.handle.callId) return
    dtmfTracker.onEvent(event)
  }

  override fun onLog(message: String) {
    emitLog(message)
  }

  override fun onFatalError(message: String) {
    listener?.onError(message)
  }

  // ── GsmCallManager.Listener ─────────────────────────────────────────

  override fun onIncomingGsmCall(call: Call, number: String) {
    if (bridgeState != CallOrchestrator.BridgeState.IDLE) {
      emitLog("Rejecting second incoming GSM call from $number (state=$bridgeState)")
      GsmCallManager.rejectCall(call)
      return
    }
    val gen = callGeneration.incrementAndGet()
    activeGsmCall = call
    sipRetryCount = 0
    currentIncomingCaller = number
    mediaReadiness.reset()
    dtmfTracker.reset()
    setState(CallOrchestrator.BridgeState.GSM_RINGING, "GSM call from $number")

    placeInboundSipLeg(gen, number)

    scheduleForGeneration(gen, SIP_ANSWER_TIMEOUT_MS) {
      if (bridgeState == CallOrchestrator.BridgeState.SIP_CALLING ||
        bridgeState == CallOrchestrator.BridgeState.SIP_RINGING
      ) {
        tearDown("SIP answer timeout (70s)")
      }
    }
  }

  override fun onGsmCallActive(call: Call) {
    if (activeGsmCall != null && activeGsmCall !== call) return
    activeGsmCall = call
    val snap = mediaReadiness.onGsmActive()

    val sip = activeSipCall ?: return
    if (bridgeState == CallOrchestrator.BridgeState.GSM_DIALING) {
      // Outbound SIP -> GSM answered on GSM side -> answer SIP with 200 OK.
      sipEngine.answer(sip)
      setState(
        CallOrchestrator.BridgeState.BRIDGED,
        if (snap.mediaActive) "Bridged (${snap.codecName}/${snap.clockRateHz}Hz)" else "GSM active"
      )
    } else if (bridgeState == CallOrchestrator.BridgeState.GSM_ANSWERED) {
      setState(
        CallOrchestrator.BridgeState.BRIDGED,
        if (snap.mediaActive) "Bridged (${snap.codecName}/${snap.clockRateHz}Hz)" else "Bridged"
      )
    }
  }

  override fun onGsmCallStateChanged(call: Call, state: Int) {
    if (activeGsmCall == null &&
      (bridgeState == CallOrchestrator.BridgeState.GSM_DIALING)
    ) {
      activeGsmCall = call
    }
    if (state == Call.STATE_DISCONNECTED) {
      onGsmCallEnded(call)
    }
  }

  override fun onGsmCallEnded(call: Call) {
    if (activeGsmCall !== call && activeGsmCall != null) return
    activeGsmCall = null
    val sip = activeSipCall
    if (sip != null && bridgeState == CallOrchestrator.BridgeState.GSM_DIALING) {
      val (code, reason) = mapDisconnectCauseToSip(GsmCallManager.lastDisconnectCause)
      emitLog("GSM call ended before answer (cause=${GsmCallManager.lastDisconnectCause?.code}) -> SIP $code $reason")
      sipEngine.reject(sip, code, reason)
      activeSipCall = null
    }
    tearDown("GSM call ended")
  }

  // ── Internals ───────────────────────────────────────────────────────

  private fun placeInboundSipLeg(gen: Long, callerNumber: String?) {
    val target = resolveOwnSimNumber().ifBlank { sipEngine.username }
    setState(CallOrchestrator.BridgeState.SIP_CALLING, "Calling SIP $target")
    val handle = sipEngine.makeCall(targetNumber = target, callerNumber = callerNumber, generation = gen)
    if (handle == null) {
      tearDown("Failed to place SIP INVITE to $target")
      return
    }
    activeSipCall = handle
  }

  @SuppressLint("MissingPermission")
  private fun resolveOwnSimNumber(): String {
    val prefs = context.getSharedPreferences("gateway", Context.MODE_PRIVATE)
    val configured = prefs.getString("own_number", "")?.trim().orEmpty()
    if (configured.isNotEmpty()) return configured
    return try {
      val sm = context.getSystemService(SubscriptionManager::class.java)
      val fromSub = sm?.activeSubscriptionInfoList?.firstOrNull()?.number?.trim().orEmpty()
      if (fromSub.isNotEmpty()) {
        fromSub
      } else {
        val tm = context.getSystemService(TelephonyManager::class.java)
        tm?.line1Number?.trim().orEmpty()
      }
    } catch (_: Exception) {
      ""
    }
  }

  private fun mapDisconnectCauseToSip(cause: DisconnectCause?): Pair<Int, String> {
    return when (cause?.code) {
      DisconnectCause.BUSY -> 486 to "Busy Here"
      DisconnectCause.REJECTED -> 603 to "Decline"
      DisconnectCause.MISSED -> 480 to "Temporarily Unavailable"
      DisconnectCause.ERROR -> 503 to "Service Unavailable"
      else -> 480 to "Temporarily Unavailable"
    }
  }

  private fun tearDown(reason: String) {
    if (bridgeState == CallOrchestrator.BridgeState.IDLE &&
      activeSipCall == null &&
      activeGsmCall == null
    ) {
      return
    }
    callGeneration.incrementAndGet()
    setState(CallOrchestrator.BridgeState.TEARING_DOWN, reason)

    dtmfTracker.flush()
    GsmCallManager.dtmfRelay.cancel()
    mediaReadiness.reset()

    val sip = activeSipCall
    activeSipCall = null
    if (sip != null) {
      sipEngine.hangup(sip)
    }

    val gsm = activeGsmCall
    activeGsmCall = null
    if (gsm != null) {
      try {
        if (gsm.state == Call.STATE_RINGING) {
          GsmCallManager.rejectCall(gsm)
        } else {
          GsmCallManager.hangupCall(gsm)
        }
      } catch (e: Exception) {
        Log.w(TAG, "GSM hangup warning: ${e.message}")
      }
    }

    currentIncomingCaller = null
    sipRetryCount = 0
    setState(CallOrchestrator.BridgeState.IDLE, reason)
  }

  private fun setState(state: CallOrchestrator.BridgeState, info: String) {
    bridgeState = state
    listener?.onStateChanged(state, info)
  }

  private fun scheduleForGeneration(gen: Long, delayMs: Long, action: () -> Unit) {
    timers.schedule({
      if (callGeneration.get() != gen) return@schedule
      try {
        action()
      } catch (e: Exception) {
        Log.w(TAG, "Scheduled bridge timer failed: ${e.message}")
      }
    }, delayMs, TimeUnit.MILLISECONDS)
  }

  private fun emitLog(msg: String) {
    Log.i(TAG, msg)
    logListener?.invoke(msg)
  }

  companion object {
    private const val TAG = "PjCallOrchestrator"
    private const val MAX_SIP_RETRIES = 2
    private const val SIP_RETRY_DELAY_MS = 1_500L
    private const val GSM_DIAL_TIMEOUT_MS = 45_000L
    private const val SIP_ANSWER_TIMEOUT_MS = 70_000L
    private val TRANSIENT_SIP_CODES = setOf(0, 408, 500, 503, 504)
  }
}
