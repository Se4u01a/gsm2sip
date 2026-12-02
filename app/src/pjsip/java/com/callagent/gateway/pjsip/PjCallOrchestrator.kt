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
import com.callagent.gateway.RootShell
import com.callagent.gateway.gsm.GsmCallManager
import com.callagent.gateway.service.GatewayLog
import com.callagent.gateway.pjsip.audio.AudioHalDrainParser
import com.callagent.gateway.pjsip.audio.GsmAudioEngine
import com.callagent.gateway.pjsip.audio.GsmAudioSession
import com.callagent.gateway.pjsip.audio.PjSipAudioFramePipe
import com.callagent.gateway.sip.engine.BridgeListener
import com.callagent.gateway.sip.engine.BridgeState
import com.callagent.gateway.sip.engine.CallMediaReadinessTracker
import com.callagent.gateway.sip.engine.DtmfTimestampTracker
import com.callagent.gateway.sip.engine.GsmDisconnectKind
import com.callagent.gateway.sip.engine.GsmDisconnectSipMapper
import com.callagent.gateway.sip.engine.RtpInactivityMonitor
import com.callagent.gateway.sip.engine.SipCallEndInfo
import com.callagent.gateway.sip.engine.SipCallHandle
import com.callagent.gateway.sip.engine.SipCallProgressState
import com.callagent.gateway.sip.engine.SipDtmfEvent
import com.callagent.gateway.sip.engine.SipEngine
import com.callagent.gateway.sip.engine.SipIncomingInvite
import com.callagent.gateway.sip.engine.SipRegistrationState
import com.callagent.gateway.sip.engine.Stage1AudioMode
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Call orchestrator for PJSIP 2.18 (Stage 2–3 GSM <-> SIP audio bridge).
 *
 * Responsibilities:
 *  - Signaling state machine, single-call arbitration, 30 s no-provisional / 70 s answer
 *    timeouts with transient retries (GSM -> SIP), 45 s GSM dial timeout (SIP -> GSM),
 *    RFC 3261 disconnect-cause mapping ([GsmDisconnectSipMapper]), GSM `STATE_DISCONNECTING`
 *    immediate teardown + 250 ms GSM state watchdog, and DTMF RFC 4733 -> Telecom relay.
 *  - Starting and stopping [GsmAudioSession] (production [GsmAudioEngine]) when a call reaches
 *    [BridgeState.BRIDGED] in [Stage1AudioMode.GSM_BRIDGE] mode, without restarting it across
 *    hold / resume / re-INVITE / UPDATE.
 *  - Hold-aware 30 s RTP inactivity watchdog ([RtpInactivityMonitor]) that tears down dead
 *    active calls while never firing during local/remote hold or media renegotiation.
 *  - Waiting for Qualcomm AudioFlinger `AUDIO_DEVICE_OUT_TELEPHONY_TX` HAL drain after audio
 *    teardown (independent of call generation) and holding both incoming GSM and incoming SIP
 *    calls until the HAL output returns to standby.
 *  - Forwarding agent mute state and 10-second telemetry ([BridgeListener.onRtpStats]).
 */
