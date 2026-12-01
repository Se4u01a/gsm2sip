package com.callagent.gateway.sip.engine

/**
 * Pure domain models for the GSM <-> SIP gateway SIP engine boundary.
 * Free of any Android SDK or PJSUA2 types.
 */
enum class Stage1AudioMode {
  /** Production Stage 2+ mode: full bidirectional GSM <-> PJSIP GsmAudioPort bridge. */
  GSM_BRIDGE,

  /** Diagnostic mode: empty GsmAudioPort queues (pure encoded silence). */
  SILENCE,

  /** Diagnostic Stage 1 mode: 440 Hz tone generator on PJSIP conference bridge. */
  TONE,

  /** Diagnostic Stage 1 mode: RTP audio loopback on PJSIP conference bridge. */
  LOOPBACK
}

data class SipConfig(
  val server: String,
  val port: Int = 5160,
  val username: String,
  val password: String,
  val localIp: String = "",
  val localPort: Int = 5062,
  val rtpPortStart: Int = 30000,
  val rtpPortRange: Int = 10000,
  val registrationExpiresSec: Int = 1800,
  val tlsEnabled: Boolean = false,
  val srtpEnabled: Boolean = false,
  val stunEnabled: Boolean = false,
  val smsForwardSip: Boolean = false,
  val stage1AudioMode: Stage1AudioMode = Stage1AudioMode.GSM_BRIDGE,
  val regBackoffInitialSec: Int = 15,
  val regBackoffMaxSec: Int = 300,
  val sipTraceEnabled: Boolean = false
)

data class SipCallHandle(
  val callId: Int,
  val generation: Long
)

data class SipIncomingInvite(
  val handle: SipCallHandle,
  val rawSipMessage: String,
  val sourceAddress: String,
  val destinationNumber: String?,
  val outboundCallerId: String?,
  val isMmiCode: Boolean = false
)

data class SipDtmfEvent(
  val handle: SipCallHandle,
  val digit: Char,
  val timestampMs: Long,
  val durationMs: Int,
  val isUpdate: Boolean,
  val isEnd: Boolean,
  val isRfc4733: Boolean
)

data class SipRegistrationState(
  val registered: Boolean,
  val statusCode: Int,
  val reason: String,
  val expirationSec: Int
)

data class SipCallEndInfo(
  val handle: SipCallHandle,
  val statusCode: Int,
  val reason: String
)

data class SipStreamStats(
  val rxPackets: Long,
  val txPackets: Long,
  val rxLoss: Long,
  val jitterMeanMs: Int,
  val jbSizeFrames: Int,
  val jbAvgDelayMs: Int
) {
  fun formatCompact(): String =
    "rtp(rx=$rxPackets tx=$txPackets loss=$rxLoss jit=${jitterMeanMs}ms jb=${jbSizeFrames}f/${jbAvgDelayMs}ms)"
}

enum class SipCallProgressState {
  CALLING,
  EARLY,
  CONNECTING,
  CONFIRMED,
  DISCONNECTED
}
