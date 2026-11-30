package com.callagent.gateway.pjsip

import org.pjsip.gsm2sip.Gsm2SipJni
import java.nio.ByteBuffer

/**
 * Clean Kotlin wrapper around [Gsm2SipJni] isolating native calls and stats parsing.
 */
object PjSipNativeBridge {

  data class QueueStats(
    val depthFrames: Long,
    val underruns: Long,
    val overruns: Long,
    val droppedDrift: Long,
    val staleWrites: Long,
    val framesTotal: Long
  )

  data class PortStats(
    val uplink: QueueStats,
    val downlink: QueueStats
  ) {
    fun formatCompact(sampleRateHz: Int): String =
      "rate=${sampleRateHz}Hz up(d=${uplink.depthFrames},u=${uplink.underruns},o=${uplink.overruns},dr=${uplink.droppedDrift},st=${uplink.staleWrites},w=${uplink.framesTotal}) " +
        "dn(d=${downlink.depthFrames},u=${downlink.underruns},o=${downlink.overruns},dr=${downlink.droppedDrift},st=${downlink.staleWrites},r=${downlink.framesTotal})"
  }

  data class DownlinkPopResult(
    val gotAudio: Boolean,
    val wasEmpty: Boolean
  )

  fun loadAndVerify(): String = Gsm2SipJni.ensureLoaded()

  fun installSipFilter(allowedServerIps: List<String>): Int =
    Gsm2SipJni.nativeInstallSipFilter(allowedServerIps.toTypedArray())

  fun updateAllowedServerIps(allowedServerIps: List<String>) {
    Gsm2SipJni.nativeUpdateAllowedServerIps(allowedServerIps.toTypedArray())
  }

  fun uninstallSipFilter() {
    Gsm2SipJni.nativeUninstallSipFilter()
  }

  fun createAudioPorts(targetFrames: Int = 2, maxFrames: Int = 6): Int =
    Gsm2SipJni.nativeCreateAudioPorts(targetFrames, maxFrames)

  fun destroyAudioPorts() {
    Gsm2SipJni.nativeDestroyAudioPorts()
  }

  fun getAudioPortId(sampleRateHz: Int): Int =
    Gsm2SipJni.nativeGetAudioPortId(sampleRateHz)

  fun connectAudioPortToCall(sampleRateHz: Int, callConfSlot: Int): Int =
    Gsm2SipJni.nativeConnectAudioPortToCall(sampleRateHz, callConfSlot)

  fun disconnectAudioPortFromCall(sampleRateHz: Int, callConfSlot: Int): Int =
    Gsm2SipJni.nativeDisconnectAudioPortFromCall(sampleRateHz, callConfSlot)

  fun resetAudioSession(sampleRateHz: Int, generation: Int, resetStats: Boolean = true) {
    Gsm2SipJni.nativeResetAudioSession(sampleRateHz, generation, resetStats)
  }

  fun pushUplinkFrame(sampleRateHz: Int, buf: ByteBuffer, byteCount: Int, generation: Int): Boolean =
    Gsm2SipJni.nativePushUplinkFrame(sampleRateHz, buf, byteCount, generation)

  fun popDownlinkFrame(sampleRateHz: Int, buf: ByteBuffer, byteCount: Int): DownlinkPopResult {
    val rc = Gsm2SipJni.nativePopDownlinkFrame(sampleRateHz, buf, byteCount)
    if (rc < 0) {
      return DownlinkPopResult(gotAudio = false, wasEmpty = true)
    }
    return DownlinkPopResult(
      gotAudio = (rc and 1) != 0,
      wasEmpty = (rc and 2) != 0
    )
  }

  fun getQueueStats(sampleRateHz: Int): PortStats {
    val raw = Gsm2SipJni.nativeGetQueueStats(sampleRateHz)
    if (raw.size < 12) {
      val empty = QueueStats(0, 0, 0, 0, 0, 0)
      return PortStats(empty, empty)
    }
    return PortStats(
      uplink = QueueStats(raw[0], raw[1], raw[2], raw[3], raw[4], raw[5]),
      downlink = QueueStats(raw[6], raw[7], raw[8], raw[9], raw[10], raw[11])
    )
  }
}