class PjCallOrchestrator(
  private val context: Context,
  private val sipEngine: SipEngine,
  private val audioMode: Stage1AudioMode = Stage1AudioMode.GSM_BRIDGE,
  private val dumpAudioProvider: (() -> Boolean)? = null,
  initialAudioDiag: Boolean = false,
  private val ownNumberProvider: ((slot: Int?) -> String)? = null,
  private val simNumberLookup: GsmCallManager.SimNumberLookup? = null,
  private val stage1SipOnlyProvider: (() -> Boolean)? = null,
  private val audioSessionFactory: (portRateHz: Int, generation: Int, streamStatProvider: () -> String?) -> GsmAudioSession = { rate, gen, statProvider ->
    GsmAudioEngine(
      context = context,
      pipe = PjSipAudioFramePipe(sampleRateHz = rate, generation = gen),
      profile = GsmCallManager.profile,
      streamStatProvider = statProvider,
      dumpAudio = dumpAudioProvider?.invoke() ?: false,
      initialAudioDiag = initialAudioDiag
    )
  },
  private val ensureAppOps: () -> Unit = { GsmAudioEngine.ensureRecordAudioAppOps(context) },
  private val audioStopSettleDelayMsProvider: () -> Long = { GsmCallManager.profile.audioStopSettleDelayMs },
  private val audioFlingerDumpProvider: () -> String = {
    RootShell.execForOutput(AUDIO_FLINGER_DUMP_CMD, timeoutMs = AUDIO_FLINGER_DUMP_TIMEOUT_MS)
  },
  private val gsmDialer: (destination: String, outboundCid: String?, headless: Boolean) -> Boolean = { dst, cid, headless ->
    GsmCallManager.makeCall(
      context = context,
      destination = dst,
      outboundCid = cid,
      headless = headless,
      simNumberLookup = simNumberLookup
    )
  },
  private val gsmAnswerer: (Call) -> Unit = { call -> GsmCallManager.answerCall(call) },
  private val gsmRejecter: (Call) -> Unit = { call -> GsmCallManager.rejectCall(call) },
  private val gsmHanger: (Call) -> Unit = { call -> GsmCallManager.hangupCall(call) },
  private val disconnectCauseProvider: () -> DisconnectCause? = { GsmCallManager.lastDisconnectCause },
  private val dtmfBeginSink: (Char) -> Unit = { digit -> GsmCallManager.dtmfRelay.begin(digit) },
  private val dtmfEndSink: (Char) -> Unit = { digit -> GsmCallManager.dtmfRelay.end(digit) },
  private val dtmfCancelSink: () -> Unit = { GsmCallManager.dtmfRelay.cancel() },
  private val nowMsProvider: () -> Long = { System.currentTimeMillis() },
  private val halDrainPollIntervalMs: Long = HAL_DRAIN_POLL_INTERVAL_MS,
  private val audioReadyWaitTimeoutMs: Long = AUDIO_READY_WAIT_TIMEOUT_MS,
  private val sipProvisionalTimeoutMs: Long = SIP_PROVISIONAL_TIMEOUT_MS,
  private val sipAnswerTimeoutMs: Long = SIP_ANSWER_TIMEOUT_MS,
  private val sipRetryDelayMs: Long = SIP_RETRY_DELAY_MS,
  private val gsmDialTimeoutMs: Long = GSM_DIAL_TIMEOUT_MS,
  private val gsmWatchdogIntervalMs: Long = GSM_WATCHDOG_INTERVAL_MS,
  private val rtpInactivityTimeoutMs: Long = RtpInactivityMonitor.DEFAULT_TIMEOUT_MS,
  private val rtpWatchdogIntervalMs: Long = RTP_WATCHDOG_INTERVAL_MS,
  private val gsmDisconnectCauseGraceMs: Long = GSM_DISCONNECT_CAUSE_GRACE_MS
) : SipEngine.Listener, GsmCallManager.Listener {

  @Volatile
  var bridgeState: BridgeState = BridgeState.IDLE
    private set

  /** True whenever a call is active OR queued waiting on audio HAL drain. */
  val hasActiveOrPendingCall: Boolean
    get() = bridgeState != BridgeState.IDLE ||
      activeSipCall != null ||
      activeGsmCall != null ||
      pendingIncomingGsm != null ||
      pendingOutgoingSip != null ||
      pendingDialNumber != null

  @Volatile
  var listener: BridgeListener? = null

  @Volatile
  var logListener: ((String) -> Unit)? = null

  @Volatile
  var isMonitoring: Boolean = false
    private set

  @Volatile
  private var currentAgentMuted: Boolean = false

  @Volatile
  private var currentAudioDiagEnabled: Boolean = initialAudioDiag

  @Volatile
  private var audioReady: Boolean = true

  private val stopped = AtomicBoolean(false)

  private val events = ScheduledThreadPoolExecutor(1) { r ->
    Thread(r, "pj-bridge").apply { isDaemon = true }
  }.apply {
    setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
  }

  private val audioLifecycleExecutor: ExecutorService =
    Executors.newSingleThreadExecutor { r ->
      Thread(r, "pj-audio-life").apply { isDaemon = true }
    }

  private val halDrainExecutor: ExecutorService =
    Executors.newSingleThreadExecutor { r ->
      Thread(r, "pj-hal-drain").apply { isDaemon = true }
    }

  private fun dispatch(action: () -> Unit) {
    synchronized(events) {
      if (!events.isShutdown) events.execute(action)
    }
  }

  private val callGeneration = AtomicLong(0L)
  private val audioDrainGeneration = AtomicLong(0L)

  @Volatile
  private var appOpsWarmedForGen: Long = -1L
  private val mediaReadiness = CallMediaReadinessTracker()
  private val rtpMonitor = RtpInactivityMonitor(rtpInactivityTimeoutMs)
  private val dtmfTracker = DtmfTimestampTracker(
    onBegin = { digit ->
      emitLog("DTMF RFC4733 -> GSM begin=$digit")
      dtmfBeginSink(digit)
    },
    onEnd = { digit ->
      dtmfEndSink(digit)
    }
  )

  @Volatile
  private var activeSipCall: SipCallHandle? = null

  @Volatile
  private var activeGsmCall: Call? = null

  @Volatile
  private var activeAudioSession: GsmAudioSession? = null

  @Volatile
  private var activeAudioStopNotified: AtomicBoolean? = null

  @Volatile
  private var pendingIncomingGsm: Pair<Call, String>? = null

  @Volatile
  private var pendingOutgoingSip: SipIncomingInvite? = null

  @Volatile
  private var pendingDialNumber: String? = null

  @Volatile
  private var sipRetryCount: Int = 0

  @Volatile
  private var currentIncomingCaller: String? = null

  @Volatile
  private var gsmStateWatchdog: ScheduledFuture<*>? = null

  @Volatile
  private var rtpWatchdog: ScheduledFuture<*>? = null

  private data class PendingOutgoingDial(
    val destination: String,
    val placedAtMs: Long
  )

  private var activePendingDial: PendingOutgoingDial? = null
  private val canceledPendingDials = ArrayDeque<PendingOutgoingDial>()
  private val orphanedGsmCalls: MutableSet<Call> = Collections.newSetFromMap(IdentityHashMap())
  private var disconnectingGraceScheduled: Boolean = false

  fun start() {
    stopped.set(false)
    sipEngine.listener = this
    GsmCallManager.listener = this
    Log.i(TAG, "PjCallOrchestrator started (audioMode=$audioMode)")
  }

  fun stop() {
    stopped.set(true)
    audioDrainGeneration.incrementAndGet()
    sipEngine.listener = null
    if (GsmCallManager.listener === this) {
      GsmCallManager.listener = null
    }
    halDrainExecutor.shutdownNow()
    val cleanup = synchronized(events) {
      if (events.isShutdown) {
        audioLifecycleExecutor.shutdownNow()
        return
      }
      events.submit { tearDown("Orchestrator stopped") }.also { events.shutdown() }
    }
    try {
      cleanup.get(STOP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    } catch (e: Exception) {
      Log.w(TAG, "PjCallOrchestrator stop timed out or interrupted: ${e.message}")
      events.shutdownNow()
    } finally {
      audioLifecycleExecutor.shutdownNow()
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
    if (bridgeState != BridgeState.IDLE ||
      pendingIncomingGsm != null ||
      pendingOutgoingSip != null ||
      pendingDialNumber != null
    ) {
      emitLog("Dialler call ignored — gateway busy ($bridgeState)")
      return@dispatch
    }
    if (!audioReady) {
      pendingDialNumber = number
      emitLog("Delaying dialler call to $number until audio HAL drains")
      scheduleUnconditional(audioReadyWaitTimeoutMs) {
        if (pendingDialNumber == number) {
          pendingDialNumber = null
          emitLog("Dialler call to $number cancelled — audio HAL drain wait timed out")
          if (bridgeState == BridgeState.IDLE) {
            listener?.onStateChanged(BridgeState.IDLE, "Pending dialler call timed out")
          }
        }
      }
      return@dispatch
    }
    startDiallerCall(number)
  }

  fun setAgentMuted(muted: Boolean) {
    currentAgentMuted = muted
    activeAudioSession?.agentMuted = muted
    emitLog("Agent muted=$muted")
  }

  fun setMonitorEnabled(enabled: Boolean) {
    isMonitoring = enabled
    emitLog("Monitor enabled=$enabled")
  }

  fun setAudioDiagEnabled(enabled: Boolean) {
    currentAudioDiagEnabled = enabled
    activeAudioSession?.audioDiagEnabled = enabled
    emitLog("Audio diag enabled=$enabled")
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
    // Single-call policy: if already in a call or waiting on a pending call, reply 486 Busy Here.
    if (bridgeState != BridgeState.IDLE ||
      activeSipCall != null ||
      pendingIncomingGsm != null ||
      pendingOutgoingSip != null
    ) {
      emitLog("Rejecting incoming SIP call ${invite.handle.callId} with 486 Busy Here (state=$bridgeState)")
      sipEngine.reject(invite.handle, 486, "Busy Here")
      return@dispatch
    }

    val destination = invite.destinationNumber
    if (invite.isMmiCode || (!destination.isNullOrBlank() && GsmCallManager.isMmiCode(destination))) {
      emitLog("Rejecting incoming SIP call ${invite.handle.callId} with 403 Forbidden (MMI/USSD destination)")
      sipEngine.reject(invite.handle, 403, "Forbidden")
      return@dispatch
    }
    if (destination.isNullOrBlank()) {
      emitLog("Rejecting incoming SIP call ${invite.handle.callId} with 484 Address Incomplete (no destination)")
      sipEngine.reject(invite.handle, 484, "Address Incomplete")
      return@dispatch
    }

    cancelPendingDiallerForIncoming("incoming SIP call")

    val gen = callGeneration.incrementAndGet()
    GatewayLog.currentCallId = "sip-${invite.handle.callId}-g$gen"
    activeSipCall = invite.handle
    mediaReadiness.reset()
    rtpMonitor.reset()
    dtmfTracker.reset()
    sipEngine.sendRinging(invite.handle)

    // Diagnostic option: if `stage1_sip_only` is enabled, answer SIP directly
    // without touching GSM (for pure SIP/tone/loopback verification).
    val sipOnly = stage1SipOnlyProvider?.invoke()
      ?: context.getSharedPreferences("gateway", Context.MODE_PRIVATE)
        .getBoolean("stage1_sip_only", false)
    if (sipOnly) {
      emitLog("Stage 1 SIP-only mode: answering callId=${invite.handle.callId} (dst=$destination) directly")
      setState(BridgeState.SIP_RINGING, "Stage 1 SIP-only ($destination)")
      sipEngine.answer(invite.handle)
      return@dispatch
    }

    if (!audioReady) {
      pendingOutgoingSip = invite
      setState(BridgeState.SIP_RINGING, "Waiting for audio HAL drain ($destination)")
      emitLog("Delaying GSM dial for $destination until audio HAL drains")
      scheduleForGeneration(gen, audioReadyWaitTimeoutMs) {
        if (pendingOutgoingSip?.handle == invite.handle) {
          pendingOutgoingSip = null
          emitLog("Audio HAL drain wait timed out for $destination -> replying 503 Service Unavailable")
          sipEngine.reject(invite.handle, 503, "Service Unavailable")
          activeSipCall = null
          tearDown("Audio HAL drain wait timeout")
        }
      }
      return@dispatch
    }

    dialGsmForIncomingSip(invite, gen)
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
          val label = if (statusCode == 183) "SIP early media (183)" else "SIP ringing ($statusCode)"
          setState(BridgeState.SIP_RINGING, label)
          scheduleSipAnswerTimeout(callGeneration.get(), handle)
        }
      }

      SipCallProgressState.CONFIRMED -> {
        val snap = mediaReadiness.onCallConfirmed()
        if (bridgeState == BridgeState.SIP_CALLING ||
          bridgeState == BridgeState.SIP_RINGING
        ) {
          // Inbound GSM -> SIP was answered by FreeSWITCH: answer GSM leg if present.
          val gsm = activeGsmCall
          if (gsm != null && callStateOf(gsm) == Call.STATE_RINGING) {
            setState(BridgeState.GSM_ANSWERED, "SIP answered, answering GSM")
            gsmAnswerer(gsm)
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
    clockRateHz: Int,
    onHold: Boolean
  ) = dispatch {
    if (activeSipCall != handle) return@dispatch
    val snap = mediaReadiness.onMediaActive(callConfSlot, codecName, clockRateHz, onHold = onHold)
    if (rtpMonitor.isArmed) {
      val wasHold = rtpMonitor.isOnHold
      val resumeBaselineRx = if (wasHold && !onHold) {
        try {
          sipEngine.getCallStreamStats(handle)?.rxPackets
        } catch (_: Exception) {
          null
        }
      } else {
        null
      }
      rtpMonitor.setHold(onHold, nowMsProvider(), currentRxPackets = resumeBaselineRx)
      if (wasHold != onHold) {
        emitLog(
          if (onHold) {
            "SIP media ON HOLD (RTP timeout paused)"
          } else {
            "SIP media RESUMED (RTP timeout active)"
          }
        )
      }
    }
    emitLog(
      "Media ready: slot=$callConfSlot codec=$codecName/${clockRateHz}Hz " +
        "confirmed=${snap.callConfirmed} hold=$onHold"
    )
    updateBridgeReadiness(snap)
  }

  private fun updateBridgeReadiness(snap: CallMediaReadinessTracker.Snapshot) {
    val isSipOnly = activeGsmCall == null &&
      pendingOutgoingSip == null &&
      (bridgeState == BridgeState.SIP_RINGING || bridgeState == BridgeState.BRIDGED)
    val ready = if (isSipOnly) {
      snap.isReadyForBridge // Diagnostic SIP-only call
    } else {
      snap.isReadyForFullGsmBridge
    }
    if (ready && bridgeState != BridgeState.BRIDGED) {
      val gen = callGeneration.get()
      val sip = activeSipCall
      setState(BridgeState.BRIDGED, "Bridged (${snap.codecName}/${snap.clockRateHz}Hz)")
      if (sip != null) {
        rtpMonitor.arm(nowMsProvider(), initialOnHold = snap.mediaOnHold)
        startRtpWatchdog(gen, sip)
      }
      if (!isSipOnly && audioMode == Stage1AudioMode.GSM_BRIDGE && activeAudioSession == null) {
        if (sip != null) {
          startGsmAudioForBridgedCall(gen, sip, snap.clockRateHz)
        }
      }
    }
  }

  override fun onCallMediaInactive(handle: SipCallHandle) = dispatch {
    if (activeSipCall != handle) return@dispatch
    mediaReadiness.onMediaInactive()
    if (rtpMonitor.isArmed && !rtpMonitor.isOnHold) {
      rtpMonitor.setHold(true, nowMsProvider())
      emitLog("SIP media INACTIVE (RTP timeout paused)")
    }
  }

  override fun onCallMediaConnectFailed(handle: SipCallHandle, reason: String) = dispatch {
    if (activeSipCall != handle) return@dispatch
    val detail = "SIP media connect failed: $reason"
    emitLog("ERROR: $detail — tearing down call")
    listener?.onError(detail)
    tearDown(detail)
  }

  override fun onCallEnded(info: SipCallEndInfo) = dispatch {
    if (activeSipCall != info.handle) return@dispatch
    activeSipCall = null
    if (pendingOutgoingSip?.handle == info.handle) {
      pendingOutgoingSip = null
    }

    val isTransient = info.statusCode in TRANSIENT_SIP_CODES
    if (isTransient && tryScheduleSipRetry(callGeneration.get(), info.statusCode, info.reason)) {
      mediaReadiness.resetSipLeg()
      return@dispatch
    }

    tearDown("SIP ended (${info.statusCode} ${info.reason})".trim())
  }

  override fun onDtmfReceived(event: SipDtmfEvent) = dispatch {
    if (activeSipCall != event.handle) return@dispatch
    if (activeGsmCall == null && bridgeState != BridgeState.BRIDGED) return@dispatch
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
    if (activeGsmCall === call || pendingIncomingGsm?.first === call) return@dispatch
    if (bridgeState != BridgeState.IDLE || pendingIncomingGsm != null || pendingOutgoingSip != null) {
      emitLog("Rejecting second incoming GSM call from $number (state=$bridgeState)")
      gsmRejecter(call)
      return@dispatch
    }
    cancelPendingDiallerForIncoming("incoming GSM call")
    if (!audioReady) {
      pendingIncomingGsm = call to number
      emitLog("Delaying incoming GSM call from $number until audio HAL drains")
      scheduleUnconditional(audioReadyWaitTimeoutMs) {
        val pending = pendingIncomingGsm
        if (pending != null && pending.first === call) {
          pendingIncomingGsm = null
          emitLog("Incoming GSM call from $number rejected — audio HAL drain wait timed out")
          try {
            gsmRejecter(call)
          } catch (e: Exception) {
            Log.w(TAG, "Pending GSM reject warning: ${e.message}")
          }
          if (bridgeState == BridgeState.IDLE) {
            listener?.onStateChanged(BridgeState.IDLE, "Pending incoming GSM call timed out")
          }
        }
      }
      return@dispatch
    }
    startIncomingGsmCall(call, number)
  }

  override fun onGsmCallActive(call: Call) = dispatch {
    if (handleOrphanOutgoingGsmCallback(call, hangupIfActive = true, isTerminal = false)) {
      return@dispatch
    }
    if (activeGsmCall == null && bridgeState != BridgeState.GSM_DIALING) return@dispatch
    if (activeGsmCall != null && activeGsmCall !== call) return@dispatch
    activeGsmCall = call
    activePendingDial = null
    val gen = callGeneration.get()
    ensureGsmStateWatchdog(gen)
    val snap = mediaReadiness.onGsmActive()

    if (bridgeState == BridgeState.GSM_DIALING) {
      val sip = activeSipCall
      setState(BridgeState.GSM_ANSWERED, "GSM active")
      if (sip == null) {
        // The local dialler originated the GSM leg.
        placeInboundSipLeg(GsmCallManager.callerOf(call).first, call, gen)
      } else {
        sipEngine.answer(sip)
      }
    }
    updateBridgeReadiness(snap)
  }

  override fun onGsmCallStateChanged(call: Call, state: Int) = dispatch {
    if (state != Call.STATE_RINGING) {
      val isTerminal = state == Call.STATE_DISCONNECTED
      val hangupIfActive = state != Call.STATE_DISCONNECTED && state != Call.STATE_DISCONNECTING
      if (handleOrphanOutgoingGsmCallback(call, hangupIfActive = hangupIfActive, isTerminal = isTerminal)) {
        return@dispatch
      }
    }

    if (activeGsmCall == null &&
      bridgeState == BridgeState.GSM_DIALING &&
      (state == Call.STATE_DIALING || state == Call.STATE_CONNECTING || state == Call.STATE_SELECT_PHONE_ACCOUNT)
    ) {
      activeGsmCall = call
      activePendingDial = null
      ensureGsmStateWatchdog(callGeneration.get())
      return@dispatch
    }

    val isTracked = activeGsmCall === call || (activeGsmCall == null && bridgeState == BridgeState.GSM_DIALING)
    if (!isTracked || bridgeState == BridgeState.IDLE) return@dispatch

    when (state) {
      Call.STATE_DISCONNECTED -> {
        activePendingDial = null
        handleGsmTerminated(call, "GSM call disconnected")
      }
      Call.STATE_DISCONNECTING -> {
        if (activeGsmCall == null && bridgeState == BridgeState.GSM_DIALING) {
          activeGsmCall = call
          activePendingDial = null
        }
        handleGsmDisconnecting(call, "GSM call disconnecting")
      }
    }
  }

  override fun onGsmCallEnded(call: Call) = dispatch {
    if (pendingIncomingGsm?.first === call) {
      pendingIncomingGsm = null
      emitLog("Pending incoming GSM call ended while waiting for audio HAL drain")
      if (bridgeState == BridgeState.IDLE) {
        listener?.onStateChanged(BridgeState.IDLE, "Pending incoming GSM call ended")
      }
      return@dispatch
    }
    if (handleOrphanOutgoingGsmCallback(call, hangupIfActive = false, isTerminal = true)) {
      return@dispatch
    }
    val matchesPendingDial = activeGsmCall == null && bridgeState == BridgeState.GSM_DIALING
    if (activeGsmCall !== call && !matchesPendingDial) return@dispatch
    activePendingDial = null
    handleGsmTerminated(call, "GSM call ended")
  }

  private fun handleGsmDisconnecting(call: Call, reason: String) {
    // Before GSM answers (GSM_DIALING -> SIP reject), Telecom often fires STATE_DISCONNECTING
    // before populating DisconnectCause on STATE_DISCONNECTED. Give a short bounded grace window
    // so FreeSWITCH receives exact 486/603/404 instead of generic 480. Already-answered / bridged
    // calls still tear down immediately.
    var preResolvedCause: DisconnectCause? = null
    if (bridgeState == BridgeState.GSM_DIALING &&
      activeSipCall != null &&
      gsmDisconnectCauseGraceMs > 0L
    ) {
      val currentCause = disconnectCauseOf(call)
      if (!hasConclusiveDisconnectCause(currentCause)) {
        if (!disconnectingGraceScheduled) {
          disconnectingGraceScheduled = true
          val gen = callGeneration.get()
          emitLog(
            "GSM call disconnecting before answer without DisconnectCause — " +
              "waiting up to ${gsmDisconnectCauseGraceMs}ms for final cause"
          )
          scheduleForGeneration(gen, gsmDisconnectCauseGraceMs) {
            if (bridgeState == BridgeState.GSM_DIALING &&
              (activeGsmCall === call || activeGsmCall == null)
            ) {
              handleGsmTerminated(call, "$reason (cause grace timeout)")
            }
          }
        }
        return
      }
      preResolvedCause = currentCause
    }
    handleGsmTerminated(call, reason, preResolvedCause)
  }

  private fun handleGsmTerminated(
    call: Call,
    reason: String,
    preResolvedCause: DisconnectCause? = null
  ) {
    disconnectingGraceScheduled = false
    if (activeGsmCall === call) {
      activeGsmCall = null
    }
    val sip = activeSipCall
    if (sip != null && bridgeState == BridgeState.GSM_DIALING) {
      val cause = preResolvedCause ?: disconnectCauseOf(call)
      val mapped = mapDisconnectCauseToSip(cause)
      emitLog(
        "GSM call ended before answer (code=${cause?.code}, reason=${cause?.reason}) -> " +
          "SIP ${mapped.statusCode} ${mapped.reasonPhrase}"
      )
      sipEngine.reject(sip, mapped.statusCode, mapped.reasonPhrase)
      activeSipCall = null
    }
    tearDown(reason)
  }

  private fun disconnectCauseOf(call: Call): DisconnectCause? {
    val fromCall = try {
      call.details?.disconnectCause
    } catch (_: Exception) {
      null
    }
    if (hasConclusiveDisconnectCause(fromCall)) {
      return fromCall
    }
    return disconnectCauseProvider() ?: fromCall
  }

  private fun hasConclusiveDisconnectCause(cause: DisconnectCause?): Boolean =
    cause != null && (cause.code != DisconnectCause.UNKNOWN || !cause.reason.isNullOrBlank())

  private fun handleOrphanOutgoingGsmCallback(
    call: Call,
    hangupIfActive: Boolean,
    isTerminal: Boolean
  ): Boolean {
    if (activeGsmCall === call || pendingIncomingGsm?.first === call) {
      return false
    }
    if (orphanedGsmCalls.contains(call)) {
      if (isTerminal) {
        orphanedGsmCalls.remove(call)
      }
      return true
    }

    val nowMs = nowMsProvider()
    while (canceledPendingDials.isNotEmpty() &&
      nowMs - canceledPendingDials.first().placedAtMs > ORPHAN_DIAL_WINDOW_MS
    ) {
      canceledPendingDials.removeFirst()
    }
    if (canceledPendingDials.isEmpty()) {
      return false
    }

    val callDigits = normalizedCallDigits(call)
    val matchedIndex = if (callDigits.isNotEmpty()) {
      val idx = canceledPendingDials.indexOfFirst { dialDigitsMatch(callDigits, it.destination) }
      when {
        idx >= 0 -> idx
        // While IDLE with no active outgoing dial, absorb even carrier-rewritten late outgoing calls.
        activePendingDial == null && bridgeState == BridgeState.IDLE -> 0
        else -> -1
      }
    } else {
      // No handle digits available yet (early Telecom state or synthetic Call): FIFO matches placeCall order.
      0
    }
    if (matchedIndex < 0) {
      return false
    }

    val removed = canceledPendingDials.removeAt(matchedIndex)
    if (!isTerminal) {
      orphanedGsmCalls.add(call)
    }
    if (hangupIfActive) {
      emitLog("Hanging up orphaned outgoing GSM call to ${removed.destination} after prior SIP cancel")
      try {
        gsmHanger(call)
      } catch (e: Exception) {
        Log.w(TAG, "Orphan GSM hangup warning: ${e.message}")
      }
    } else {
      emitLog("Absorbed late callback for canceled outgoing GSM call to ${removed.destination}")
    }
    return true
  }

  private fun normalizedCallDigits(call: Call): String {
    val raw = try {
      call.details?.handle?.schemeSpecificPart
    } catch (_: Exception) {
      null
    }
    return raw.orEmpty().filter { it in '0'..'9' }
  }

  private fun dialDigitsMatch(callDigits: String, destination: String): Boolean {
    val dstDigits = destination.filter { it in '0'..'9' }
    if (callDigits.isEmpty() || dstDigits.isEmpty()) return false
    return callDigits == dstDigits ||
      (callDigits.length >= 10 && dstDigits.length >= 10 && callDigits.takeLast(10) == dstDigits.takeLast(10))
  }

  // ── Watchdogs (GSM state + hold-aware 30s RTP inactivity) ───────────

  private fun ensureGsmStateWatchdog(gen: Long) {
    if (gsmWatchdogIntervalMs <= 0L) return
    val existing = gsmStateWatchdog
    if (existing != null && !existing.isCancelled && !existing.isDone) return
    synchronized(events) {
      if (events.isShutdown) return
      gsmStateWatchdog = events.scheduleWithFixedDelay({
        if (callGeneration.get() != gen ||
          bridgeState == BridgeState.IDLE ||
          bridgeState == BridgeState.TEARING_DOWN
        ) {
          cancelGsmStateWatchdog()
          return@scheduleWithFixedDelay
        }
        val call = activeGsmCall ?: return@scheduleWithFixedDelay
        val state = try {
          callStateOf(call)
        } catch (e: Exception) {
          Log.w(TAG, "Unable to read GSM call state: ${e.message}")
          return@scheduleWithFixedDelay
        }
        if (state == Call.STATE_DISCONNECTED) {
          emitLog("GSM watchdog detected call end (state=$state)")
          handleGsmTerminated(call, "GSM call disconnected (watchdog)")
        } else if (state == Call.STATE_DISCONNECTING) {
          emitLog("GSM watchdog detected call disconnecting (state=$state)")
          handleGsmDisconnecting(call, "GSM call disconnecting (watchdog)")
        }
      }, gsmWatchdogIntervalMs, gsmWatchdogIntervalMs, TimeUnit.MILLISECONDS)
    }
  }

  private fun cancelGsmStateWatchdog() {
    gsmStateWatchdog?.cancel(false)
    gsmStateWatchdog = null
  }

  private fun startRtpWatchdog(gen: Long, handle: SipCallHandle) {
    cancelRtpWatchdog()
    if (rtpWatchdogIntervalMs <= 0L) return
    synchronized(events) {
      if (events.isShutdown) return
      rtpWatchdog = events.scheduleWithFixedDelay({
        if (callGeneration.get() != gen ||
          bridgeState != BridgeState.BRIDGED ||
          activeSipCall != handle
        ) {
          cancelRtpWatchdog()
          return@scheduleWithFixedDelay
        }
        val nowMs = nowMsProvider()
        if (rtpMonitor.isOnHold) {
          val holdRx = if (mediaReadiness.snapshot().mediaActive) {
            try {
              sipEngine.getCallStreamStats(handle)?.rxPackets
            } catch (e: Exception) {
              Log.w(TAG, "RTP watchdog hold getCallStreamStats failed: ${e.message}")
              null
            }
          } else {
            null
          }
          rtpMonitor.evaluate(holdRx, nowMs)
          return@scheduleWithFixedDelay
        }
        val stats = try {
          sipEngine.getCallStreamStats(handle)
        } catch (e: Exception) {
          Log.w(TAG, "RTP watchdog getCallStreamStats failed: ${e.message}")
          null
        }
        if (rtpMonitor.evaluate(stats?.rxPackets, nowMs)) {
          val sec = rtpInactivityTimeoutMs / 1000L
          emitLog("RTP inactivity timeout (${sec}s without incoming RTP) -> tearing down call")
          tearDown("RTP inactivity timeout (${sec}s)")
        }
      }, rtpWatchdogIntervalMs, rtpWatchdogIntervalMs, TimeUnit.MILLISECONDS)
    }
  }

  private fun cancelRtpWatchdog() {
    rtpWatchdog?.cancel(false)
    rtpWatchdog = null
  }

  // ── GSM audio lifecycle & Qualcomm HAL drain ────────────────────────

  private fun preWarmAudioAppOps(gen: Long) {
    if (audioMode != Stage1AudioMode.GSM_BRIDGE) return
    try {
      audioLifecycleExecutor.execute {
        if (stopped.get() || callGeneration.get() != gen || appOpsWarmedForGen == gen) {
          return@execute
        }
        try {
          ensureAppOps()
          appOpsWarmedForGen = gen
        } catch (e: Exception) {
          Log.w(TAG, "preWarmAudioAppOps warning: ${e.message}")
        }
      }
    } catch (_: RejectedExecutionException) {
      // Orchestrator shutting down.
    }
  }

  private fun startGsmAudioForBridgedCall(gen: Long, sipHandle: SipCallHandle, portRateHz: Int) {
    val normalizedRate = if (portRateHz == 8000) 8000 else 16000
    val drainGen = audioDrainGeneration.incrementAndGet()
    audioReady = false

    val session = audioSessionFactory(normalizedRate, sipHandle.generation.toInt()) {
      sipEngine.getCallStreamStatSummary(sipHandle)
    }
    val stopNotified = AtomicBoolean(false)
    val startFinished = AtomicBoolean(false)
    val startSucceeded = AtomicBoolean(false)
    val lastAudioError = AtomicReference<String?>(null)
    session.agentMuted = currentAgentMuted
    session.audioDiagEnabled = currentAudioDiagEnabled
    session.listener = object : GsmAudioEngine.Listener {
      override fun onAudioStarted() {
        dispatch {
          emitLog("GSM audio active (${normalizedRate}Hz, sipGen=${sipHandle.generation})")
        }
      }

      override fun onAudioStats(stats: String) {
        listener?.onRtpStats(stats)
      }

      override fun onAudioError(error: String) {
        lastAudioError.set(error)
        dispatch {
          if (stopped.get() || callGeneration.get() != gen || activeAudioSession !== session) {
            return@dispatch
          }
          if (!startFinished.get()) {
            // Error occurred while session.start() is still running; post-start completion
            // handles teardown cleanly once start() returns (whether true or false).
            emitLog("WARN: GSM audio error during start: $error")
            return@dispatch
          }
          if (!startSucceeded.get()) return@dispatch
          val detail = "GSM audio error: $error"
          emitLog("ERROR: $detail — tearing down bridged call")
          listener?.onError(detail)
          tearDown(detail)
        }
      }

      override fun onAudioStopped() {
        if (stopNotified.compareAndSet(false, true)) {
          onAudioSessionStopped(drainGen)
        }
      }
    }
    activeAudioSession = session
    activeAudioStopNotified = stopNotified

    try {
      audioLifecycleExecutor.execute {
        if (stopped.get() || callGeneration.get() != gen) {
          session.stop()
          return@execute
        }
        if (appOpsWarmedForGen != gen) {
          try {
            ensureAppOps()
            appOpsWarmedForGen = gen
          } catch (e: Exception) {
            Log.w(TAG, "ensureAppOps warning: ${e.message}")
          }
        }
        if (stopped.get() || callGeneration.get() != gen) {
          session.stop()
          return@execute
        }
        session.agentMuted = currentAgentMuted
        session.audioDiagEnabled = currentAudioDiagEnabled
        var startExceptionMessage: String? = null
        val started = try {
          session.start()
        } catch (e: Exception) {
          Log.e(TAG, "GsmAudioSession.start() threw: ${e.message}", e)
          startExceptionMessage = e.message ?: e.javaClass.simpleName
          false
        }
        startSucceeded.set(started)
        startFinished.set(true)
        val errorDuringStart = lastAudioError.get()
        val failedAfterAsyncWorkerError = started && !errorDuringStart.isNullOrBlank()
        if (!started || failedAfterAsyncWorkerError || stopped.get() || callGeneration.get() != gen) {
          try {
            session.stop()
          } catch (e: Exception) {
            Log.w(TAG, "GsmAudioSession.stop() warning after failed start: ${e.message}")
          }
        }
        if ((!started || failedAfterAsyncWorkerError) && !stopped.get() && callGeneration.get() == gen) {
          val reasonDetail = startExceptionMessage ?: errorDuringStart
          val detail = if (!started) {
            if (!reasonDetail.isNullOrBlank()) {
              "GSM audio start failed ($reasonDetail)"
            } else {
              "GSM audio start failed"
            }
          } else {
            "GSM audio error: $errorDuringStart"
          }
          dispatch {
            if (!stopped.get() && callGeneration.get() == gen && activeAudioSession === session) {
              emitLog("ERROR: $detail — tearing down bridged call")
              listener?.onError(detail)
              tearDown(detail)
            }
          }
        }
      }
    } catch (_: RejectedExecutionException) {
      try {
        session.stop()
      } catch (_: Exception) {
      }
      if (!stopped.get()) {
        dispatch {
          if (!stopped.get() && callGeneration.get() == gen && activeAudioSession === session) {
            val detail = "GSM audio start rejected"
            emitLog("ERROR: $detail — tearing down bridged call")
            listener?.onError(detail)
            tearDown(detail)
          }
        }
      }
    }
  }

  private fun onAudioSessionStopped(drainGen: Long) {
    if (stopped.get() || audioDrainGeneration.get() != drainGen) return
    val maxWaitMs = audioStopSettleDelayMsProvider()
    if (maxWaitMs <= 0L) {
      dispatch { markAudioReady(drainGen) }
      return
    }
    try {
      halDrainExecutor.execute {
        val startNs = System.nanoTime()
        val deadlineNs = startNs + maxWaitMs * 1_000_000L
        while (!stopped.get() && audioDrainGeneration.get() == drainGen) {
          val dump = try {
            audioFlingerDumpProvider()
          } catch (e: Exception) {
            Log.w(TAG, "dumpsys audio_flinger probe failed: ${e.message}")
            ""
          }
          if (AudioHalDrainParser.isTelephonyTxReady(dump)) {
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            dispatch {
              emitLog("Audio HAL TELEPHONY_TX ready after ${elapsedMs}ms")
              markAudioReady(drainGen)
            }
            return@execute
          }
          if (System.nanoTime() >= deadlineNs) {
            val detail = AudioHalDrainParser.describeTelephonyTxState(dump)
            dispatch {
              emitLog("WARN: Audio HAL TELEPHONY_TX drain timed out after ${maxWaitMs}ms ($detail)")
              markAudioReady(drainGen)
            }
            return@execute
          }
          val baseSleepMs = if (AudioHalDrainParser.hasUsableOutput(dump)) {
            halDrainPollIntervalMs
          } else if (halDrainPollIntervalMs >= HAL_DRAIN_POLL_INTERVAL_MS) {
            HAL_DRAIN_FAILED_POLL_INTERVAL_MS
          } else {
            halDrainPollIntervalMs * 5L
          }
          val remainingMs = (deadlineNs - System.nanoTime()) / 1_000_000L
          if (remainingMs <= 0L) continue
          try {
            Thread.sleep(minOf(baseSleepMs, remainingMs))
          } catch (_: InterruptedException) {
            return@execute
          }
        }
      }
    } catch (_: RejectedExecutionException) {
      // Orchestrator shutting down.
    }
  }

  private fun markAudioReady(drainGen: Long) {
    if (audioDrainGeneration.get() != drainGen) return
    audioReady = true

    val pendingGsm = pendingIncomingGsm
    if (pendingGsm != null) {
      pendingIncomingGsm = null
      val (call, number) = pendingGsm
      if (bridgeState == BridgeState.IDLE) {
        emitLog("Audio HAL ready — proceeding with pending incoming GSM call from $number")
        startIncomingGsmCall(call, number)
      }
      return
    }

    val pendingSip = pendingOutgoingSip
    if (pendingSip != null) {
      pendingOutgoingSip = null
      if (activeSipCall == pendingSip.handle && bridgeState == BridgeState.SIP_RINGING) {
        emitLog("Audio HAL ready — dialing GSM for pending SIP call ${pendingSip.destinationNumber}")
        dialGsmForIncomingSip(pendingSip, callGeneration.get())
      }
      return
    }

    val pendingDial = pendingDialNumber
    if (pendingDial != null) {
      pendingDialNumber = null
      if (bridgeState == BridgeState.IDLE) {
        emitLog("Audio HAL ready — placing pending dialler call to $pendingDial")
        startDiallerCall(pendingDial)
      }
    }
  }

  // ── Call-flow helpers ───────────────────────────────────────────────

  private fun startIncomingGsmCall(call: Call, number: String) {
    val gen = callGeneration.incrementAndGet()
    GatewayLog.currentCallId = "gsm-g$gen"
    activeGsmCall = call
    sipRetryCount = 0
    currentIncomingCaller = GsmCallManager.callerOf(call).first
    mediaReadiness.reset()
    rtpMonitor.reset()
    dtmfTracker.reset()
    setState(BridgeState.GSM_RINGING, "GSM call from $number")
    preWarmAudioAppOps(gen)
    ensureGsmStateWatchdog(gen)

    placeInboundSipLeg(currentIncomingCaller, call, gen)
  }

  private fun dialGsmForIncomingSip(invite: SipIncomingInvite, gen: Long) {
    val destination = invite.destinationNumber ?: return
    setState(BridgeState.GSM_DIALING, "Dialing $destination")
    val dialed = gsmDialer(destination, invite.outboundCallerId, true)
    if (!dialed) {
      emitLog("GSM dial failed for $destination -> replying 503 Service Unavailable")
      sipEngine.reject(invite.handle, 503, "Service Unavailable")
      activeSipCall = null
      tearDown("GSM dial refused")
      return
    }
    activePendingDial = PendingOutgoingDial(destination = destination, placedAtMs = nowMsProvider())
    preWarmAudioAppOps(gen)

    scheduleForGeneration(gen, gsmDialTimeoutMs) {
      if (bridgeState == BridgeState.GSM_DIALING) {
        emitLog("GSM dial timeout (${gsmDialTimeoutMs / 1000}s) -> replying 408 Request Timeout")
        activeSipCall?.let { sipEngine.reject(it, 408, "Request Timeout") }
        activeSipCall = null
        tearDown("GSM dial timeout")
      }
    }
  }

  private fun cancelPendingDiallerForIncoming(incomingKind: String) {
    val cancelled = pendingDialNumber ?: return
    pendingDialNumber = null
    emitLog("Pending dialler call to $cancelled cancelled due to $incomingKind")
    listener?.onStateChanged(bridgeState, "Dialler call cancelled: incoming call")
  }

  private fun startDiallerCall(number: String) {
    val gen = callGeneration.incrementAndGet()
    mediaReadiness.reset()
    rtpMonitor.reset()
    dtmfTracker.reset()
    setState(BridgeState.GSM_DIALING, "Dialing $number")
    val ok = gsmDialer(number, null, false)
    if (!ok) {
      tearDown("Failed to place GSM call to $number")
    } else {
      activePendingDial = PendingOutgoingDial(destination = number, placedAtMs = nowMsProvider())
      preWarmAudioAppOps(gen)
      scheduleForGeneration(gen, gsmDialTimeoutMs) {
        if (bridgeState == BridgeState.GSM_DIALING) {
          tearDown("GSM dial timeout (${gsmDialTimeoutMs / 1000}s)")
        }
      }
    }
  }

  private fun tryScheduleSipRetry(gen: Long, statusCode: Int, reason: String): Boolean {
    val gsm = activeGsmCall ?: return false
    if (callStateOf(gsm) != Call.STATE_RINGING) return false
    if (sipRetryCount >= MAX_SIP_RETRIES) return false
    if (bridgeState != BridgeState.SIP_CALLING && bridgeState != BridgeState.SIP_RINGING) return false

    sipRetryCount++
    val attempt = sipRetryCount
    emitLog("SIP attempt failed ($statusCode $reason); scheduling retry $attempt/$MAX_SIP_RETRIES")
    scheduleForGeneration(gen, sipRetryDelayMs) {
      if (activeGsmCall === gsm && callStateOf(gsm) == Call.STATE_RINGING) {
        placeInboundSipLeg(currentIncomingCaller, gsm, gen)
      }
    }
    return true
  }

  private fun scheduleSipProvisionalTimeout(gen: Long, handle: SipCallHandle) {
    scheduleForGeneration(gen, sipProvisionalTimeoutMs) {
      if (activeSipCall == handle && bridgeState == BridgeState.SIP_CALLING) {
        emitLog("SIP provisional timeout (${sipProvisionalTimeoutMs / 1000}s without 180/183)")
        // Clear activeSipCall before hangup so the resulting onCallEnded does not double-retry.
        activeSipCall = null
        sipEngine.hangup(handle, 408, "Request Timeout")
        if (!tryScheduleSipRetry(gen, 408, "Provisional Timeout")) {
          tearDown("SIP provisional timeout (${sipProvisionalTimeoutMs / 1000}s)")
        }
      }
    }
  }

  private fun scheduleSipAnswerTimeout(gen: Long, handle: SipCallHandle) {
    scheduleForGeneration(gen, sipAnswerTimeoutMs) {
      if (activeSipCall == handle &&
        !mediaReadiness.snapshot().callConfirmed &&
        (bridgeState == BridgeState.SIP_CALLING || bridgeState == BridgeState.SIP_RINGING)
      ) {
        tearDown("SIP answer timeout (${sipAnswerTimeoutMs / 1000}s)")
      }
    }
  }

  private fun placeInboundSipLeg(callerNumber: String?, gsmCall: Call?, gen: Long) {
    // Reset SIP dialog readiness & media state so a retry never inherits stale
    // 183 early-media slot/rate from an earlier failed attempt (preserving gsmActive).
    mediaReadiness.resetSipLeg()
    rtpMonitor.reset()
    dtmfTracker.reset()
    val target = resolveOwnSimNumber(gsmCall).ifBlank { sipEngine.username }
    setState(BridgeState.SIP_CALLING, "Calling SIP $target")
    val handle = sipEngine.makeCall(targetNumber = target, callerNumber = callerNumber)
    if (handle == null) {
      if (!tryScheduleSipRetry(gen, 0, "makeCall failed")) {
        tearDown("Failed to place SIP INVITE to $target")
      }
      return
    }
    activeSipCall = handle
    // TZ §3.3: 30 s waiting for 180/183 provisional response; once EARLY arrives, 70 s answer window applies.
    scheduleSipProvisionalTimeout(gen, handle)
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
      val configuredSlot = ownNumberProvider?.invoke(slot)?.trim()
        ?: prefs.getString("own_number_slot_$slot", "")?.trim().orEmpty()
      if (configuredSlot.isNotEmpty()) {
        return toInternational(configuredSlot, subId)
      }
      simNumber(subId)?.let { return toInternational(it, subId) }
    }

    val configured = ownNumberProvider?.invoke(null)?.trim()
      ?: prefs.getString("own_number", "")?.trim().orEmpty()
    if (configured.isNotEmpty()) return toInternational(configured)

    simNumber(SubscriptionManager.getDefaultSubscriptionId())?.let {
      return toInternational(it)
    }
    return try {
      val sm = context.getSystemService(SubscriptionManager::class.java)

      @Suppress("DEPRECATION")
      val fromSub = sm?.activeSubscriptionInfoList?.firstOrNull()?.number?.trim().orEmpty()
      if (fromSub.isNotEmpty()) {
        toInternational(fromSub)
      } else {
        val tm = context.getSystemService(TelephonyManager::class.java)
        @Suppress("DEPRECATION")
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

  private fun mapDisconnectCauseToSip(cause: DisconnectCause?): GsmDisconnectSipMapper.SipFailureStatus {
    val kind = when (cause?.code) {
      DisconnectCause.UNKNOWN -> GsmDisconnectKind.UNKNOWN
      DisconnectCause.ERROR -> GsmDisconnectKind.ERROR
      DisconnectCause.LOCAL -> GsmDisconnectKind.LOCAL
      DisconnectCause.REMOTE -> GsmDisconnectKind.REMOTE
      DisconnectCause.CANCELED -> GsmDisconnectKind.CANCELED
      DisconnectCause.MISSED -> GsmDisconnectKind.MISSED
      DisconnectCause.REJECTED -> GsmDisconnectKind.REJECTED
      DisconnectCause.BUSY -> GsmDisconnectKind.BUSY
      DisconnectCause.RESTRICTED -> GsmDisconnectKind.RESTRICTED
      DisconnectCause.CONNECTION_MANAGER_NOT_SUPPORTED -> GsmDisconnectKind.CONNECTION_MANAGER_NOT_SUPPORTED
      DisconnectCause.OTHER -> GsmDisconnectKind.OTHER
      null -> null
      else -> GsmDisconnectKind.OTHER
    }
    return GsmDisconnectSipMapper.map(kind, cause?.reason)
  }

  private fun tearDown(reason: String) {
    if (bridgeState == BridgeState.IDLE &&
      activeSipCall == null &&
      activeGsmCall == null &&
      activeAudioSession == null &&
      pendingIncomingGsm == null &&
      pendingOutgoingSip == null &&
      pendingDialNumber == null
    ) {
      return
    }
    callGeneration.incrementAndGet()
    cancelGsmStateWatchdog()
    cancelRtpWatchdog()
    rtpMonitor.reset()
    setState(BridgeState.TEARING_DOWN, reason)

    val pendingGsm = pendingIncomingGsm
    pendingIncomingGsm = null
    val pendingSip = pendingOutgoingSip
    pendingOutgoingSip = null
    pendingDialNumber = null
    dtmfTracker.flush()
    dtmfCancelSink()
    mediaReadiness.reset()

    val audio = activeAudioSession
    val audioStopFlag = activeAudioStopNotified
    activeAudioSession = null
    activeAudioStopNotified = null
    if (audio != null && audioStopFlag?.get() != true) {
      // Keep audioReady=false only if onAudioStopped() has not already fired
      // (e.g. during a failed start() that already released audio and triggered drain).
      audioReady = false
    }

    // Hang up SIP BEFORE stopping local GSM audio so BYE leaves immediately even if
    // Android AudioRecord/AudioTrack/HAL teardown takes time on Qualcomm SM6150.
    val sip = activeSipCall
    activeSipCall = null
    if (sip != null) {
      sipEngine.hangup(sip)
    } else if (pendingSip != null) {
      sipEngine.hangup(pendingSip.handle)
    }

    if (audio != null) {
      try {
        audio.stop()
      } catch (e: Exception) {
        Log.w(TAG, "GsmAudioSession.stop() warning: ${e.message}")
      }
    }

    if (pendingGsm != null) {
      val pendingCall = pendingGsm.first
      try {
        if (callStateOf(pendingCall) == Call.STATE_RINGING) {
          gsmRejecter(pendingCall)
        } else {
          gsmHanger(pendingCall)
        }
      } catch (e: Exception) {
        Log.w(TAG, "Pending GSM cleanup warning: ${e.message}")
      }
    }

    disconnectingGraceScheduled = false
    val pendingDial = activePendingDial
    activePendingDial = null

    val gsm = activeGsmCall
    activeGsmCall = null
    if (gsm == null && pendingDial != null) {
      // TelecomManager.placeCall() already fired, but InCallService.onCallAdded()
      // has not delivered the Call object yet: remember this canceled attempt so
      // the late Call is immediately hung up and cannot hijack a future SIP call.
      canceledPendingDials.addLast(pendingDial)
      emitLog("Recorded canceled pending GSM dial to ${pendingDial.destination} (awaiting late Call to hang up)")
    }
    if (gsm != null) {
      try {
        if (callStateOf(gsm) == Call.STATE_RINGING) {
          gsmRejecter(gsm)
        } else {
          gsmHanger(gsm)
        }
      } catch (e: Exception) {
        Log.w(TAG, "GSM hangup warning: ${e.message}")
      }
    }

    currentIncomingCaller = null
    sipRetryCount = 0
    GatewayLog.currentCallId = null
    setState(BridgeState.IDLE, reason)
  }

  @Suppress("DEPRECATION")
  private fun callStateOf(call: Call): Int = call.state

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

  private fun scheduleUnconditional(delayMs: Long, action: () -> Unit): Unit = synchronized(events) {
    if (events.isShutdown) return
    events.schedule({
      try {
        action()
      } catch (e: Exception) {
        Log.w(TAG, "Scheduled HAL-wait timer failed: ${e.message}")
      }
    }, delayMs, TimeUnit.MILLISECONDS)
  }

  private fun emitLog(msg: String) {
    GatewayLog.i(TAG, msg)
    logListener?.invoke(msg)
  }

  companion object {
    private const val TAG = "PjCallOrchestrator"
    private const val MAX_SIP_RETRIES = 2
    private const val SIP_RETRY_DELAY_MS = 1_500L
    private const val SIP_PROVISIONAL_TIMEOUT_MS = 30_000L
    private const val SIP_ANSWER_TIMEOUT_MS = 70_000L
    private const val GSM_DIAL_TIMEOUT_MS = 45_000L
    private const val GSM_WATCHDOG_INTERVAL_MS = 250L
    private const val RTP_WATCHDOG_INTERVAL_MS = 2_000L
    // Hard kernel-enforced SIGKILL cap (2s) around `dumpsys -t 1` so `RootShell` (5s) never
    // times out or respawns `su` if `dumpsys` hangs in `stopDumpThread`/`exit()`/`checkService()`.
    // `dumpsys` streams chunks via unbuffered `WriteFully(STDOUT_FILENO)`, so output written
    // before SIGKILL stays intact; `</dev/null` protects `su`'s stdin pipe, `2>&1` surfaces
    // diagnostics, and trailing `; echo` guarantees RootShell's DONE marker starts on a new line.
    internal const val AUDIO_FLINGER_DUMP_CMD =
      "if command -v timeout >/dev/null 2>&1; then " +
        "timeout -s KILL 2 dumpsys -t 1 media.audio_flinger </dev/null 2>&1; " +
        "else " +
        "(dumpsys -t 1 media.audio_flinger </dev/null 2>&1 & p=\$!; " +
        "(sleep 2; kill -9 \$p 2>/dev/null) </dev/null >/dev/null 2>&1 & w=\$!; " +
        "wait \$p 2>/dev/null; kill \$w 2>/dev/null); " +
        "fi; echo"
    internal const val AUDIO_FLINGER_DUMP_TIMEOUT_MS = 5_000L
    private const val HAL_DRAIN_POLL_INTERVAL_MS = 100L
    private const val HAL_DRAIN_FAILED_POLL_INTERVAL_MS = 500L
    private const val AUDIO_READY_WAIT_TIMEOUT_MS = 30_000L
    private const val GSM_DISCONNECT_CAUSE_GRACE_MS = 500L
    private const val ORPHAN_DIAL_WINDOW_MS = 30_000L
    private const val STOP_TIMEOUT_MS = 3_000L
    private val TRANSIENT_SIP_CODES = setOf(0, 408, 500, 503, 504)
  }
}
