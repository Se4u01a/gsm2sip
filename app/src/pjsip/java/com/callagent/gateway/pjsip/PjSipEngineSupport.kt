package com.callagent.gateway.pjsip

/**
 * Pure concurrency & media-bridge state helpers for [PjSipEngine], kept free of
 * PJSUA2 native types so all race paths are deterministically unit-testable on JVM.
 */

/**
 * Atomic handoff between a timed caller (`makeCall`) and a worker task on `sip-control`.
 *
 * Guarantees that if the caller times out before, during, or at the exact moment a call
 * is created, zero orphaned SIP dialogs can survive without being hung up:
 *  - Abandoned before execution: worker sees [isAbandoned] == true and skips `INVITE`.
 *  - Abandoned during execution: worker's [tryComplete] returns `false` and worker hangs up.
 *  - Completed right before timeout: caller's [markAbandoned] returns the completed handle
 *    so caller immediately hangs it up.
 */
internal class CancelableCallAttempt<T : Any> {

  private enum class State { PENDING, COMPLETED, ABANDONED }

  private val lock = Any()
  private var state = State.PENDING
  private var result: T? = null

  fun isAbandoned(): Boolean = synchronized(lock) { state == State.ABANDONED }

  fun tryComplete(value: T): Boolean = synchronized(lock) {
    if (state != State.PENDING) {
      return false
    }
    state = State.COMPLETED
    result = value
    true
  }

  /**
   * Mark this attempt abandoned. Returns the completed value if the worker already
   * completed before abandonment (caller must clean it up), or `null` otherwise.
   */
  fun markAbandoned(): T? = synchronized(lock) {
    when (state) {
      State.PENDING -> {
        state = State.ABANDONED
        null
      }

      State.COMPLETED -> {
        val existing = result
        state = State.ABANDONED
        result = null
        existing
      }

      State.ABANDONED -> null
    }
  }
}

/**
 * Tracks PJSIP 2.18 asynchronous bidirectional conference port connection
 * (`portId -> callSlot` and `callSlot -> portId`) reported via
 * `Endpoint.onAudioMediaOpCompleted(PJMEDIA_CONF_OP_CONNECT_PORTS)`.
 *
 * Media is reported ready ONLY when both directions complete with `PJ_SUCCESS` (0)
 * or `PJ_EEXISTS` (70015). If either direction fails, the tracker returns [StepResult.FAILED]
 * with the pending descriptor so the caller rolls back the remaining direction.
 */
internal class BidirectionalConfConnectTracker {

  enum class StepResult {
    IGNORED,
    PENDING,
    READY,
    FAILED
  }

  data class Pending(
    val portId: Int,
    val callSlot: Int,
    val mediaIdx: Int,
    var codecName: String,
    var clockRateHz: Int,
    val reportedRateHz: Int,
    var isRemoteHold: Boolean,
    var uplinkOk: Boolean = false,
    var downlinkOk: Boolean = false
  )

  private var pending: Pending? = null

  fun hasPending(): Boolean = pending != null

  fun pendingSlot(): Int = pending?.callSlot ?: -1

  fun begin(
    portId: Int,
    callSlot: Int,
    mediaIdx: Int,
    codecName: String,
    clockRateHz: Int,
    reportedRateHz: Int,
    isRemoteHold: Boolean
  ) {
    pending = Pending(
      portId = portId,
      callSlot = callSlot,
      mediaIdx = mediaIdx,
      codecName = codecName,
      clockRateHz = clockRateHz,
      reportedRateHz = reportedRateHz,
      isRemoteHold = isRemoteHold
    )
  }

  fun updateIfSameSlot(
    callSlot: Int,
    mediaIdx: Int,
    codecName: String,
    clockRateHz: Int,
    isRemoteHold: Boolean
  ): Boolean {
    val p = pending ?: return false
    if (p.callSlot != callSlot) return false
    p.codecName = codecName
    p.clockRateHz = clockRateHz
    p.isRemoteHold = isRemoteHold
    if (mediaIdx != p.mediaIdx) {
      pending = p.copy(mediaIdx = mediaIdx)
    }
    return true
  }

  fun onConnectCompleted(srcSlot: Int, dstSlot: Int, status: Int): Pair<StepResult, Pending?> {
    val p = pending ?: return StepResult.IGNORED to null
    val isUplink = srcSlot == p.portId && dstSlot == p.callSlot
    val isDownlink = srcSlot == p.callSlot && dstSlot == p.portId
    if (!isUplink && !isDownlink) {
      return StepResult.IGNORED to null
    }
    val ok = status == PJ_SUCCESS || status == PJ_EEXISTS
    if (!ok) {
      pending = null
      return StepResult.FAILED to p
    }
    if (isUplink) p.uplinkOk = true
    if (isDownlink) p.downlinkOk = true
    return if (p.uplinkOk && p.downlinkOk) {
      pending = null
      StepResult.READY to p
    } else {
      StepResult.PENDING to null
    }
  }

  fun clear(): Pending? {
    val old = pending
    pending = null
    return old
  }

  companion object {
    const val PJ_SUCCESS = 0

    // From PJPROJECT 2.18 pjlib/include/pj/errno.h (PJ_ERRNO_START_STATUS + 15).
    const val PJ_EEXISTS = 70015
  }
}
