package com.callagent.gateway.pjsip

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.telecom.Call
import android.telecom.DisconnectCause
import android.telephony.PhoneNumberUtils
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import com.callagent.gateway.gsm.GsmCallManager
import com.callagent.gateway.sip.engine.BridgeListener
import com.callagent.gateway.sip.engine.BridgeState
import com.callagent.gateway.sip.engine.CallMediaReadinessTracker
import com.callagent.gateway.sip.engine.DtmfTimestampTracker
import com.callagent.gateway.sip.engine.SipCallEndInfo
import com.callagent.gateway.sip.engine.SipCallHandle
import com.callagent.gateway.sip.engine.SipCallProgressState
import com.callagent.gateway.sip.engine.SipDtmfEvent
import com.callagent.gateway.sip.engine.SipEngine
import com.callagent.gateway.sip.engine.SipIncomingInvite
import com.callagent.gateway.sip.engine.SipRegistrationState
import java.util.concurrent.ScheduledThreadPoolExecutor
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
  var bridgeState: BridgeState = BridgeState.IDLE
    private set

  @Volatile
  var listener: BridgeListener? = null

  @Volatile
  var logListener: ((String) -> Unit)? = null

  @Volatile
  var isMonitoring: Boolean = false
    private set

  private val events = ScheduledThreadPoolExecutor(1) { r ->
    Thread(r, "pj-bridge").apply { isDaemon = true }
  }.apply {
    setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
  }

  private fun dispatch(action: () -> Unit) {
    synchronized(events) {
      if (!events.isShutdown) events.execute(action)
    }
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
    sipEngine.listener = null
    if (GsmCallManager.listener === this) {
      GsmCallManager.listener = null
    }
    val cleanup = synchronized(events) {
      if (events.isShutdown) return
      events.submit { tearDown("Orchestrator stopped") }.also { events.shutdown() }
    }
    try {
      cleanup.get(STOP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    } catch (e: Exception) {
      Log.w(TAG, "PjCallOrchestrator stop timed out or interrupted: ${e.message}")
      events.shutdownNow()
    }
  }

  fun initiateDiallerCall(number: String) = dispatch {
    // MMI/USSD is not a voice call — never send to TelecomManager.placeCall().
    if (GsmCallManager.isMmiCode(number)) {
      emitLog("MMI code $number — sending as USSD, not bridging")
      GsmCallManager.sendMmi(context, number) { result ->
        emitLog("MMI result: $result")
        listener?.onStateChanged(bridgeState, "MMI: $result")
      }
      return@dispatch
    }
    if (bridgeState != BridgeState.IDLE) {
      emitLog("Dialler call ignored — gateway busy ($bridgeState)")
      return@dispatch
    }
    val gen = callGeneration.incrementAndGet()
    mediaReadiness.reset()
    dtmfTracker.reset()
    setState(BridgeState.GSM_DIALING, "Dialing $number")
    val ok = GsmCallManager.makeCall(context, number, outboundCid = null, headless = false)
    if (!ok) {
      tearDown("Failed to place GSM call to $number")
    } else {
      scheduleForGeneration(gen, GSM_DIAL_TIMEOUT_MS) {
        if (bridgeState == BridgeState.GSM_DIALING) {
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

  override fun onRegistrationChanged(state: SipRegistrationState) = dispatch {
    val info = if (state.registered) {
      "SIP registered"
    } else {
      "SIP offline (${state.statusCode} ${state.reason})".trim()
    }
    listener?.onStateChanged(bridgeState, info)
  }

  override fun onIncomingCall(invite: SipIncomingInvite) = dispatch {
    // Single-call policy: if already in a call, reply 486 Busy Here.
    if (bridgeState != BridgeState.IDLE || activeSipCall != null) {
      emitLog("Rejecting incoming SIP call ${invite.handle.callId} with 486 Busy Here (state=$bridgeState)")
      sipEngine.reject(invite.handle, 486, "Busy Here")
      return@dispatch
    }

    val destination = invite.destinationNumber
    if (destination.isNullOrBlank()) {
      emitLog("Rejecting incoming SIP call ${invite.handle.callId} with 484 Address Incomplete (no destination)")
      sipEngine.reject(invite.handle, 484, "Address Incomplete")
      return@dispatch
    }
    if (GsmCallManager.isMmiCode(destination)) {
      emitLog("Rejecting incoming SIP call ${invite.handle.callId} with 403 Forbidden (MMI/USSD destination)")
      sipEngine.reject(invite.handle, 403, "Forbidden")
      return@dispatch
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
      setState(BridgeState.SIP_RINGING, "Stage 1 SIP-only ($destination)")
      sipEngine.answer(invite.handle)
      return@dispatch
    }

    setState(BridgeState.GSM_DIALING, "Dialing $destination")
    val dialed = GsmCallManager.makeCall(
      context = context,
      destination = destination,
      outboundCid = invite.outboundCallerId,
      headless = true
    )
    if (!dialed) {
      emitLog("GSM dial failed for $destination -> replying 503 Service Unavailable")
      sipEngine.reject(invite.handle, 503, "Service Unavailable")
      activeSipCall = null
      tearDown("GSM dial refused")
      return@dispatch
    }

    scheduleForGeneration(gen, GSM_DIAL_TIMEOUT_MS) {
      if (bridgeState == BridgeState.GSM_DIALING) {
        emitLog("GSM dial timeout (45s) -> replying 408 Request Timeout")
        activeSipCall?.let { sipEngine.reject(it, 408, "Request Timeout") }
        activeSipCall = null
        tearDown("GSM dial timeout")
      }
    }
  }

  override fun onCallProgress(
    handle: SipCallHandle,
    state: SipCallProgressState,
    statusCode: Int,
    reason: String
  ) = dispatch {
    if (activeSipCall != handle) return@dispatch

    when (state) {
      SipCallProgressState.EARLY -> {
        if (bridgeState == BridgeState.SIP_CALLING) {
          setState(BridgeState.SIP_RINGING, "SIP ringing ($statusCode)")
        }
      }

      SipCallProgressState.CONFIRMED -> {
        val snap = mediaReadiness.onCallConfirmed()
        if (bridgeState == BridgeState.SIP_CALLING ||
          bridgeState == BridgeState.SIP_RINGING
        ) {
          // Inbound GSM -> SIP was answered by FreeSWITCH: answer GSM leg if present.
          val gsm = activeGsmCall
          if (gsm != null && gsm.state == Call.STATE_RINGING) {
            setState(BridgeState.GSM_ANSWERED, "SIP answered, answering GSM")
            GsmCallManager.answerCall(gsm)
          }
        }
        updateBridgeReadiness(snap)
      }

      else -> {}
    }
  }

  override fun onCallMediaActive(
    handle: SipCallHandle,
    callConfSlot: Int,
    codecName: String,
    clockRateHz: Int
  ) = dispatch {
    if (activeSipCall != handle) return@dispatch
    val snap = mediaReadiness.onMediaActive(callConfSlot, codecName, clockRateHz)
    emitLog("Media ready: slot=$callConfSlot codec=$codecName/${clockRateHz}Hz confirmed=${snap.callConfirmed}")
    updateBridgeReadiness(snap)
  }

  private fun updateBridgeReadiness(snap: CallMediaReadinessTracker.Snapshot) {
    val ready = if (activeGsmCall == null && bridgeState == BridgeState.SIP_RINGING) {
      snap.isReadyForBridge // Stage 1 SIP-only call
    } else {
      snap.isReadyForFullGsmBridge
    }
    if (ready && bridgeState != BridgeState.BRIDGED) {
      setState(BridgeState.BRIDGED, "Bridged (${snap.codecName}/${snap.clockRateHz}Hz)")
    }
  }

  override fun onCallMediaInactive(handle: SipCallHandle) = dispatch {
    if (activeSipCall != handle) return@dispatch
    mediaReadiness.onMediaInactive()
  }

  override fun onCallEnded(info: SipCallEndInfo) = dispatch {
    if (activeSipCall != info.handle) return@dispatch
    activeSipCall = null

    val gsm = activeGsmCall
    // Retry GSM -> SIP on transient failure (0 / 408 / 500 / 503 / 504) while GSM is still ringing.
    val isTransient = info.statusCode in TRANSIENT_SIP_CODES
    if (gsm != null &&
      gsm.state == Call.STATE_RINGING &&
      isTransient &&
      sipRetryCount < MAX_SIP_RETRIES &&
      (bridgeState == BridgeState.SIP_CALLING ||
        bridgeState == BridgeState.SIP_RINGING)
    ) {
      sipRetryCount++
      val attempt = sipRetryCount
      val gen = callGeneration.get()
      emitLog("SIP attempt failed (${info.statusCode} ${info.reason}); scheduling retry $attempt/$MAX_SIP_RETRIES")
      scheduleForGeneration(gen, SIP_RETRY_DELAY_MS) {
        if (activeGsmCall === gsm && gsm.state == Call.STATE_RINGING) {
          placeInboundSipLeg(currentIncomingCaller, gsm)
        }
      }
      return@dispatch
    }

    tearDown("SIP ended (${info.statusCode} ${info.reason})".trim())
  }

  override fun onDtmfReceived(event: SipDtmfEvent) = dispatch {
    if (activeSipCall != event.handle) return@dispatch
    dtmfTracker.onEvent(event)
  }

  override fun onLog(message: String) {
    emitLog(message)
  }

  override fun onFatalError(message: String) {
    listener?.onError(message)
  }

  // ── GsmCallManager.Listener ─────────────────────────────────────────

  override fun onIncomingGsmCall(call: Call, number: String) = dispatch {
    if (activeGsmCall === call) return@dispatch
    if (bridgeState != BridgeState.IDLE) {
      emitLog("Rejecting second incoming GSM call from $number (state=$bridgeState)")
      GsmCallManager.rejectCall(call)
      return@dispatch
    }
    val gen = callGeneration.incrementAndGet()
    activeGsmCall = call
    sipRetryCount = 0
    currentIncomingCaller = GsmCallManager.callerOf(call).first
    mediaReadiness.reset()
    dtmfTracker.reset()
    setState(BridgeState.GSM_RINGING, "GSM call from $number")

    placeInboundSipLeg(currentIncomingCaller, call)
    scheduleSipAnswerTimeout(gen)
  }

  override fun onGsmCallActive(call: Call) = dispatch {
    if (activeGsmCall == null && bridgeState != BridgeState.GSM_DIALING) return@dispatch
    if (activeGsmCall != null && activeGsmCall !== call) return@dispatch
    activeGsmCall = call
    val snap = mediaReadiness.onGsmActive()

    if (bridgeState == BridgeState.GSM_DIALING) {
      val sip = activeSipCall
      val gen = callGeneration.get()
      setState(BridgeState.GSM_ANSWERED, "GSM active")
      if (sip == null) {
        // The local dialler originated the GSM leg.
        placeInboundSipLeg(GsmCallManager.callerOf(call).first, call)
        scheduleSipAnswerTimeout(gen)
      } else {
        sipEngine.answer(sip)
      }
    }
    updateBridgeReadiness(snap)
  }

  override fun onGsmCallStateChanged(call: Call, state: Int) = dispatch {
    if (activeGsmCall == null &&
      bridgeState == BridgeState.GSM_DIALING &&
      (state == Call.STATE_DIALING || state == Call.STATE_CONNECTING || state == Call.STATE_SELECT_PHONE_ACCOUNT)
    ) {
      activeGsmCall = call
    }
  }

  override fun onGsmCallEnded(call: Call) = dispatch {
    val matchesPendingDial = activeGsmCall == null && bridgeState == BridgeState.GSM_DIALING
    if (activeGsmCall !== call && !matchesPendingDial) return@dispatch
    activeGsmCall = null
    val sip = activeSipCall
    if (sip != null && bridgeState == BridgeState.GSM_DIALING) {
      val (code, reason) = mapDisconnectCauseToSip(GsmCallManager.lastDisconnectCause)
      emitLog("GSM call ended before answer (cause=${GsmCallManager.lastDisconnectCause?.code}) -> SIP $code $reason")
      sipEngine.reject(sip, code, reason)
      activeSipCall = null
    }
    tearDown("GSM call ended")
  }

  // ── Internals ───────────────────────────────────────────────────────

  private fun scheduleSipAnswerTimeout(gen: Long) {
    scheduleForGeneration(gen, SIP_ANSWER_TIMEOUT_MS) {
      if (bridgeState == BridgeState.SIP_CALLING ||
        bridgeState == BridgeState.SIP_RINGING
      ) {
        tearDown("SIP answer timeout (70s)")
      }
    }
  }

  private fun placeInboundSipLeg(callerNumber: String?, gsmCall: Call?) {
    val target = resolveOwnSimNumber(gsmCall).ifBlank { sipEngine.username }
    setState(BridgeState.SIP_CALLING, "Calling SIP $target")
    val handle = sipEngine.makeCall(targetNumber = target, callerNumber = callerNumber)
    if (handle == null) {
      tearDown("Failed to place SIP INVITE to $target")
      return
    }
    activeSipCall = handle
  }

  @SuppressLint("MissingPermission")
  internal fun resolveOwnSimNumber(gsmCall: Call? = null): String {
    val prefs = context.getSharedPreferences("gateway", Context.MODE_PRIVATE)
    val subscription = gsmCall?.details?.accountHandle?.let { account ->
      try {
        val subId = GsmCallManager.subscriptionIdOf(context, account)
        if (subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
          val info = context.getSystemService(SubscriptionManager::class.java)
            ?.getActiveSubscriptionInfo(subId)
          if (info != null && info.simSlotIndex >= 0) {
            subId to info.simSlotIndex
          } else {
            null
          }
        } else {
          null
        }
      } catch (e: Exception) {
        Log.w(TAG, "Could not resolve incoming call SIM: ${e.message}")
        null
      }
    }

    if (subscription != null) {
      val (subId, slot) = subscription
      val configuredSlot = prefs.getString("own_number_slot_$slot", "")?.trim().orEmpty()
      if (configuredSlot.isNotEmpty()) {
        return toInternational(configuredSlot, subId)
      }
      simNumber(subId)?.let { return toInternational(it, subId) }
    }

    val configured = prefs.getString("own_number", "")?.trim().orEmpty()
    if (configured.isNotEmpty()) return toInternational(configured)

    simNumber(SubscriptionManager.getDefaultSubscriptionId())?.let {
      return toInternational(it)
    }
    return try {
      val sm = context.getSystemService(SubscriptionManager::class.java)
      val fromSub = sm?.activeSubscriptionInfoList?.firstOrNull()?.number?.trim().orEmpty()
      if (fromSub.isNotEmpty()) {
        toInternational(fromSub)
      } else {
        val tm = context.getSystemService(TelephonyManager::class.java)
        tm?.line1Number?.trim().orEmpty().let { if (it.isNotEmpty()) toInternational(it) else "" }
      }
    } catch (_: Exception) {
      ""
    }
  }

  private fun toInternational(number: String, subId: Int? = null): String {
    val trimmed = number.trim().filterNot { it == ' ' || it == '-' || it == '/' }
    if (trimmed.startsWith("+")) return trimmed
    if (trimmed.startsWith("00")) return "+" + trimmed.substring(2)
    val digits = trimmed.filter { it in '0'..'9' }
    if (digits.length == 11 && digits.startsWith("1")) return "+$digits"
    val iso = try {
      val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
      (if (subId != null && tm != null) tm.createForSubscriptionId(subId) else tm)
        ?.simCountryIso?.uppercase()?.ifEmpty { null }
    } catch (_: Exception) {
      null
    }
    if (iso != null) {
      PhoneNumberUtils.formatNumberToE164(trimmed, iso)?.let { return it }
      if (iso == "US" && digits.length == 10) return "+1$digits"
    }
    return trimmed
  }

  @SuppressLint("MissingPermission")
  private fun simNumber(subId: Int): String? = try {
    if (subId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
      null
    } else {
      val number = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        context.getSystemService(SubscriptionManager::class.java)?.getPhoneNumber(subId)
      } else {
        @Suppress("DEPRECATION")
        (context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager)
          ?.createForSubscriptionId(subId)?.line1Number
      }
      number?.trim()?.ifEmpty { null }
    }
  } catch (_: Exception) {
    null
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
    if (bridgeState == BridgeState.IDLE &&
      activeSipCall == null &&
      activeGsmCall == null
    ) {
      return
    }
    callGeneration.incrementAndGet()
    setState(BridgeState.TEARING_DOWN, reason)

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
    setState(BridgeState.IDLE, reason)
  }

  private fun setState(state: BridgeState, info: String) {
    bridgeState = state
    listener?.onStateChanged(state, info)
  }

  private fun scheduleForGeneration(gen: Long, delayMs: Long, action: () -> Unit): Unit = synchronized(events) {
    if (events.isShutdown) return
    events.schedule({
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
    private const val STOP_TIMEOUT_MS = 3_000L
    private val TRANSIENT_SIP_CODES = setOf(0, 408, 500, 503, 504)
  }
}
