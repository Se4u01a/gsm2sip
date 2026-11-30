package com.callagent.gateway.pjsip

import android.app.Application
import android.content.Context
import android.telecom.Call
import com.callagent.gateway.sip.engine.BridgeListener
import com.callagent.gateway.sip.engine.BridgeState
import com.callagent.gateway.sip.engine.SipCallEndInfo
import com.callagent.gateway.sip.engine.SipCallHandle
import com.callagent.gateway.sip.engine.SipCallProgressState
import com.callagent.gateway.sip.engine.SipConfig
import com.callagent.gateway.sip.engine.SipEngine
import com.callagent.gateway.sip.engine.SipIncomingInvite
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class PjCallOrchestratorTest {

  @Test
  fun reusedSlotIgnoresOldDisconnectAndWaitsForConfirmedActiveMedia() {
    val context = RuntimeEnvironment.getApplication()
    context.getSharedPreferences("gateway", Context.MODE_PRIVATE).edit()
      .putBoolean("stage1_sip_only", true).commit()
    val engine = TestEngine()
    val bridge = PjCallOrchestrator(context, engine)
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
    val bridge = PjCallOrchestrator(context, engine)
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
    val bridge = PjCallOrchestrator(context, engine)
    val states = mutableListOf<BridgeState>()
    bridge.listener = object : BridgeListener {
      override fun onStateChanged(state: BridgeState, info: String) {
        states.add(state)
      }

      override fun onError(error: String) = throw AssertionError(error)
      override fun onRtpStats(stats: String) = Unit
    }
    val fakeCall = Shadow.newInstanceOf(Call::class.java)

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

  private class TestEngine : SipEngine {
    val answered = mutableListOf<SipCallHandle>()
    val hungUp = mutableListOf<SipCallHandle>()
    val rejected = mutableListOf<Pair<SipCallHandle, Int>>()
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

    override fun sendRinging(handle: SipCallHandle) = Unit
    override fun reject(handle: SipCallHandle, statusCode: Int, reason: String) {
      rejected.add(handle to statusCode)
    }

    override fun makeCall(targetNumber: String, callerNumber: String?) = error("unexpected outgoing call")
    override fun start(config: SipConfig) = Unit
    override fun stop() = Unit
    override fun retryRegistrationNow() = Unit
    override fun handleIpChange() = Unit
  }
}
