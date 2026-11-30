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

    override var listener: SipEngine.Listener? = null
    override val username = "gateway"
    override val serverDomain = "example.org"
    override val isRegistered = true

    override fun answer(handle: SipCallHandle) {
      answered.add(handle)
    }

    override fun hangup(handle: SipCallHandle, statusCode: Int, reason: String) {
      hungUp.add(handle)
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
