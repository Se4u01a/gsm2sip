package com.callagent.gateway.pjsip

import android.app.Application
import android.content.Context
import android.telecom.Call
import android.telecom.DisconnectCause
import com.callagent.gateway.pjsip.audio.GsmAudioEngine
import com.callagent.gateway.pjsip.audio.GsmAudioSession
import com.callagent.gateway.sip.engine.BridgeListener
import com.callagent.gateway.sip.engine.BridgeState
import com.callagent.gateway.sip.engine.SipCallEndInfo
import com.callagent.gateway.sip.engine.SipCallHandle
import com.callagent.gateway.sip.engine.SipCallProgressState
import com.callagent.gateway.sip.engine.SipConfig
import com.callagent.gateway.sip.engine.SipDtmfEvent
import com.callagent.gateway.sip.engine.SipEngine
import com.callagent.gateway.sip.engine.SipHeaderParser
import com.callagent.gateway.sip.engine.SipIncomingInvite
import com.callagent.gateway.sip.engine.SipStreamStats
import com.callagent.gateway.sip.engine.Stage1AudioMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class PjCallOrchestratorTest {

  private fun fakeCallWithState(state: Int): Call {
    val call = Shadow.newInstanceOf(Call::class.java)
    setFakeCallState(call, state)
    return call
  }

  private fun setFakeCallState(call: Call, state: Int) {
    val field = Call::class.java.getDeclaredField("mState")
    field.isAccessible = true
    field.setInt(call, state)
  }

  @Test
  fun reusedSlotIgnoresOldDisconnectAndWaitsForConfirmedActiveMedia() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putBoolean("stage1_sip_only", true).commit()
    val engine = TestEngine()
    val bridge = PjCallOrchestrator(context, engine, audioMode = Stage1AudioMode.TONE)
    val states = mutableListOf<BridgeState>()
    bridge.listener = object : BridgeListener {
      override fun onStateChanged(state: BridgeState, info: String) {
        states.add(state)
      }

      override fun onError(error: String) = throw AssertionError(error)
      override fun onRtpStats(stats: String) = Unit
    }
    val first = SipCallHandle(1, 1)
    val second = SipCallHandle(1, 2)
    bridge.start()
    try {
      bridge.onIncomingCall(SipIncomingInvite(first, "", "", "101", null))
      bridge.onCallProgress(first, SipCallProgressState.CONFIRMED, 200, "OK")
      bridge.onCallEnded(SipCallEndInfo(first, 200, "OK"))
      bridge.onIncomingCall(SipIncomingInvite(second, "", "", "102", null))
      bridge.onCallEnded(SipCallEndInfo(first, 200, "late"))
      bridge.onCallMediaActive(second, 3, "PCMA", 8000)
      bridge.onCallProgress(second, SipCallProgressState.CONFIRMED, 200, "OK")
    } finally {
      bridge.stop() // drains preceding call events and releases the remaining dialog
    }
    assertEquals(listOf(first, second), engine.answered)
    assertEquals(listOf(second), engine.hungUp)
    assertEquals(
      listOf(
        BridgeState.SIP_RINGING,
        BridgeState.TEARING_DOWN,
        BridgeState.IDLE,
        BridgeState.SIP_RINGING,
        BridgeState.BRIDGED,
        BridgeState.TEARING_DOWN,
        BridgeState.IDLE
      ),
      states
    )
  }

  @Test
  fun rejectsMissingDestinationWith484AndMmiDestinationWith403AndSecondCallWith486() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putBoolean("stage1_sip_only", true).commit()
    val engine = TestEngine()
    val bridge = PjCallOrchestrator(context, engine, audioMode = Stage1AudioMode.TONE)
    val missing = SipCallHandle(1, 1)
    val mmi = SipCallHandle(2, 2)
    val active = SipCallHandle(3, 3)
    val busy = SipCallHandle(4, 4)

    bridge.start()
    try {
      bridge.onIncomingCall(SipIncomingInvite(missing, "", "", null, null))
      bridge.onIncomingCall(SipIncomingInvite(mmi, "", "", "*132#", null))
      bridge.onIncomingCall(SipIncomingInvite(active, "", "", "+79991234567", null))
      bridge.onIncomingCall(SipIncomingInvite(busy, "", "", "+79997654321", null))
    } finally {
      bridge.stop()
    }

    assertEquals(
      listOf(missing to 484, mmi to 403, busy to 486),
      engine.rejected
    )
    assertEquals(listOf(active), engine.answered)
  }

  @Test
  fun earlyGsmDisconnectDuringDialingTearsDownBeforeActiveGsmCallBound() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putBoolean("stage1_sip_only", false).commit()
    val engine = TestEngine()
    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      gsmDialer = { _, _, _ -> true }
    )
    val states = mutableListOf<BridgeState>()
    bridge.listener = object : BridgeListener {
      override fun onStateChanged(state: BridgeState, info: String) {
        states.add(state)
      }

      override fun onError(error: String) = throw AssertionError(error)
      override fun onRtpStats(stats: String) = Unit
    }
    val fakeCall = fakeCallWithState(Call.STATE_DISCONNECTED)

    bridge.start()
    try {
      // Dialler call enters GSM_DIALING while activeGsmCall is still null.
      bridge.initiateDiallerCall("+79991234567")
      // Immediate disconnect arrives before STATE_DIALING/STATE_CONNECTING bound activeGsmCall.
      bridge.onGsmCallEnded(fakeCall)
    } finally {
      bridge.stop()
    }

    assertEquals(
      listOf(BridgeState.GSM_DIALING, BridgeState.TEARING_DOWN, BridgeState.IDLE),
      states
    )
    assertEquals(BridgeState.IDLE, bridge.bridgeState)
  }

  @Test
  fun resolvesOwnNumberFromSettingsInInternationalFormat() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putString("own_number", "007 916 123-45-67")
      .commit()
    val bridge = PjCallOrchestrator(context, TestEngine())
    assertEquals("+79161234567", bridge.resolveOwnSimNumber(null))
  }

  @Test
  fun gsmBridgeStartsAudioOnceForwardsMuteAndStatsAndSurvivesHoldReInvite() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putBoolean("stage1_sip_only", false).commit()

    val engine = TestEngine()
    val sessions = CopyOnWriteArrayList<FakeAudioSession>()
    val appOpsCalls = AtomicInteger(0)
    val statsReceived = CopyOnWriteArrayList<String>()
    val audioStartedLatch = CountDownLatch(1)
    val audioStoppedLatch = CountDownLatch(1)

    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.GSM_BRIDGE,
      audioSessionFactory = { rate, gen, statProvider ->
        FakeAudioSession(
          portRateHz = rate,
          generation = gen,
          streamStatProvider = statProvider,
          onStartHook = { audioStartedLatch.countDown() },
          onStopHook = { audioStoppedLatch.countDown() }
        ).also { sessions.add(it) }
      },
      ensureAppOps = { appOpsCalls.incrementAndGet() },
      audioStopSettleDelayMsProvider = { 0L },
      gsmDialer = { _, _, _ -> true },
      gsmAnswerer = {},
      gsmRejecter = {},
      gsmHanger = {},
      gsmWatchdogIntervalMs = 0L,
      rtpWatchdogIntervalMs = 0L
    )
    bridge.listener = object : BridgeListener {
      override fun onStateChanged(state: BridgeState, info: String) = Unit
      override fun onError(error: String) = throw AssertionError(error)
      override fun onRtpStats(stats: String) {
        statsReceived.add(stats)
      }
    }

    val handle = SipCallHandle(1, 10)
    val fakeGsm = fakeCallWithState(Call.STATE_ACTIVE)

    bridge.start()
    try {
      bridge.onIncomingCall(SipIncomingInvite(handle, "", "", "+79991234567", null))
      bridge.onGsmCallActive(fakeGsm)
      bridge.onCallMediaActive(handle, 2, "PCMA", 8000)
      bridge.onCallProgress(handle, SipCallProgressState.CONFIRMED, 200, "OK")

      assertTrue("GsmAudioSession did not start", audioStartedLatch.await(3, TimeUnit.SECONDS))
      assertEquals(1, sessions.size)
      val session = sessions[0]
      assertEquals(8000, session.portRateHz)
      assertEquals(10, session.generation)
      assertEquals(1, appOpsCalls.get())
      assertEquals("rtp(rx=10 tx=10 loss=0 jit=2ms jb=2f/40ms)", session.streamStatProvider())

      // Mute toggle forwarded live.
      bridge.setAgentMuted(true)
      assertTrue(session.agentMuted)

      // 10s telemetry forwarded to BridgeListener.onRtpStats.
      session.listener?.onAudioStats("AUDIO: src=VOICE_DOWNLINK rawCapRMS=500")
      assertEquals(listOf("AUDIO: src=VOICE_DOWNLINK rawCapRMS=500"), statsReceived)

      // Hold -> resume / re-INVITE must NOT restart GsmAudioSession.
      bridge.onCallMediaInactive(handle)
      bridge.onCallMediaActive(handle, 4, "G722", 8000)
      assertEquals(1, sessions.size)
      assertEquals(0, session.stopCount.get())

      // Call ends -> GsmAudioSession stops cleanly.
      bridge.onCallEnded(SipCallEndInfo(handle, 200, "BYE"))
      assertTrue("GsmAudioSession did not stop", audioStoppedLatch.await(3, TimeUnit.SECONDS))
      assertEquals(1, session.stopCount.get())
    } finally {
      bridge.stop()
    }
  }

  @Test
  fun qualcommHalDrainHoldsIncomingSipAndIncomingGsmUntilTelephonyTxStandby() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putBoolean("stage1_sip_only", false)
      .putString("own_number", "+79160001122")
      .commit()

    val engine = TestEngine()
    val halDump = AtomicReference(TELEPHONY_TX_BUSY_DUMP)
    val dialedNumbers = CopyOnWriteArrayList<String>()
    val secondSipDialedLatch = CountDownLatch(1)
    val thirdGsmSipInviteLatch = CountDownLatch(1)
    val call1StartedLatch = CountDownLatch(1)
    val call2StartedLatch = CountDownLatch(1)
    val sessionNum = AtomicInteger(0)

    engine.onMakeCall = { _, _ ->
      thirdGsmSipInviteLatch.countDown()
      SipCallHandle(99, 99)
    }

    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.GSM_BRIDGE,
      audioSessionFactory = { rate, gen, statProvider ->
        val idx = sessionNum.incrementAndGet()
        FakeAudioSession(
          portRateHz = rate,
          generation = gen,
          streamStatProvider = statProvider,
          onStartHook = {
            if (idx == 1) call1StartedLatch.countDown()
            if (idx == 2) call2StartedLatch.countDown()
          }
        )
      },
      ensureAppOps = {},
      audioStopSettleDelayMsProvider = { 5_000L },
      audioFlingerDumpProvider = { halDump.get() },
      gsmDialer = { dst, _, _ ->
        dialedNumbers.add(dst)
        if (dialedNumbers.size == 2) secondSipDialedLatch.countDown()
        true
      },
      gsmAnswerer = {},
      gsmRejecter = {},
      gsmHanger = {},
      halDrainPollIntervalMs = 15L,
      audioReadyWaitTimeoutMs = 5_000L,
      gsmWatchdogIntervalMs = 0L,
      rtpWatchdogIntervalMs = 0L
    )

    val call1 = SipCallHandle(1, 1)
    val call2 = SipCallHandle(2, 2)
    val gsm1 = fakeCallWithState(Call.STATE_ACTIVE)
    val gsm2 = fakeCallWithState(Call.STATE_ACTIVE)
    val gsm3 = fakeCallWithState(Call.STATE_RINGING)

    bridge.start()
    try {
      // Call 1: SIP -> GSM reaches BRIDGED, then ends while Qualcomm HAL is still BUSY.
      bridge.onIncomingCall(SipIncomingInvite(call1, "", "", "+79990000001", null))
      bridge.onGsmCallActive(gsm1)
      bridge.onCallMediaActive(call1, 2, "G722", 16000)
      bridge.onCallProgress(call1, SipCallProgressState.CONFIRMED, 200, "OK")
      assertTrue(call1StartedLatch.await(3, TimeUnit.SECONDS))
      bridge.onCallEnded(SipCallEndInfo(call1, 200, "BYE"))

      // Call 2 (SIP -> GSM): arrives immediately while HAL is still draining.
      bridge.onIncomingCall(SipIncomingInvite(call2, "", "", "+79990000002", null))
      // Give pj-bridge a moment to process call2 — must NOT dial GSM yet, must have sent 180 Ringing.
      Thread.sleep(80L)
      assertEquals(listOf("+79990000001"), dialedNumbers)
      assertTrue(engine.ringing.contains(call2))
      assertEquals(BridgeState.SIP_RINGING, bridge.bridgeState)

      // Release Qualcomm HAL -> call 2 automatically dials GSM!
      halDump.set(TELEPHONY_TX_STANDBY_DUMP)
      assertTrue("Pending SIP call did not dial after HAL standby", secondSipDialedLatch.await(3, TimeUnit.SECONDS))
      assertEquals(listOf("+79990000001", "+79990000002"), dialedNumbers)

      // Complete call 2 with HAL busy again.
      halDump.set(TELEPHONY_TX_BUSY_DUMP)
      bridge.onGsmCallActive(gsm2)
      bridge.onCallMediaActive(call2, 3, "PCMA", 8000)
      bridge.onCallProgress(call2, SipCallProgressState.CONFIRMED, 200, "OK")
      assertTrue(call2StartedLatch.await(3, TimeUnit.SECONDS))
      bridge.onCallEnded(SipCallEndInfo(call2, 200, "BYE"))

      // Call 3 (GSM -> SIP): arrives immediately while HAL is busy — held until standby.
      bridge.onIncomingGsmCall(gsm3, "+79990000003")
      Thread.sleep(80L)
      assertFalse("Incoming GSM must wait for HAL drain before placing SIP INVITE", thirdGsmSipInviteLatch.count == 0L)

      halDump.set(TELEPHONY_TX_STANDBY_DUMP)
      assertTrue(
        "Pending incoming GSM did not place SIP INVITE after HAL standby",
        thirdGsmSipInviteLatch.await(3, TimeUnit.SECONDS)
      )
    } finally {
      bridge.stop()
    }
  }

  @Test
  fun teardownDuringSlowAudioStartStopsOrphanedSessionImmediately() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putBoolean("stage1_sip_only", false).commit()

    val engine = TestEngine()
    val enteredStart = CountDownLatch(1)
    val releaseStart = CountDownLatch(1)
    val stoppedLatch = CountDownLatch(1)
    val sessions = CopyOnWriteArrayList<FakeAudioSession>()

    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.GSM_BRIDGE,
      audioSessionFactory = { rate, gen, statProvider ->
        FakeAudioSession(
          portRateHz = rate,
          generation = gen,
          streamStatProvider = statProvider,
          onStartHook = {
            enteredStart.countDown()
            releaseStart.await(2, TimeUnit.SECONDS)
          },
          onStopHook = { stoppedLatch.countDown() }
        ).also { sessions.add(it) }
      },
      ensureAppOps = {},
      audioStopSettleDelayMsProvider = { 0L },
      gsmDialer = { _, _, _ -> true },
      gsmAnswerer = {},
      gsmRejecter = {},
      gsmHanger = {},
      gsmWatchdogIntervalMs = 0L,
      rtpWatchdogIntervalMs = 0L
    )

    val handle = SipCallHandle(1, 5)
    val gsm = fakeCallWithState(Call.STATE_ACTIVE)

    bridge.start()
    try {
      bridge.onIncomingCall(SipIncomingInvite(handle, "", "", "+79995554433", null))
      bridge.onGsmCallActive(gsm)
      bridge.onCallMediaActive(handle, 2, "PCMA", 8000)
      bridge.onCallProgress(handle, SipCallProgressState.CONFIRMED, 200, "OK")
      assertTrue(enteredStart.await(3, TimeUnit.SECONDS))

      // Hang up while GsmAudioSession.start() is still blocked in settle delay!
      bridge.onCallEnded(SipCallEndInfo(handle, 200, "BYE"))
      releaseStart.countDown()

      assertTrue(stoppedLatch.await(3, TimeUnit.SECONDS))
      assertTrue("stop() must be called on torn-down session", sessions[0].stopCount.get() >= 1)
    } finally {
      bridge.stop()
    }
  }

  @Test
  fun diagnosticToneModeDoesNotInstantiateGsmAudioSession() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putBoolean("stage1_sip_only", false).commit()

    val engine = TestEngine()
    val created = AtomicInteger(0)
    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.TONE,
      audioSessionFactory = { rate, gen, statProvider ->
        created.incrementAndGet()
        FakeAudioSession(rate, gen, statProvider)
      },
      gsmDialer = { _, _, _ -> true },
      gsmAnswerer = {},
      gsmRejecter = {},
      gsmHanger = {},
      gsmWatchdogIntervalMs = 0L,
      rtpWatchdogIntervalMs = 0L
    )

    val handle = SipCallHandle(1, 7)
    val gsm = fakeCallWithState(Call.STATE_ACTIVE)

    bridge.start()
    try {
      bridge.onIncomingCall(SipIncomingInvite(handle, "", "", "+79991112233", null))
      bridge.onGsmCallActive(gsm)
      bridge.onCallMediaActive(handle, 2, "PCMA", 8000)
      bridge.onCallProgress(handle, SipCallProgressState.CONFIRMED, 200, "OK")
    } finally {
      bridge.stop()
    }

    assertEquals(0, created.get())
  }

  // ── Stage 3: Full call scenarios, disconnect mapping, 183 early media, hold-aware RTP timeout, DTMF, watchdogs ──

  @Test
  fun gsmDisconnectReasonMapsToSpecificSipStatusesAndDisconnectingTearsDownImmediately() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putBoolean("stage1_sip_only", false).commit()

    val engine = TestEngine()
    val gsm1 = fakeCallWithState(Call.STATE_DIALING)
    val gsm2 = fakeCallWithState(Call.STATE_DIALING)
    val gsm3 = fakeCallWithState(Call.STATE_ACTIVE)
    val causesQueue = java.util.concurrent.ConcurrentLinkedQueue(
      listOf(
        DisconnectCause(DisconnectCause.ERROR, null, null, "UNOBTAINABLE_NUMBER"),
        DisconnectCause(DisconnectCause.BUSY, null, null, "USER_BUSY")
      )
    )
    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.TONE,
      gsmDialer = { _, _, _ -> true },
      gsmAnswerer = {},
      gsmRejecter = {},
      gsmHanger = {},
      disconnectCauseProvider = { causesQueue.poll() },
      gsmWatchdogIntervalMs = 0L,
      rtpWatchdogIntervalMs = 0L
    )

    val hUnobtainable = SipCallHandle(1, 1)
    val hBusy = SipCallHandle(2, 2)
    val hActiveDisconnecting = SipCallHandle(3, 3)

    bridge.start()
    try {
      // 1. Android ERROR + UNOBTAINABLE_NUMBER -> 404 Number Not In Service
      bridge.onIncomingCall(SipIncomingInvite(hUnobtainable, "", "", "+79990000001", null))
      bridge.onGsmCallStateChanged(gsm1, Call.STATE_DIALING)
      bridge.onGsmCallStateChanged(gsm1, Call.STATE_DISCONNECTED)

      // 2. Android BUSY -> 486 Busy Here via STATE_DISCONNECTING (before onCallRemoved)
      bridge.onIncomingCall(SipIncomingInvite(hBusy, "", "", "+79990000002", null))
      bridge.onGsmCallStateChanged(gsm2, Call.STATE_DIALING)
      bridge.onGsmCallStateChanged(gsm2, Call.STATE_DISCONNECTING)

      // 3. Active bridged call transitions to STATE_DISCONNECTING -> immediate SIP BYE (hangup)
      bridge.onIncomingCall(SipIncomingInvite(hActiveDisconnecting, "", "", "+79990000003", null))
      bridge.onGsmCallActive(gsm3)
      bridge.onCallMediaActive(hActiveDisconnecting, 2, "PCMA", 8000)
      bridge.onCallProgress(hActiveDisconnecting, SipCallProgressState.CONFIRMED, 200, "OK")
      bridge.onGsmCallStateChanged(gsm3, Call.STATE_DISCONNECTING)
    } finally {
      bridge.stop()
    }

    assertEquals(
      listOf(hUnobtainable to 404, hBusy to 486),
      engine.rejected
    )
    assertEquals(listOf(hActiveDisconnecting), engine.hungUp)
  }

  @Test
  fun gsmToSipProvisionalTimeoutRetriesWithout180AndEarlyMedia183BridgesOn200Ok() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putBoolean("stage1_sip_only", false)
      .putString("own_number", "+79160001122")
      .commit()

    val engine = TestEngine()
    val makeCallCount = AtomicInteger(0)
    val retryPlacedLatch = CountDownLatch(1)
    val gsmAnsweredLatch = CountDownLatch(1)
    val bridgedLatch = CountDownLatch(1)

    engine.onMakeCall = { _, _ ->
      val attempt = makeCallCount.incrementAndGet()
      if (attempt == 2) retryPlacedLatch.countDown()
      SipCallHandle(10 + attempt, attempt.toLong())
    }

    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.TONE,
      gsmDialer = { _, _, _ -> true },
      gsmAnswerer = { gsmAnsweredLatch.countDown() },
      gsmRejecter = {},
      gsmHanger = {},
      sipProvisionalTimeoutMs = 80L,
      sipAnswerTimeoutMs = 5_000L,
      sipRetryDelayMs = 20L,
      gsmWatchdogIntervalMs = 0L,
      rtpWatchdogIntervalMs = 0L
    )
    bridge.listener = object : BridgeListener {
      override fun onStateChanged(state: BridgeState, info: String) {
        if (state == BridgeState.BRIDGED) bridgedLatch.countDown()
      }

      override fun onError(error: String) = throw AssertionError(error)
      override fun onRtpStats(stats: String) = Unit
    }

    val gsm = fakeCallWithState(Call.STATE_RINGING)
    bridge.start()
    try {
      // Attempt 1 gets NO 180/183 -> provisional timeout fires -> hangs up attempt 1 & schedules retry 2.
      bridge.onIncomingGsmCall(gsm, "+79991112233")
      assertTrue(
        "Retry attempt 2 was not placed after provisional timeout",
        retryPlacedLatch.await(3, TimeUnit.SECONDS)
      )
      assertEquals(listOf(SipCallHandle(11, 1L)), engine.hungUp)

      // Attempt 2 receives 183 Session Progress with early media BEFORE 200 OK.
      val h2 = SipCallHandle(12, 2L)
      bridge.onCallProgress(h2, SipCallProgressState.EARLY, 183, "Session Progress")
      bridge.onCallMediaActive(h2, 3, "PCMA", 8000, onHold = false)
      // Wait longer than sipProvisionalTimeoutMs (80 ms): must NOT timeout because 183 moved us to SIP_RINGING!
      Thread.sleep(150L)
      assertEquals(2, makeCallCount.get())
      assertEquals(BridgeState.SIP_RINGING, bridge.bridgeState)

      // 200 OK arrives WITHOUT a second onCallMediaActive -> answers GSM, then GSM goes active -> BRIDGED!
      bridge.onCallProgress(h2, SipCallProgressState.CONFIRMED, 200, "OK")
      assertTrue("GSM was not answered on SIP 200 OK", gsmAnsweredLatch.await(3, TimeUnit.SECONDS))
      setFakeCallState(gsm, Call.STATE_ACTIVE)
      bridge.onGsmCallActive(gsm)
      assertTrue("Call did not enter BRIDGED after 183 early media + 200 OK", bridgedLatch.await(3, TimeUnit.SECONDS))
    } finally {
      bridge.stop()
    }
  }

  @Test
  fun rtpInactivityTimeoutTearsDownActiveCallWhenRxPacketsStop() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putBoolean("stage1_sip_only", false).commit()

    val clock = AtomicLong(1_000L)
    val rxPkts = AtomicLong(25L)
    val tornDownLatch = CountDownLatch(1)
    val engine = TestEngine()
    engine.onStreamStats = {
      SipStreamStats(
        rxPackets = rxPkts.get(),
        txPackets = 25L,
        rxLoss = 0L,
        jitterMeanMs = 1,
        jbSizeFrames = 2,
        jbAvgDelayMs = 40
      )
    }

    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.TONE,
      gsmDialer = { _, _, _ -> true },
      gsmAnswerer = {},
      gsmRejecter = {},
      gsmHanger = {},
      nowMsProvider = { clock.get() },
      gsmWatchdogIntervalMs = 0L,
      rtpInactivityTimeoutMs = 30_000L,
      rtpWatchdogIntervalMs = 20L
    )
    bridge.listener = object : BridgeListener {
      override fun onStateChanged(state: BridgeState, info: String) {
        if (state == BridgeState.IDLE && info.contains("RTP inactivity timeout")) {
          tornDownLatch.countDown()
        }
      }

      override fun onError(error: String) = throw AssertionError(error)
      override fun onRtpStats(stats: String) = Unit
    }

    val handle = SipCallHandle(1, 20)
    val gsm = fakeCallWithState(Call.STATE_ACTIVE)
    bridge.start()
    try {
      bridge.onIncomingCall(SipIncomingInvite(handle, "", "", "+79991234567", null))
      bridge.onGsmCallActive(gsm)
      bridge.onCallMediaActive(handle, 2, "PCMA", 8000, onHold = false)
      bridge.onCallProgress(handle, SipCallProgressState.CONFIRMED, 200, "OK")
      Thread.sleep(60L)

      // Advance clock 25s with no new RTP -> still alive
      clock.addAndGet(25_000L)
      Thread.sleep(60L)
      assertEquals(BridgeState.BRIDGED, bridge.bridgeState)

      // Advance clock past 30s with rxPackets frozen at 25 -> must tear down call
      clock.addAndGet(6_000L)
      assertTrue("Call was not torn down after 30s RTP inactivity", tornDownLatch.await(3, TimeUnit.SECONDS))
      assertEquals(listOf(handle), engine.hungUp)
    } finally {
      bridge.stop()
    }
  }

  @Test
  fun rtpInactivityTimeoutDoesNotFireDuringHoldAndResetsGraceWindowOnResume() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putBoolean("stage1_sip_only", false).commit()

    val clock = AtomicLong(1_000L)
    val engine = TestEngine()
    engine.onStreamStats = {
      SipStreamStats(
        rxPackets = 10L,
        txPackets = 10L,
        rxLoss = 0L,
        jitterMeanMs = 1,
        jbSizeFrames = 2,
        jbAvgDelayMs = 40
      )
    }

    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.TONE,
      gsmDialer = { _, _, _ -> true },
      gsmAnswerer = {},
      gsmRejecter = {},
      gsmHanger = {},
      nowMsProvider = { clock.get() },
      gsmWatchdogIntervalMs = 0L,
      rtpInactivityTimeoutMs = 30_000L,
      rtpWatchdogIntervalMs = 20L
    )

    val handle = SipCallHandle(1, 21)
    val gsm = fakeCallWithState(Call.STATE_ACTIVE)
    bridge.start()
    try {
      bridge.onIncomingCall(SipIncomingInvite(handle, "", "", "+79991234567", null))
      bridge.onGsmCallActive(gsm)
      bridge.onCallMediaActive(handle, 2, "PCMA", 8000, onHold = false)
      bridge.onCallProgress(handle, SipCallProgressState.CONFIRMED, 200, "OK")
      Thread.sleep(60L)
      assertEquals(BridgeState.BRIDGED, bridge.bridgeState)

      // Remote puts call on hold (a=sendonly / a=inactive -> onHold=true)
      bridge.onCallMediaActive(handle, 2, "PCMA", 8000, onHold = true)
      Thread.sleep(40L)
      clock.addAndGet(300_000L) // 5 minutes on hold with zero RTP!
      Thread.sleep(80L)
      assertEquals("Hold must NEVER trigger RTP timeout", BridgeState.BRIDGED, bridge.bridgeState)

      // Also verify media inactive during re-INVITE does not trigger timeout
      bridge.onCallMediaInactive(handle)
      Thread.sleep(40L)
      clock.addAndGet(120_000L)
      Thread.sleep(80L)
      assertEquals("Media inactive must NEVER trigger RTP timeout", BridgeState.BRIDGED, bridge.bridgeState)

      // Resume -> fresh 30s grace window starts at current clock!
      bridge.onCallMediaActive(handle, 3, "G722", 16000, onHold = false)
      Thread.sleep(40L)
      clock.addAndGet(20_000L)
      Thread.sleep(80L)
      assertEquals("Call must survive 20s after resume", BridgeState.BRIDGED, bridge.bridgeState)
    } finally {
      bridge.stop()
    }
  }

  @Test
  fun dtmfRfc4733RelayedToGsmIncludingRepeatedDigitsAndIgnoresSipInfo() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putBoolean("stage1_sip_only", false).commit()

    val engine = TestEngine()
    val relayed = CopyOnWriteArrayList<String>()
    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.TONE,
      gsmDialer = { _, _, _ -> true },
      gsmAnswerer = {},
      gsmRejecter = {},
      gsmHanger = {},
      dtmfBeginSink = { relayed.add("B:$it") },
      dtmfEndSink = { relayed.add("E:$it") },
      dtmfCancelSink = {},
      gsmWatchdogIntervalMs = 0L,
      rtpWatchdogIntervalMs = 0L
    )

    val handle = SipCallHandle(1, 30)
    val gsm = fakeCallWithState(Call.STATE_ACTIVE)
    bridge.start()
    try {
      bridge.onIncomingCall(SipIncomingInvite(handle, "", "", "+79991234567", null))
      bridge.onGsmCallActive(gsm)
      bridge.onCallMediaActive(handle, 2, "PCMA", 8000)
      bridge.onCallProgress(handle, SipCallProgressState.CONFIRMED, 200, "OK")

      // SIP INFO must be ignored; RFC 4733 repeated '5' + '5' must both be relayed cleanly.
      bridge.onDtmfReceived(SipDtmfEvent(handle, '9', 100L, 160, isUpdate = false, isEnd = true, isRfc4733 = false))
      bridge.onDtmfReceived(SipDtmfEvent(handle, '5', 1000L, 160, isUpdate = false, isEnd = false, isRfc4733 = true))
      bridge.onDtmfReceived(SipDtmfEvent(handle, '5', 1000L, 320, isUpdate = true, isEnd = true, isRfc4733 = true))
      bridge.onDtmfReceived(SipDtmfEvent(handle, '5', 1000L, 320, isUpdate = true, isEnd = true, isRfc4733 = true))
      bridge.onDtmfReceived(SipDtmfEvent(handle, '5', 1400L, 160, isUpdate = true, isEnd = true, isRfc4733 = true))
    } finally {
      bridge.stop()
    }

    assertEquals(listOf("B:5", "E:5", "B:5", "E:5"), relayed)
  }

  @Test
  fun gsmWatchdogTearsDownWhenCallSilentlyTransitionsToDisconnected() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putBoolean("stage1_sip_only", false).commit()

    val engine = TestEngine()
    val tornDownLatch = CountDownLatch(1)
    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.TONE,
      gsmDialer = { _, _, _ -> true },
      gsmAnswerer = {},
      gsmRejecter = {},
      gsmHanger = {},
      gsmWatchdogIntervalMs = 20L,
      rtpWatchdogIntervalMs = 0L
    )
    bridge.listener = object : BridgeListener {
      override fun onStateChanged(state: BridgeState, info: String) {
        if (state == BridgeState.IDLE && info.contains("watchdog")) {
          tornDownLatch.countDown()
        }
      }

      override fun onError(error: String) = throw AssertionError(error)
      override fun onRtpStats(stats: String) = Unit
    }

    val handle = SipCallHandle(1, 40)
    val gsm = fakeCallWithState(Call.STATE_ACTIVE)
    bridge.start()
    try {
      bridge.onIncomingCall(SipIncomingInvite(handle, "", "", "+79991234567", null))
      bridge.onGsmCallActive(gsm)
      bridge.onCallMediaActive(handle, 2, "PCMA", 8000)
      bridge.onCallProgress(handle, SipCallProgressState.CONFIRMED, 200, "OK")
      Thread.sleep(60L)
      assertEquals(BridgeState.BRIDGED, bridge.bridgeState)

      // Telecom silently changes call state to DISCONNECTED without firing onGsmCallEnded!
      setFakeCallState(gsm, Call.STATE_DISCONNECTED)
      assertTrue("GSM watchdog did not tear down silent disconnect", tornDownLatch.await(3, TimeUnit.SECONDS))
      assertEquals(listOf(handle), engine.hungUp)
    } finally {
      bridge.stop()
    }
  }

  // ── R2 code-review regression suite (Findings #1, #2, #4, #8, #9, #10) ──

  @Test
  fun canceledSipBeforeGsmCallBindsHangsUpLateOrphanedOutgoingGsmCall() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putBoolean("stage1_sip_only", false).commit()

    val engine = TestEngine()
    val hungUpGsmCalls = CopyOnWriteArrayList<Call>()
    val hungUpLatch = CountDownLatch(1)
    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.TONE,
      gsmDialer = { _, _, _ -> true },
      gsmAnswerer = {},
      gsmRejecter = {},
      gsmHanger = { call ->
        hungUpGsmCalls.add(call)
        hungUpLatch.countDown()
      },
      gsmWatchdogIntervalMs = 0L,
      rtpWatchdogIntervalMs = 0L
    )

    val sip1 = SipCallHandle(1, 101)
    val lateGsm = fakeCallWithState(Call.STATE_CONNECTING)
    bridge.start()
    try {
      bridge.onIncomingCall(SipIncomingInvite(sip1, "", "", "+79990001111", null))
      // SIP CANCEL arrives BEFORE Telecom delivers onCallAdded(lateGsm).
      bridge.onCallEnded(SipCallEndInfo(sip1, 487, "Request Terminated"))
      // Late Telecom callback arrives for the canceled dial.
      bridge.onGsmCallStateChanged(lateGsm, Call.STATE_CONNECTING)
      assertTrue("Orphaned GSM call was not hung up", hungUpLatch.await(3, TimeUnit.SECONDS))
      // Subsequent active/ended callbacks for that orphaned call must be safely absorbed.
      bridge.onGsmCallActive(lateGsm)
      bridge.onGsmCallEnded(lateGsm)
    } finally {
      bridge.stop()
    }

    assertEquals(listOf(lateGsm), hungUpGsmCalls)
    assertEquals(BridgeState.IDLE, bridge.bridgeState)
  }

  @Test
  fun canceledSipBeforeGsmCallBindsDoesNotLetLateCallHijackNextSipCall() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putBoolean("stage1_sip_only", false).commit()

    val engine = TestEngine()
    val hungUpGsmCalls = CopyOnWriteArrayList<Call>()
    val hungUpOrphanLatch = CountDownLatch(1)
    val bridgedLatch = CountDownLatch(1)
    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.TONE,
      gsmDialer = { _, _, _ -> true },
      gsmAnswerer = {},
      gsmRejecter = {},
      gsmHanger = { call ->
        hungUpGsmCalls.add(call)
        hungUpOrphanLatch.countDown()
      },
      gsmWatchdogIntervalMs = 0L,
      rtpWatchdogIntervalMs = 0L
    )
    bridge.listener = object : BridgeListener {
      override fun onStateChanged(state: BridgeState, info: String) {
        if (state == BridgeState.BRIDGED) bridgedLatch.countDown()
      }

      override fun onError(error: String) = throw AssertionError(error)
      override fun onRtpStats(stats: String) = Unit
    }

    val sip1 = SipCallHandle(1, 201)
    val sip2 = SipCallHandle(2, 202)
    val gsm1Orphan = fakeCallWithState(Call.STATE_CONNECTING)
    val gsm2Real = fakeCallWithState(Call.STATE_CONNECTING)

    bridge.start()
    try {
      // SIP #1 dials GSM #1, then cancels before GSM #1 arrives.
      bridge.onIncomingCall(SipIncomingInvite(sip1, "", "", "+79990001111", null))
      bridge.onCallEnded(SipCallEndInfo(sip1, 487, "Request Terminated"))

      // SIP #2 arrives immediately and starts dialing GSM #2.
      bridge.onIncomingCall(SipIncomingInvite(sip2, "", "", "+79990002222", null))

      // Late GSM #1 callback arrives first -> must be hung up as orphan, NOT bound to SIP #2!
      bridge.onGsmCallStateChanged(gsm1Orphan, Call.STATE_CONNECTING)
      assertTrue("Orphan GSM #1 was not hung up", hungUpOrphanLatch.await(3, TimeUnit.SECONDS))
      bridge.onGsmCallEnded(gsm1Orphan)

      // SIP #2 must still be in GSM_DIALING (not torn down by gsm1Orphan's disconnect!).
      assertEquals(BridgeState.GSM_DIALING, bridge.bridgeState)
      assertTrue(engine.rejected.isEmpty())

      // Now GSM #2 arrives and answers -> SIP #2 answers and bridges cleanly!
      bridge.onGsmCallStateChanged(gsm2Real, Call.STATE_DIALING)
      setFakeCallState(gsm2Real, Call.STATE_ACTIVE)
      bridge.onGsmCallActive(gsm2Real)
      bridge.onCallMediaActive(sip2, 2, "PCMA", 8000)
      bridge.onCallProgress(sip2, SipCallProgressState.CONFIRMED, 200, "OK")
      assertTrue("SIP #2 did not bridge with GSM #2", bridgedLatch.await(3, TimeUnit.SECONDS))
      assertEquals(listOf(sip2), engine.answered)
      assertTrue(hungUpGsmCalls.any { it === gsm1Orphan })
    } finally {
      bridge.stop()
    }
  }

  @Test
  fun nextCallWaitsForAsyncAudioStopEvenWhenSettleDelayIsZero() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putBoolean("stage1_sip_only", false).commit()

    val engine = TestEngine()
    val enteredStart = CountDownLatch(1)
    val releaseStart = CountDownLatch(1)
    val releaseAudioStop = CountDownLatch(1)
    val dialed = CopyOnWriteArrayList<String>()
    val secondDialedLatch = CountDownLatch(1)

    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.GSM_BRIDGE,
      audioSessionFactory = { rate, gen, statProvider ->
        AsyncStopFakeAudioSession(
          portRateHz = rate,
          generation = gen,
          streamStatProvider = statProvider,
          onStartHook = {
            enteredStart.countDown()
            releaseStart.await(3, TimeUnit.SECONDS)
          },
          stopGate = releaseAudioStop
        )
      },
      ensureAppOps = {},
      audioStopSettleDelayMsProvider = { 0L },
      gsmDialer = { dst, _, _ ->
        dialed.add(dst)
        if (dialed.size == 2) secondDialedLatch.countDown()
        true
      },
      gsmAnswerer = {},
      gsmRejecter = {},
      gsmHanger = {},
      audioReadyWaitTimeoutMs = 5_000L,
      gsmWatchdogIntervalMs = 0L,
      rtpWatchdogIntervalMs = 0L
    )

    val sip1 = SipCallHandle(1, 301)
    val sip2 = SipCallHandle(2, 302)
    val gsm1 = fakeCallWithState(Call.STATE_ACTIVE)

    bridge.start()
    try {
      bridge.onIncomingCall(SipIncomingInvite(sip1, "", "", "+79990003001", null))
      bridge.onGsmCallActive(gsm1)
      bridge.onCallMediaActive(sip1, 2, "PCMA", 8000)
      bridge.onCallProgress(sip1, SipCallProgressState.CONFIRMED, 200, "OK")
      assertTrue(enteredStart.await(3, TimeUnit.SECONDS))

      // Hang up while start() is still running and async audio stop is held behind stopGate.
      bridge.onCallEnded(SipCallEndInfo(sip1, 200, "BYE"))
      releaseStart.countDown()

      // Immediately start a second SIP call -> must wait until onAudioStopped() fires!
      bridge.onIncomingCall(SipIncomingInvite(sip2, "", "", "+79990003002", null))
      Thread.sleep(80L)
      assertEquals("Second call must not dial before audio teardown completes", listOf("+79990003001"), dialed)
      assertTrue(engine.ringing.contains(sip2))

      // Release async audio teardown -> onAudioStopped fires -> second call dials immediately!
      releaseAudioStop.countDown()
      assertTrue("Second call did not dial after onAudioStopped", secondDialedLatch.await(3, TimeUnit.SECONDS))
      assertEquals(listOf("+79990003001", "+79990003002"), dialed)
    } finally {
      releaseStart.countDown()
      releaseAudioStop.countDown()
      bridge.stop()
    }
  }

  @Test
  fun retryAfter183EarlyMediaAnd503DoesNotInheritPreviousMediaOrAnswerTimer() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putBoolean("stage1_sip_only", false)
      .putString("own_number", "+79160001122")
      .commit()

    val engine = TestEngine()
    val makeCallCount = AtomicInteger(0)
    val attempt2Placed = CountDownLatch(1)
    val sessionCreated = CountDownLatch(1)
    val sessions = CopyOnWriteArrayList<FakeAudioSession>()

    engine.onMakeCall = { _, _ ->
      val n = makeCallCount.incrementAndGet()
      if (n == 2) attempt2Placed.countDown()
      SipCallHandle(40 + n, n.toLong())
    }

    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.GSM_BRIDGE,
      audioSessionFactory = { rate, gen, statProvider ->
        FakeAudioSession(rate, gen, statProvider).also {
          sessions.add(it)
          sessionCreated.countDown()
        }
      },
      ensureAppOps = {},
      audioStopSettleDelayMsProvider = { 0L },
      gsmDialer = { _, _, _ -> true },
      gsmAnswerer = {},
      gsmRejecter = {},
      gsmHanger = {},
      sipProvisionalTimeoutMs = 5_000L,
      sipAnswerTimeoutMs = 140L,
      sipRetryDelayMs = 20L,
      gsmWatchdogIntervalMs = 0L,
      rtpWatchdogIntervalMs = 0L
    )

    val gsm = fakeCallWithState(Call.STATE_RINGING)
    bridge.start()
    try {
      bridge.onIncomingGsmCall(gsm, "+79994445566")
      val h1 = SipCallHandle(41, 1L)
      // Attempt 1 receives 183 + early media (8000 Hz, slot 2), arming its 140 ms answer timer,
      // then fails with 503 Service Unavailable -> schedules retry attempt 2.
      bridge.onCallProgress(h1, SipCallProgressState.EARLY, 183, "Session Progress")
      bridge.onCallMediaActive(h1, 2, "PCMA", 8000, onHold = false)
      bridge.onCallEnded(SipCallEndInfo(h1, 503, "Service Unavailable"))

      assertTrue("Retry attempt 2 was not placed", attempt2Placed.await(3, TimeUnit.SECONDS))
      val h2 = SipCallHandle(42, 2L)

      // Attempt 2 receives 180 Ringing; wait past attempt 1's 140 ms answer timer!
      // Attempt 1's stale timer MUST NOT tear down attempt 2.
      Thread.sleep(60L)
      bridge.onCallProgress(h2, SipCallProgressState.EARLY, 180, "Ringing")
      Thread.sleep(100L)
      assertEquals("Attempt 1 answer timer tore down attempt 2", BridgeState.SIP_RINGING, bridge.bridgeState)

      // Attempt 2 sends 200 OK BEFORE its own onCallMediaActive arrives.
      // Because resetSipLeg() cleared attempt 1's early media, audio MUST NOT start yet!
      bridge.onCallProgress(h2, SipCallProgressState.CONFIRMED, 200, "OK")
      setFakeCallState(gsm, Call.STATE_ACTIVE)
      bridge.onGsmCallActive(gsm)
      Thread.sleep(60L)
      assertEquals("Must NOT start GsmAudioSession using stale attempt-1 8000 Hz media", 0, sessions.size)

      // Now attempt 2's real media arrives at 16000 Hz -> audio starts with attempt 2's 16000 Hz!
      bridge.onCallMediaActive(h2, 5, "G722", 16000, onHold = false)
      assertTrue(
        "GsmAudioSession did not start after attempt 2 media arrived",
        sessionCreated.await(3, TimeUnit.SECONDS)
      )
      assertEquals(1, sessions.size)
      assertEquals(16000, sessions[0].portRateHz)
      assertEquals(2, sessions[0].generation)
    } finally {
      bridge.stop()
    }
  }

  @Test
  fun earlyGsmDisconnectingWithoutCauseWaitsForDisconnectedCauseAndFallsBackTo480OnGraceTimeout() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putBoolean("stage1_sip_only", false).commit()

    val engine = TestEngine()
    val currentCause = AtomicReference<DisconnectCause?>(null)
    val firstCallIdleLatch = CountDownLatch(1)
    val fallbackRejectedLatch = CountDownLatch(1)

    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.TONE,
      gsmDialer = { _, _, _ -> true },
      gsmAnswerer = {},
      gsmRejecter = {},
      gsmHanger = {},
      disconnectCauseProvider = { currentCause.get() },
      gsmDisconnectCauseGraceMs = 90L,
      gsmWatchdogIntervalMs = 0L,
      rtpWatchdogIntervalMs = 0L
    )
    bridge.listener = object : BridgeListener {
      override fun onStateChanged(state: BridgeState, info: String) {
        if (state == BridgeState.IDLE) {
          if (info.contains("cause grace timeout")) {
            fallbackRejectedLatch.countDown()
          } else {
            firstCallIdleLatch.countDown()
          }
        }
      }

      override fun onError(error: String) = throw AssertionError(error)
      override fun onRtpStats(stats: String) = Unit
    }

    val hWaitBusy = SipCallHandle(1, 501)
    val gsm1 = fakeCallWithState(Call.STATE_DIALING)
    val hGraceFallback = SipCallHandle(2, 502)
    val gsm2 = fakeCallWithState(Call.STATE_DIALING)

    bridge.start()
    try {
      // Case 1: STATE_DISCONNECTING arrives with cause == null -> waits briefly, then
      // STATE_DISCONNECTED brings BUSY -> replies 486 instead of premature 480!
      bridge.onIncomingCall(SipIncomingInvite(hWaitBusy, "", "", "+79990005001", null))
      bridge.onGsmCallStateChanged(gsm1, Call.STATE_DIALING)
      bridge.onGsmCallStateChanged(gsm1, Call.STATE_DISCONNECTING)
      Thread.sleep(30L)
      assertTrue("Must not send premature 480 while waiting for DisconnectCause", engine.rejected.isEmpty())

      currentCause.set(DisconnectCause(DisconnectCause.BUSY, null, null, "USER_BUSY"))
      bridge.onGsmCallStateChanged(gsm1, Call.STATE_DISCONNECTED)
      assertTrue("First call did not reach IDLE after STATE_DISCONNECTED", firstCallIdleLatch.await(3, TimeUnit.SECONDS))
      assertEquals(listOf(hWaitBusy to 486), engine.rejected)

      // Case 2: STATE_DISCONNECTING arrives with cause == null and STATE_DISCONNECTED never comes ->
      // grace timer expires and falls back to 480 Temporarily Unavailable.
      currentCause.set(null)
      bridge.onIncomingCall(SipIncomingInvite(hGraceFallback, "", "", "+79990005002", null))
      bridge.onGsmCallStateChanged(gsm2, Call.STATE_DIALING)
      bridge.onGsmCallStateChanged(gsm2, Call.STATE_DISCONNECTING)
      assertTrue("Grace fallback to 480 did not fire", fallbackRejectedLatch.await(3, TimeUnit.SECONDS))
      assertEquals(listOf(hWaitBusy to 486, hGraceFallback to 480), engine.rejected)
    } finally {
      bridge.stop()
    }
  }

  @Test
  fun rawInviteWithXGsmForwardMmiCodeParsedAndRejectedWith403Forbidden() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putBoolean("stage1_sip_only", false).commit()

    val engine = TestEngine()
    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.TONE,
      gsmDialer = { _, _, _ -> throw AssertionError("MMI code must never be dialed") },
      gsmWatchdogIntervalMs = 0L,
      rtpWatchdogIntervalMs = 0L
    )

    val rawMmiInvite = """
      INVITE sip:gateway@172.16.10.113:5160 SIP/2.0
      From: <sip:7378@172.16.10.113>;tag=abc
      To: <sip:gateway@172.16.10.113>
      X-GSM-Forward: *100#

    """.trimIndent()
    val parsed = SipHeaderParser.parseIncomingInvite(rawMmiInvite, ownSipUsername = "gateway")
    val handle = SipCallHandle(1, 601)

    bridge.start()
    try {
      bridge.onIncomingCall(
        SipIncomingInvite(
          handle = handle,
          rawSipMessage = rawMmiInvite,
          sourceAddress = "172.16.10.113:5160",
          destinationNumber = parsed.destinationNumber,
          outboundCallerId = parsed.outboundCallerId,
          isMmiCode = parsed.isMmiCode
        )
      )
    } finally {
      bridge.stop()
    }

    assertEquals(listOf(handle to 403), engine.rejected)
  }

  @Test
  fun mohPacketsDuringRemoteHoldDoNotExtendPostResumeRtpInactivityTimeout() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putBoolean("stage1_sip_only", false).commit()

    val clock = AtomicLong(1_000L)
    val rxPkts = AtomicLong(50L)
    val tornDownLatch = CountDownLatch(1)
    val engine = TestEngine()
    engine.onStreamStats = {
      SipStreamStats(
        rxPackets = rxPkts.get(),
        txPackets = 50L,
        rxLoss = 0L,
        jitterMeanMs = 1,
        jbSizeFrames = 2,
        jbAvgDelayMs = 40
      )
    }

    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.TONE,
      gsmDialer = { _, _, _ -> true },
      gsmAnswerer = {},
      gsmRejecter = {},
      gsmHanger = {},
      nowMsProvider = { clock.get() },
      gsmWatchdogIntervalMs = 0L,
      rtpInactivityTimeoutMs = 30_000L,
      rtpWatchdogIntervalMs = 20L
    )
    bridge.listener = object : BridgeListener {
      override fun onStateChanged(state: BridgeState, info: String) {
        if (state == BridgeState.IDLE && info.contains("RTP inactivity timeout")) {
          tornDownLatch.countDown()
        }
      }

      override fun onError(error: String) = throw AssertionError(error)
      override fun onRtpStats(stats: String) = Unit
    }

    val handle = SipCallHandle(1, 701)
    val gsm = fakeCallWithState(Call.STATE_ACTIVE)
    bridge.start()
    try {
      bridge.onIncomingCall(SipIncomingInvite(handle, "", "", "+79991234567", null))
      bridge.onGsmCallActive(gsm)
      bridge.onCallMediaActive(handle, 2, "PCMA", 8000, onHold = false)
      bridge.onCallProgress(handle, SipCallProgressState.CONFIRMED, 200, "OK")
      Thread.sleep(60L)
      assertEquals(BridgeState.BRIDGED, bridge.bridgeState)

      // Remote puts call on hold and streams MOH (rxPackets climbs 50 -> 200).
      bridge.onCallMediaActive(handle, 2, "PCMA", 8000, onHold = true)
      Thread.sleep(40L)
      rxPkts.set(200L)
      clock.addAndGet(20_000L) // t = 21_000
      Thread.sleep(60L)

      // Remote resumes at t = 21_000; afterwards zero new RTP packets arrive (frozen at 200).
      bridge.onCallMediaActive(handle, 2, "PCMA", 8000, onHold = false)
      Thread.sleep(40L)

      // First post-resume tick at t = 31_000 (+10 s after resume) must NOT mistake MOH 200 > 50 for fresh RTP.
      clock.addAndGet(10_000L) // t = 31_000
      Thread.sleep(60L)
      assertEquals(BridgeState.BRIDGED, bridge.bridgeState)

      // Advance to t = 51_500 (+30.5 s after resume, only +20.5 s after t=31_000) -> MUST tear down now!
      clock.addAndGet(20_500L) // t = 51_500
      assertTrue(
        "MOH packets extended post-resume RTP timeout window",
        tornDownLatch.await(3, TimeUnit.SECONDS)
      )
      assertEquals(listOf(handle), engine.hungUp)
    } finally {
      bridge.stop()
    }
  }

  @Test
  fun preWarmsRecordAudioAppOpsDuringGsmDialingBeforeCallAnswers() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putBoolean("stage1_sip_only", false).commit()

    val engine = TestEngine()
    val appOpsCalls = AtomicInteger(0)
    val appOpsWarmed = CountDownLatch(1)
    val audioStarted = CountDownLatch(1)

    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.GSM_BRIDGE,
      audioSessionFactory = { rate, gen, statProvider ->
        FakeAudioSession(
          portRateHz = rate,
          generation = gen,
          streamStatProvider = statProvider,
          onStartHook = { audioStarted.countDown() }
        )
      },
      ensureAppOps = {
        appOpsCalls.incrementAndGet()
        appOpsWarmed.countDown()
      },
      audioStopSettleDelayMsProvider = { 0L },
      gsmDialer = { _, _, _ -> true },
      gsmAnswerer = {},
      gsmRejecter = {},
      gsmHanger = {},
      gsmWatchdogIntervalMs = 0L,
      rtpWatchdogIntervalMs = 0L
    )

    val handle = SipCallHandle(9, 90)
    val gsmCall = fakeCallWithState(Call.STATE_ACTIVE)

    bridge.start()
    try {
      bridge.onIncomingCall(SipIncomingInvite(handle, "", "", "+79991234567", null))

      // Pre-warm MUST run while GSM is still dialing (before STATE_ACTIVE / 200 OK).
      assertTrue("ensureAppOps was not pre-warmed during GSM_DIALING", appOpsWarmed.await(2, TimeUnit.SECONDS))
      assertEquals(BridgeState.GSM_DIALING, bridge.bridgeState)
      assertEquals(1, appOpsCalls.get())

      // Answering and bridging the same call generation must NOT invoke ensureAppOps a second time.
      bridge.onGsmCallActive(gsmCall)
      bridge.onCallMediaActive(handle, 2, "PCMA", 8000)
      bridge.onCallProgress(handle, SipCallProgressState.CONFIRMED, 200, "OK")

      assertTrue("GsmAudioSession did not start", audioStarted.await(2, TimeUnit.SECONDS))
      assertEquals(1, appOpsCalls.get())
    } finally {
      bridge.stop()
    }
  }

  @Test
  fun failedAudioStartReturningFalseTearsDownBothLegsAndIgnoresLateMedia() {
    val context = RuntimeEnvironment.getApplication()
    // R3-03 regression: if GsmAudioSession.start() returns false, the orchestrator must
    // tear down both SIP and GSM legs, notify error, return to IDLE, and recover audioReady.
    val engine = TestEngine()
    val gsmHangups = CopyOnWriteArrayList<Call>()
    val errors = CopyOnWriteArrayList<String>()
    val idleAfterTeardown = CountDownLatch(1)
    val stopCalls = AtomicInteger(0)

    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.GSM_BRIDGE,
      audioSessionFactory = { _, _, _ ->
        object : GsmAudioSession {
          @Volatile override var listener: GsmAudioEngine.Listener? = null
          @Volatile override var agentMuted: Boolean = false
          @Volatile override var audioDiagEnabled: Boolean = false
          private val stopped = AtomicBoolean(false)

          override fun start(): Boolean {
            listener?.onAudioError("AudioTrack init failed")
            if (stopped.compareAndSet(false, true)) {
              listener?.onAudioStopped()
            }
            return false
          }

          override fun stop() {
            stopCalls.incrementAndGet()
            if (stopped.compareAndSet(false, true)) {
              listener?.onAudioStopped()
            }
          }
        }
      },
      ensureAppOps = {},
      audioStopSettleDelayMsProvider = { 0L },
      gsmDialer = { _, _, _ -> true },
      gsmAnswerer = {},
      gsmRejecter = {},
      gsmHanger = { gsmHangups.add(it) },
      gsmWatchdogIntervalMs = 0L,
      rtpWatchdogIntervalMs = 0L
    )
    bridge.listener = object : BridgeListener {
      override fun onStateChanged(state: BridgeState, info: String) {
        if (state == BridgeState.IDLE && info.contains("GSM audio start failed")) {
          idleAfterTeardown.countDown()
        }
      }
      override fun onError(error: String) {
        errors.add(error)
      }
      override fun onRtpStats(stats: String) = Unit
    }

    val handle = SipCallHandle(10, 100)
    val gsmCall = fakeCallWithState(Call.STATE_ACTIVE)
    bridge.start()
    try {
      bridge.onIncomingCall(SipIncomingInvite(handle, "", "", "+79991234567", null))
      bridge.onGsmCallActive(gsmCall)
      bridge.onCallMediaActive(handle, 2, "PCMA", 8000)
      bridge.onCallProgress(handle, SipCallProgressState.CONFIRMED, 200, "OK")

      assertTrue("Call was not torn down after audio start failure", idleAfterTeardown.await(2, TimeUnit.SECONDS))
      assertEquals(BridgeState.IDLE, bridge.bridgeState)
      assertFalse(bridge.hasActiveOrPendingCall)
      assertEquals(listOf(handle), engine.hungUp)
      assertEquals(1, gsmHangups.size)
      assertTrue("Expected error callback, got $errors", errors.any { it.contains("GSM audio start failed") })
      assertTrue(stopCalls.get() >= 1)

      // Late media callback for the torn-down call must NOT re-bridge.
      bridge.onCallMediaActive(handle, 2, "PCMA", 8000)
      Thread.sleep(80L)
      assertEquals(BridgeState.IDLE, bridge.bridgeState)
    } finally {
      bridge.stop()
    }
  }

  @Test
  fun failedAudioStartThrowingExceptionTearsDownBothLegs() {
    val context = RuntimeEnvironment.getApplication()
    // R3-03 regression: exception thrown by GsmAudioSession.start() must tear down the call.
    val engine = TestEngine()
    val gsmHangups = CopyOnWriteArrayList<Call>()
    val errors = CopyOnWriteArrayList<String>()
    val idleAfterTeardown = CountDownLatch(1)

    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.GSM_BRIDGE,
      audioSessionFactory = { _, _, _ ->
        object : GsmAudioSession {
          @Volatile override var listener: GsmAudioEngine.Listener? = null
          @Volatile override var agentMuted: Boolean = false
          @Volatile override var audioDiagEnabled: Boolean = false
          private val stopped = AtomicBoolean(false)

          override fun start(): Boolean {
            throw IllegalStateException("HAL audio open boom")
          }

          override fun stop() {
            if (stopped.compareAndSet(false, true)) {
              listener?.onAudioStopped()
            }
          }
        }
      },
      ensureAppOps = {},
      audioStopSettleDelayMsProvider = { 0L },
      gsmDialer = { _, _, _ -> true },
      gsmAnswerer = {},
      gsmRejecter = {},
      gsmHanger = { gsmHangups.add(it) },
      gsmWatchdogIntervalMs = 0L,
      rtpWatchdogIntervalMs = 0L
    )
    bridge.listener = object : BridgeListener {
      override fun onStateChanged(state: BridgeState, info: String) {
        if (state == BridgeState.IDLE && info.contains("HAL audio open boom")) {
          idleAfterTeardown.countDown()
        }
      }
      override fun onError(error: String) {
        errors.add(error)
      }
      override fun onRtpStats(stats: String) = Unit
    }

    val handle = SipCallHandle(11, 101)
    val gsmCall = fakeCallWithState(Call.STATE_ACTIVE)
    bridge.start()
    try {
      bridge.onIncomingCall(SipIncomingInvite(handle, "", "", "+79991234568", null))
      bridge.onGsmCallActive(gsmCall)
      bridge.onCallMediaActive(handle, 2, "PCMA", 8000)
      bridge.onCallProgress(handle, SipCallProgressState.CONFIRMED, 200, "OK")

      assertTrue("Call was not torn down after start() exception", idleAfterTeardown.await(2, TimeUnit.SECONDS))
      assertEquals(BridgeState.IDLE, bridge.bridgeState)
      assertEquals(listOf(handle), engine.hungUp)
      assertEquals(1, gsmHangups.size)
      assertTrue(errors.any { it.contains("HAL audio open boom") })
    } finally {
      bridge.stop()
    }
  }

  @Test
  fun pendingIncomingGsmDuringHalDrainCountsAsActiveAndIsRejectedOnStop() {
    val context = RuntimeEnvironment.getApplication()
    // R3-05 regression: an incoming GSM call queued while audio HAL is draining must make
    // hasActiveOrPendingCall == true (preventing disruptive INI reload) and must be rejected on stop().
    val engine = TestEngine()
    val stopGate = CountDownLatch(1)
    val gsmRejected = CopyOnWriteArrayList<Call>()
    val audioStarted = CountDownLatch(1)

    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.GSM_BRIDGE,
      audioSessionFactory = { rate, gen, statProvider ->
        AsyncStopFakeAudioSession(
          portRateHz = rate,
          generation = gen,
          streamStatProvider = statProvider,
          onStartHook = { audioStarted.countDown() },
          stopGate = stopGate
        )
      },
      ensureAppOps = {},
      audioStopSettleDelayMsProvider = { 5_000L },
      audioFlingerDumpProvider = { TELEPHONY_TX_BUSY_DUMP },
      gsmDialer = { _, _, _ -> true },
      gsmAnswerer = {},
      gsmRejecter = { gsmRejected.add(it) },
      gsmHanger = {},
      gsmWatchdogIntervalMs = 0L,
      rtpWatchdogIntervalMs = 0L
    )

    val firstHandle = SipCallHandle(12, 102)
    val firstGsm = fakeCallWithState(Call.STATE_ACTIVE)
    val secondRingingGsm = fakeCallWithState(Call.STATE_RINGING)

    bridge.start()
    try {
      // Complete first call so audioReady becomes false while AsyncStopFakeAudioSession is stopping.
      bridge.onIncomingCall(SipIncomingInvite(firstHandle, "", "", "+79991234567", null))
      bridge.onGsmCallActive(firstGsm)
      bridge.onCallMediaActive(firstHandle, 2, "PCMA", 8000)
      bridge.onCallProgress(firstHandle, SipCallProgressState.CONFIRMED, 200, "OK")
      assertTrue(audioStarted.await(2, TimeUnit.SECONDS))

      bridge.onCallEnded(SipCallEndInfo(firstHandle, 200, "BYE"))
      val deadline = System.currentTimeMillis() + 2_000L
      while (bridge.bridgeState != BridgeState.IDLE && System.currentTimeMillis() < deadline) {
        Thread.sleep(10L)
      }
      assertEquals(BridgeState.IDLE, bridge.bridgeState)
      assertFalse(bridge.hasActiveOrPendingCall)

      // Second incoming GSM call arrives while HAL drain is still in progress.
      bridge.onIncomingGsmCall(secondRingingGsm, "+79160001122")
      val waitBusy = System.currentTimeMillis() + 2_000L
      while (!bridge.hasActiveOrPendingCall && System.currentTimeMillis() < waitBusy) {
        Thread.sleep(10L)
      }
      assertEquals(BridgeState.IDLE, bridge.bridgeState)
      assertTrue("Pending incoming GSM call must be treated as active/busy", bridge.hasActiveOrPendingCall)

      // Stopping orchestrator (e.g. service shutdown) must reject the pending call cleanly.
      bridge.stop()
      assertEquals("Pending incoming GSM call must be rejected on stop()", 1, gsmRejected.size)
      assertEquals(secondRingingGsm, gsmRejected.single())
      assertFalse(bridge.hasActiveOrPendingCall)
    } finally {
      stopGate.countDown()
      bridge.stop()
    }
  }

  @Test
  fun pendingIncomingGsmEndingDuringHalDrainNotifiesIdle() {
    val context = RuntimeEnvironment.getApplication()
    // R3-05 regression: if a pending incoming GSM call ends before HAL drain completes,
    // hasActiveOrPendingCall clears and IDLE is broadcast so deferred INI reloads can flush.
    val engine = TestEngine()
    val stopGate = CountDownLatch(1)
    val audioStarted = CountDownLatch(1)
    val pendingEndedIdle = CountDownLatch(1)

    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.GSM_BRIDGE,
      audioSessionFactory = { rate, gen, statProvider ->
        AsyncStopFakeAudioSession(
          portRateHz = rate,
          generation = gen,
          streamStatProvider = statProvider,
          onStartHook = { audioStarted.countDown() },
          stopGate = stopGate
        )
      },
      ensureAppOps = {},
      audioStopSettleDelayMsProvider = { 5_000L },
      audioFlingerDumpProvider = { TELEPHONY_TX_BUSY_DUMP },
      gsmDialer = { _, _, _ -> true },
      gsmAnswerer = {},
      gsmRejecter = {},
      gsmHanger = {},
      gsmWatchdogIntervalMs = 0L,
      rtpWatchdogIntervalMs = 0L
    )
    bridge.listener = object : BridgeListener {
      override fun onStateChanged(state: BridgeState, info: String) {
        if (state == BridgeState.IDLE && info.contains("Pending incoming GSM call ended")) {
          pendingEndedIdle.countDown()
        }
      }
      override fun onError(error: String) = Unit
      override fun onRtpStats(stats: String) = Unit
    }

    val firstHandle = SipCallHandle(13, 103)
    val firstGsm = fakeCallWithState(Call.STATE_ACTIVE)
    val secondRingingGsm = fakeCallWithState(Call.STATE_RINGING)

    bridge.start()
    try {
      bridge.onIncomingCall(SipIncomingInvite(firstHandle, "", "", "+79991234567", null))
      bridge.onGsmCallActive(firstGsm)
      bridge.onCallMediaActive(firstHandle, 2, "PCMA", 8000)
      bridge.onCallProgress(firstHandle, SipCallProgressState.CONFIRMED, 200, "OK")
      assertTrue(audioStarted.await(2, TimeUnit.SECONDS))

      bridge.onCallEnded(SipCallEndInfo(firstHandle, 200, "BYE"))
      val deadline = System.currentTimeMillis() + 2_000L
      while (bridge.bridgeState != BridgeState.IDLE && System.currentTimeMillis() < deadline) {
        Thread.sleep(10L)
      }

      bridge.onIncomingGsmCall(secondRingingGsm, "+79160001122")
      val waitBusy = System.currentTimeMillis() + 2_000L
      while (!bridge.hasActiveOrPendingCall && System.currentTimeMillis() < waitBusy) {
        Thread.sleep(10L)
      }
      assertTrue(bridge.hasActiveOrPendingCall)

      bridge.onGsmCallEnded(secondRingingGsm)
      assertTrue("Expected IDLE notification when pending GSM call ended", pendingEndedIdle.await(2, TimeUnit.SECONDS))
      assertFalse(bridge.hasActiveOrPendingCall)
    } finally {
      stopGate.countDown()
      bridge.stop()
    }
  }

  @Test
  fun fatalAudioWorkerErrorDuringBridgedCallTearsDownBothLegsAndLateErrorDoesNotAffectNextCall() {
    // R4-03 regression: terminal audio worker error (e.g. AudioTrack.play() exception after start())
    // must tear down both SIP and GSM legs instead of leaving the call stuck in BRIDGED;
    // a late error callback from the old session must never affect a subsequent call.
    val context = RuntimeEnvironment.getApplication()
    val engine = TestEngine()
    val sessions = CopyOnWriteArrayList<FakeAudioSession>()
    val firstStarted = CountDownLatch(1)
    val secondStarted = CountDownLatch(1)
    val gsmHungUp = CopyOnWriteArrayList<Call>()
    val errors = CopyOnWriteArrayList<String>()
    val firstIdle = CountDownLatch(1)
    val firstBridged = AtomicBoolean(false)

    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.GSM_BRIDGE,
      stage1SipOnlyProvider = { false },
      ensureAppOps = {},
      audioStopSettleDelayMsProvider = { 0L },
      gsmDialer = { _, _, _ -> true },
      gsmHanger = { call -> gsmHungUp.add(call) },
      audioSessionFactory = { rate, gen, statProvider ->
        FakeAudioSession(
          portRateHz = rate,
          generation = gen,
          streamStatProvider = statProvider,
          onStartHook = {
            if (sessions.size == 1) firstStarted.countDown() else secondStarted.countDown()
          }
        ).also { sessions.add(it) }
      }
    )
    bridge.listener = object : BridgeListener {
      override fun onStateChanged(state: BridgeState, info: String) {
        if (state == BridgeState.BRIDGED) firstBridged.set(true)
        if (state == BridgeState.IDLE && firstBridged.get()) firstIdle.countDown()
      }

      override fun onError(error: String) {
        errors.add(error)
      }

      override fun onRtpStats(stats: String) = Unit
    }

    val h1 = SipCallHandle(1, 1)
    val gsm1 = fakeCallWithState(Call.STATE_ACTIVE)
    val h2 = SipCallHandle(2, 2)
    val gsm2 = fakeCallWithState(Call.STATE_ACTIVE)

    bridge.start()
    try {
      // Call 1 reaches BRIDGED and audio session 1 starts successfully.
      bridge.onIncomingCall(SipIncomingInvite(h1, "", "", "+79991112233", null))
      bridge.onGsmCallActive(gsm1)
      bridge.onCallMediaActive(h1, 2, "PCMA", 8000)
      bridge.onCallProgress(h1, SipCallProgressState.CONFIRMED, 200, "OK")
      assertTrue("First audio session did not start", firstStarted.await(2, TimeUnit.SECONDS))
      assertEquals(BridgeState.BRIDGED, bridge.bridgeState)

      // Fatal playback worker failure fires onAudioError while call is BRIDGED.
      val session1 = sessions[0]
      session1.listener?.onAudioError("AudioTrack.play failed: start() status -38")

      assertTrue("Call 1 did not tear down to IDLE after fatal audio error", firstIdle.await(2, TimeUnit.SECONDS))
      assertEquals(listOf(h1), engine.hungUp)
      assertEquals(listOf(gsm1), gsmHungUp)
      assertTrue("Expected onError notification", errors.any { it.contains("AudioTrack.play failed") })
      assertTrue("Audio session 1 must be stopped", session1.stopCount.get() >= 1)

      // Call 2 reaches BRIDGED.
      bridge.onIncomingCall(SipIncomingInvite(h2, "", "", "+79994445566", null))
      bridge.onGsmCallActive(gsm2)
      bridge.onCallMediaActive(h2, 3, "PCMA", 8000)
      bridge.onCallProgress(h2, SipCallProgressState.CONFIRMED, 200, "OK")
      assertTrue("Second audio session did not start", secondStarted.await(2, TimeUnit.SECONDS))
      assertEquals(BridgeState.BRIDGED, bridge.bridgeState)

      // Late error callback from old session 1 must NOT tear down or disturb call 2.
      val errCountBefore = errors.size
      session1.listener?.onAudioError("late error from previous session")
      Thread.sleep(60L)
      assertEquals(BridgeState.BRIDGED, bridge.bridgeState)
      assertEquals(listOf(h1), engine.hungUp)
      assertEquals(listOf(gsm1), gsmHungUp)
      assertEquals(errCountBefore, errors.size)
    } finally {
      bridge.stop()
    }
  }

  @Test
  fun mediaConnectFailurePreBridgeAndMidCallTearsDownBothLegsInsteadOfHolding() {
    // R4-04 regression: PJMEDIA conference connect failure must be handled distinctly from
    // SDP hold (onCallMediaInactive) and tear down both legs both before BRIDGED and during BRIDGED.
    val context = RuntimeEnvironment.getApplication()
    val engine = TestEngine()
    val gsmHungUp = CopyOnWriteArrayList<Call>()
    val errors = CopyOnWriteArrayList<String>()
    val idleEvents = AtomicInteger(0)
    val firstIdle = CountDownLatch(1)
    val secondIdle = CountDownLatch(1)
    val secondAudioStarted = CountDownLatch(1)

    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.GSM_BRIDGE,
      stage1SipOnlyProvider = { false },
      ensureAppOps = {},
      audioStopSettleDelayMsProvider = { 0L },
      gsmDialer = { _, _, _ -> true },
      gsmHanger = { call -> gsmHungUp.add(call) },
      audioSessionFactory = { rate, gen, statProvider ->
        FakeAudioSession(rate, gen, statProvider, onStartHook = { secondAudioStarted.countDown() })
      }
    )
    bridge.listener = object : BridgeListener {
      override fun onStateChanged(state: BridgeState, info: String) {
        if (state == BridgeState.IDLE) {
          val n = idleEvents.incrementAndGet()
          if (n == 1) firstIdle.countDown()
          if (n == 2) secondIdle.countDown()
        }
      }

      override fun onError(error: String) {
        errors.add(error)
      }

      override fun onRtpStats(stats: String) = Unit
    }

    val h1 = SipCallHandle(1, 1)
    val gsm1 = fakeCallWithState(Call.STATE_ACTIVE)
    val h2 = SipCallHandle(2, 2)
    val gsm2 = fakeCallWithState(Call.STATE_ACTIVE)

    bridge.start()
    try {
      // Case A: conference connect fails AFTER both legs answered, BEFORE reaching BRIDGED.
      bridge.onIncomingCall(SipIncomingInvite(h1, "", "", "+79991112233", null))
      bridge.onGsmCallActive(gsm1)
      bridge.onCallProgress(h1, SipCallProgressState.CONFIRMED, 200, "OK")
      bridge.onCallMediaConnectFailed(h1, "PJMEDIA conference connect failed (1->4 status=70004)")

      assertTrue("Pre-bridge media connect failure did not tear down to IDLE", firstIdle.await(2, TimeUnit.SECONDS))
      assertEquals(listOf(h1), engine.hungUp)
      assertEquals(listOf(gsm1), gsmHungUp)
      assertTrue(errors.any { it.contains("PJMEDIA conference connect failed") })

      // Case B: already BRIDGED call hits conference connect failure during re-INVITE renegotiation.
      bridge.onIncomingCall(SipIncomingInvite(h2, "", "", "+79994445566", null))
      bridge.onGsmCallActive(gsm2)
      bridge.onCallMediaActive(h2, 5, "PCMA", 8000)
      bridge.onCallProgress(h2, SipCallProgressState.CONFIRMED, 200, "OK")
      assertTrue(secondAudioStarted.await(2, TimeUnit.SECONDS))
      assertEquals(BridgeState.BRIDGED, bridge.bridgeState)

      // Stale handle h1 must be ignored.
      bridge.onCallMediaConnectFailed(h1, "stale connect error")
      Thread.sleep(40L)
      assertEquals(BridgeState.BRIDGED, bridge.bridgeState)

      // Active handle h2 connect failure tears down immediately (does NOT stay in BRIDGED as hold).
      bridge.onCallMediaConnectFailed(h2, "PJMEDIA conference connect failed (1->5 status=70004)")
      assertTrue("Mid-call media connect failure did not tear down to IDLE", secondIdle.await(2, TimeUnit.SECONDS))
      assertEquals(listOf(h1, h2), engine.hungUp)
      assertEquals(listOf(gsm1, gsm2), gsmHungUp)
    } finally {
      bridge.stop()
    }
  }

  @Test
  fun audioDiagFlagPropagatesToInitialAndLiveAudioSessions() {
    // R4-08 regression: setAudioDiagEnabled() updates both the active GsmAudioSession live
    // and the initial flag of subsequent sessions.
    val context = RuntimeEnvironment.getApplication()
    val engine = TestEngine()
    val sessions = CopyOnWriteArrayList<FakeAudioSession>()
    val firstStarted = CountDownLatch(1)
    val secondStarted = CountDownLatch(1)
    val firstIdle = CountDownLatch(1)
    val bridgedOnce = AtomicBoolean(false)

    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.GSM_BRIDGE,
      initialAudioDiag = false,
      stage1SipOnlyProvider = { false },
      ensureAppOps = {},
      audioStopSettleDelayMsProvider = { 0L },
      gsmDialer = { _, _, _ -> true },
      audioSessionFactory = { rate, gen, statProvider ->
        FakeAudioSession(
          portRateHz = rate,
          generation = gen,
          streamStatProvider = statProvider,
          onStartHook = {
            if (sessions.size == 1) firstStarted.countDown() else secondStarted.countDown()
          }
        ).also { sessions.add(it) }
      }
    )
    bridge.listener = object : BridgeListener {
      override fun onStateChanged(state: BridgeState, info: String) {
        if (state == BridgeState.BRIDGED) bridgedOnce.set(true)
        if (state == BridgeState.IDLE && bridgedOnce.get()) firstIdle.countDown()
      }

      override fun onError(error: String) = throw AssertionError(error)
      override fun onRtpStats(stats: String) = Unit
    }

    val h1 = SipCallHandle(1, 1)
    val gsm1 = fakeCallWithState(Call.STATE_ACTIVE)
    val h2 = SipCallHandle(2, 2)
    val gsm2 = fakeCallWithState(Call.STATE_ACTIVE)

    bridge.start()
    try {
      bridge.onIncomingCall(SipIncomingInvite(h1, "", "", "+79991112233", null))
      bridge.onGsmCallActive(gsm1)
      bridge.onCallMediaActive(h1, 2, "PCMA", 8000)
      bridge.onCallProgress(h1, SipCallProgressState.CONFIRMED, 200, "OK")
      assertTrue(firstStarted.await(2, TimeUnit.SECONDS))
      assertFalse(sessions[0].audioDiagEnabled)

      // Toggle live mid-call.
      bridge.setAudioDiagEnabled(true)
      assertTrue(sessions[0].audioDiagEnabled)

      // End call 1 and start call 2 -> inherits updated audioDiagEnabled=true.
      bridge.onCallEnded(SipCallEndInfo(h1, 200, "BYE"))
      assertTrue(firstIdle.await(2, TimeUnit.SECONDS))

      bridge.onIncomingCall(SipIncomingInvite(h2, "", "", "+79994445566", null))
      bridge.onGsmCallActive(gsm2)
      bridge.onCallMediaActive(h2, 3, "PCMA", 8000)
      bridge.onCallProgress(h2, SipCallProgressState.CONFIRMED, 200, "OK")
      assertTrue(secondStarted.await(2, TimeUnit.SECONDS))
      assertTrue(sessions[1].audioDiagEnabled)

      bridge.setAudioDiagEnabled(false)
      assertFalse(sessions[1].audioDiagEnabled)
    } finally {
      bridge.stop()
    }
  }

  private class AsyncStopFakeAudioSession(
    val portRateHz: Int,
    val generation: Int,
    val streamStatProvider: () -> String?,
    private val onStartHook: () -> Unit = {},
    private val stopGate: CountDownLatch
  ) : GsmAudioSession {
    @Volatile
    override var listener: GsmAudioEngine.Listener? = null

    @Volatile
    override var agentMuted: Boolean = false

    @Volatile
    override var audioDiagEnabled: Boolean = false

    private val stopped = AtomicBoolean(false)

    override fun start(): Boolean {
      onStartHook()
      if (stopped.get()) return false
      listener?.onAudioStarted()
      return true
    }

    override fun stop() {
      if (stopped.compareAndSet(false, true)) {
        Thread({
          stopGate.await(5, TimeUnit.SECONDS)
          listener?.onAudioStopped()
        }, "Test-AsyncAudioStop").start()
      }
    }
  }

  @Test
  fun gsmDisconnectHangsUpSipBeforeStoppingAudioSession() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putBoolean("stage1_sip_only", false).commit()

    val eventsOrder = CopyOnWriteArrayList<String>()
    val tornDownLatch = CountDownLatch(1)
    val audioStartedLatch = CountDownLatch(1)
    val engine = TestEngine()
    engine.onHangup = {
      eventsOrder.add("SIP_HANGUP")
    }

    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.GSM_BRIDGE,
      audioSessionFactory = { rate, gen, statProvider ->
        FakeAudioSession(
          portRateHz = rate,
          generation = gen,
          streamStatProvider = statProvider,
          onStartHook = { audioStartedLatch.countDown() },
          onStopHook = { eventsOrder.add("AUDIO_STOP") }
        )
      },
      ensureAppOps = {},
      audioStopSettleDelayMsProvider = { 0L },
      gsmDialer = { _, _, _ -> true },
      gsmAnswerer = {},
      gsmRejecter = {},
      gsmHanger = {},
      gsmWatchdogIntervalMs = 0L,
      rtpWatchdogIntervalMs = 0L
    )
    bridge.listener = object : BridgeListener {
      override fun onStateChanged(state: BridgeState, info: String) {
        if (state == BridgeState.IDLE && info.contains("disconnected")) {
          tornDownLatch.countDown()
        }
      }

      override fun onError(error: String) = throw AssertionError(error)
      override fun onRtpStats(stats: String) = Unit
    }

    val handle = SipCallHandle(1, 91)
    val gsm = fakeCallWithState(Call.STATE_ACTIVE)
    bridge.start()
    try {
      bridge.onIncomingCall(SipIncomingInvite(handle, "", "", "+79991234567", null))
      bridge.onGsmCallActive(gsm)
      bridge.onCallMediaActive(handle, 2, "PCMA", 8000)
      bridge.onCallProgress(handle, SipCallProgressState.CONFIRMED, 200, "OK")
      assertTrue("Audio session did not start", audioStartedLatch.await(2, TimeUnit.SECONDS))

      setFakeCallState(gsm, Call.STATE_DISCONNECTED)
      bridge.onGsmCallStateChanged(gsm, Call.STATE_DISCONNECTED)
      assertTrue("Call did not tear down", tornDownLatch.await(2, TimeUnit.SECONDS))
    } finally {
      bridge.stop()
    }

    assertEquals(listOf("SIP_HANGUP", "AUDIO_STOP"), eventsOrder)
    assertEquals(listOf(handle), engine.hungUp)
  }

  @Test
  fun defaultAudioFlingerDumpCommandUsesBoundedDumpsysTimeoutShorterThanRootShellTimeout() {
    val cmd = PjCallOrchestrator.AUDIO_FLINGER_DUMP_CMD
    assertTrue(
      "Expected kernel SIGKILL timeout around dumpsys -t 1 in '$cmd'",
      cmd.contains("timeout -s KILL 2 dumpsys -t 1 media.audio_flinger </dev/null 2>&1")
    )
    assertTrue(
      "Expected POSIX kill -9 fallback in '$cmd'",
      cmd.contains("kill -9") && cmd.contains("dumpsys -t 1 media.audio_flinger </dev/null 2>&1")
    )
    assertTrue(
      "Expected trailing '; echo' newline guard for RootShell marker in '$cmd'",
      cmd.endsWith("; echo")
    )
    assertTrue(
      "RootShell timeout (${PjCallOrchestrator.AUDIO_FLINGER_DUMP_TIMEOUT_MS}ms) must safely exceed 2s SIGKILL cap",
      PjCallOrchestrator.AUDIO_FLINGER_DUMP_TIMEOUT_MS >= 5_000L
    )
  }

  @Test
  fun halDrainSurfacesDumpTimeoutDiagnosticWhenNoOutputThreadsReturned() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putBoolean("stage1_sip_only", false).commit()

    val engine = TestEngine()
    val logs = CopyOnWriteArrayList<String>()
    val audioStartedLatch = CountDownLatch(1)
    val drainTimeoutLogLatch = CountDownLatch(1)

    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.GSM_BRIDGE,
      audioSessionFactory = { rate, gen, statProvider ->
        FakeAudioSession(
          portRateHz = rate,
          generation = gen,
          streamStatProvider = statProvider,
          onStartHook = { audioStartedLatch.countDown() }
        )
      },
      ensureAppOps = {},
      audioStopSettleDelayMsProvider = { 90L },
      audioFlingerDumpProvider = {
        "\n*** SERVICE 'media.audio_flinger' DUMP TIMEOUT (1000ms) EXPIRED ***\n"
      },
      gsmDialer = { _, _, _ -> true },
      gsmAnswerer = {},
      gsmRejecter = {},
      gsmHanger = {},
      halDrainPollIntervalMs = 10L,
      gsmWatchdogIntervalMs = 0L,
      rtpWatchdogIntervalMs = 0L
    )
    bridge.logListener = { msg ->
      logs.add(msg)
      if (msg.contains("Audio HAL TELEPHONY_TX drain timed out")) {
        drainTimeoutLogLatch.countDown()
      }
    }

    val handle = SipCallHandle(1, 95)
    val gsm = fakeCallWithState(Call.STATE_ACTIVE)
    bridge.start()
    try {
      bridge.onIncomingCall(SipIncomingInvite(handle, "", "", "+79991234567", null))
      bridge.onGsmCallActive(gsm)
      bridge.onCallMediaActive(handle, 2, "PCMA", 8000)
      bridge.onCallProgress(handle, SipCallProgressState.CONFIRMED, 200, "OK")
      assertTrue("Audio session did not start", audioStartedLatch.await(2, TimeUnit.SECONDS))

      bridge.onCallEnded(SipCallEndInfo(handle, 200, "BYE"))
      assertTrue("Drain timeout log did not fire", drainTimeoutLogLatch.await(2, TimeUnit.SECONDS))
    } finally {
      bridge.stop()
    }

    val timeoutLine = logs.firstOrNull { it.contains("Audio HAL TELEPHONY_TX drain timed out") }
    assertTrue("Expected timeout log line", timeoutLine != null)
    assertTrue("Expected no-output-threads diagnostic in '$timeoutLine'", timeoutLine!!.contains("dump=no-output-threads"))
    assertTrue("Expected DUMP TIMEOUT detail in '$timeoutLine'", timeoutLine.contains("DUMP TIMEOUT"))
  }

  @Test
  fun incomingSipAndGsmCallsCancelPendingDiallerWaitingOnAudioHalDrain() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putBoolean("stage1_sip_only", false).commit()

    val engine = TestEngine()
    val dialedDestinations = CopyOnWriteArrayList<String>()
    val firstAudioStarted = CountDownLatch(1)
    val dumpRef = AtomicReference(TELEPHONY_TX_BUSY_DUMP)
    val drainPolls = AtomicInteger(0)
    val firstDrainPollReached = CountDownLatch(1)
    val sipDialedAfterDrain = CountDownLatch(1)
    val stateInfos = CopyOnWriteArrayList<String>()

    val bridge = PjCallOrchestrator(
      context = context,
      sipEngine = engine,
      audioMode = Stage1AudioMode.GSM_BRIDGE,
      audioSessionFactory = { rate, gen, statProvider ->
        FakeAudioSession(
          portRateHz = rate,
          generation = gen,
          streamStatProvider = statProvider,
          onStartHook = { firstAudioStarted.countDown() }
        )
      },
      ensureAppOps = {},
      audioStopSettleDelayMsProvider = { 500L },
      audioFlingerDumpProvider = {
        drainPolls.incrementAndGet()
        firstDrainPollReached.countDown()
        dumpRef.get()
      },
      gsmDialer = { dst, _, _ ->
        dialedDestinations.add(dst)
        if (dst == "+79005556677") sipDialedAfterDrain.countDown()
        true
      },
      gsmAnswerer = {},
      gsmRejecter = {},
      gsmHanger = {},
      halDrainPollIntervalMs = 20L,
      audioReadyWaitTimeoutMs = 5_000L,
      gsmWatchdogIntervalMs = 0L,
      rtpWatchdogIntervalMs = 0L
    )
    bridge.listener = object : BridgeListener {
      override fun onStateChanged(state: BridgeState, info: String) {
        stateInfos.add(info)
      }

      override fun onError(error: String) = throw AssertionError(error)
      override fun onRtpStats(stats: String) = Unit
    }

    bridge.start()
    try {
      // Establish and tear down a first call so audioReady becomes false while HAL drains.
      val firstSip = SipCallHandle(1, 1)
      val firstGsm = fakeCallWithState(Call.STATE_ACTIVE)
      bridge.onIncomingCall(SipIncomingInvite(firstSip, "", "", "+79001110000", null))
      bridge.onGsmCallActive(firstGsm)
      bridge.onCallMediaActive(firstSip, 2, "PCMA", 8000)
      bridge.onCallProgress(firstSip, SipCallProgressState.CONFIRMED, 200, "OK")
      assertTrue("First audio session did not start", firstAudioStarted.await(3, TimeUnit.SECONDS))

      bridge.onCallEnded(SipCallEndInfo(firstSip, 200, "BYE"))
      assertTrue("HAL drain poll did not start", firstDrainPollReached.await(3, TimeUnit.SECONDS))

      // Queue a local dialler call while HAL is still busy (audioReady == false).
      bridge.initiateDiallerCall("+79009998877")

      // Incoming SIP INVITE arrives while dialler is pending: it must cancel pendingDialNumber
      // and take priority cleanly without leaving pendingDialNumber dangling.
      val secondSip = SipCallHandle(2, 2)
      bridge.onIncomingCall(SipIncomingInvite(secondSip, "", "", "+79005556677", null))

      // Let HAL drain complete: ONLY the incoming SIP destination must be dialed, never the dialler!
      dumpRef.set(TELEPHONY_TX_STANDBY_DUMP)
      assertTrue("Pending incoming SIP call should dial once HAL drains", sipDialedAfterDrain.await(3, TimeUnit.SECONDS))

      assertTrue(
        "Expected cancellation state notice, got $stateInfos",
        stateInfos.any { it.contains("Dialler call cancelled: incoming call") }
      )
      assertTrue(
        "Cancelled dialler number must never be dialed: $dialedDestinations",
        !dialedDestinations.contains("+79009998877")
      )
      assertEquals(listOf("+79001110000", "+79005556677"), dialedDestinations)
    } finally {
      bridge.stop()
    }
  }

  private class FakeAudioSession(
    val portRateHz: Int,
    val generation: Int,
    val streamStatProvider: () -> String?,
    private val onStartHook: () -> Unit = {},
    private val onStopHook: () -> Unit = {}
  ) : GsmAudioSession {
    @Volatile
    override var listener: GsmAudioEngine.Listener? = null

    @Volatile
    override var agentMuted: Boolean = false

    @Volatile
    override var audioDiagEnabled: Boolean = false

    val startCount = AtomicInteger(0)
    val stopCount = AtomicInteger(0)
    private val stopped = AtomicBoolean(false)

    override fun start(): Boolean {
      startCount.incrementAndGet()
      onStartHook()
      if (stopped.get()) return false
      listener?.onAudioStarted()
      return true
    }

    override fun stop() {
      stopCount.incrementAndGet()
      if (stopped.compareAndSet(false, true)) {
        onStopHook()
        listener?.onAudioStopped()
      }
    }
  }

  private class TestEngine : SipEngine {
    val answered = CopyOnWriteArrayList<SipCallHandle>()
    val ringing = CopyOnWriteArrayList<SipCallHandle>()
    val hungUp = CopyOnWriteArrayList<SipCallHandle>()
    val rejected = CopyOnWriteArrayList<Pair<SipCallHandle, Int>>()
    var onMakeCall: ((targetNumber: String, callerNumber: String?) -> SipCallHandle?)? = null
    var onStreamStats: ((SipCallHandle) -> SipStreamStats?)? = null
    var onHangup: ((SipCallHandle) -> Unit)? = null

    override var listener: SipEngine.Listener? = null
    override val username = "gateway"
    override val serverDomain = "example.org"
    override val isRegistered = true

    override fun answer(handle: SipCallHandle) {
      answered.add(handle)
    }

    override fun hangup(handle: SipCallHandle, statusCode: Int, reason: String) {
      hungUp.add(handle)
      onHangup?.invoke(handle)
    }

    override fun sendRinging(handle: SipCallHandle) {
      ringing.add(handle)
    }

    override fun reject(handle: SipCallHandle, statusCode: Int, reason: String) {
      rejected.add(handle to statusCode)
    }

    override fun makeCall(targetNumber: String, callerNumber: String?): SipCallHandle? =
      onMakeCall?.invoke(targetNumber, callerNumber) ?: error("unexpected outgoing call")

    override fun getCallStreamStats(handle: SipCallHandle): SipStreamStats? =
      onStreamStats?.invoke(handle)
        ?: SipStreamStats(
          rxPackets = 10L,
          txPackets = 10L,
          rxLoss = 0L,
          jitterMeanMs = 2,
          jbSizeFrames = 2,
          jbAvgDelayMs = 40
        )

    override fun start(config: SipConfig) = Unit
    override fun stop() = Unit
    override fun retryRegistrationNow() = Unit
    override fun handleIpChange(newLocalIp: String) = Unit
  }

  companion object {
    private val TELEPHONY_TX_BUSY_DUMP = """
      Output thread 0x7a56780000, name AudioOut_21:
        Output devices: AUDIO_DEVICE_OUT_TELEPHONY_TX
        Blocked in write: yes
        Hal stream dump:
          Standby: no
    """.trimIndent()

    private val TELEPHONY_TX_STANDBY_DUMP = """
      Output thread 0x7a56780000, name AudioOut_21:
        Output devices: AUDIO_DEVICE_OUT_TELEPHONY_TX
        Blocked in write: no
        Hal stream dump:
          Standby: yes
    """.trimIndent()
  }
}
