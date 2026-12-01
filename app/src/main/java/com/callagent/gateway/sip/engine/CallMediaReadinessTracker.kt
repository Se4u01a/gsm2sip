package com.callagent.gateway.sip.engine

/**
 * Tracks SIP dialog confirmation (200 OK), media readiness (onCallMediaState ACTIVE),
 * hold status, and GSM leg readiness independently for a call.
 *
 * Why this exists (per PJSIP migration plan):
 * When a SIP peer sends 183 Session Progress with early media followed by 200 OK without
 * changing SDP, PJSIP fires `onCallMediaState(ACTIVE)` at 183 and may NOT fire it again at
 * 200 OK. Storing both flags independently ensures the bridge activates media as soon as
 * BOTH `mediaActive` and `callConfirmed` (and optionally `gsmActive`) become true,
 * regardless of arrival order, and handles hold/resume transitions cleanly.
 */
class CallMediaReadinessTracker {

  data class Snapshot(
    val callConfirmed: Boolean,
    val mediaActive: Boolean,
    val mediaOnHold: Boolean,
    val gsmActive: Boolean,
    val confSlot: Int,
    val codecName: String,
    val clockRateHz: Int
  ) {
    val isReadyForBridge: Boolean
      get() = callConfirmed && mediaActive && confSlot >= 0

    val isReadyForFullGsmBridge: Boolean
      get() = isReadyForBridge && gsmActive
  }

  private var callConfirmed: Boolean = false
  private var mediaActive: Boolean = false
  private var mediaOnHold: Boolean = false
  private var gsmActive: Boolean = false
  private var confSlot: Int = -1
  private var codecName: String = ""
  private var clockRateHz: Int = 8000

  @Synchronized
  fun reset() {
    resetSipLegLocked()
    gsmActive = false
  }

  /**
   * Reset only SIP dialog confirmation and media state while preserving [gsmActive].
   * Used when retrying an outbound SIP INVITE (e.g. after 183 early media + 503) so the
   * next SIP attempt never inherits a stale media slot/rate from the failed dialog.
   */
  @Synchronized
  fun resetSipLeg() {
    resetSipLegLocked()
  }

  private fun resetSipLegLocked() {
    callConfirmed = false
    mediaActive = false
    mediaOnHold = false
    confSlot = -1
    codecName = ""
    clockRateHz = 8000
  }

  @Synchronized
  fun onCallConfirmed(): Snapshot {
    callConfirmed = true
    return snapshotLocked()
  }

  @Synchronized
  fun onMediaActive(slot: Int, codec: String, clockRate: Int, onHold: Boolean = false): Snapshot {
    mediaActive = true
    mediaOnHold = onHold
    confSlot = slot
    codecName = codec
    clockRateHz = clockRate
    return snapshotLocked()
  }

  @Synchronized
  fun onMediaInactive(): Snapshot {
    mediaActive = false
    mediaOnHold = true
    confSlot = -1
    return snapshotLocked()
  }

  @Synchronized
  fun onGsmActive(): Snapshot {
    gsmActive = true
    return snapshotLocked()
  }

  @Synchronized
  fun snapshot(): Snapshot = snapshotLocked()

  private fun snapshotLocked(): Snapshot = Snapshot(
    callConfirmed = callConfirmed,
    mediaActive = mediaActive,
    mediaOnHold = mediaOnHold,
    gsmActive = gsmActive,
    confSlot = confSlot,
    codecName = codecName,
    clockRateHz = clockRateHz
  )
}
