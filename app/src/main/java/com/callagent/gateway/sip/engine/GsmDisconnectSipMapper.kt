package com.callagent.gateway.sip.engine

/**
 * Pure domain representation of Android Telecom `DisconnectCause` codes,
 * decoupled from `android.telecom.*` so the SIP status mapping stays in the
 * pure JVM-testable `sip.engine` domain layer.
 */
enum class GsmDisconnectKind {
  UNKNOWN,
  ERROR,
  LOCAL,
  REMOTE,
  CANCELED,
  MISSED,
  REJECTED,
  BUSY,
  RESTRICTED,
  CONNECTION_MANAGER_NOT_SUPPORTED,
  OTHER
}

/**
 * Maps a failed/terminated GSM call leg (before SIP 200 OK) to the RFC 3261 SIP
 * final response sent back to FreeSWITCH so the dialplan can branch accurately
 * on busy, declined, invalid number, barred, unreachable, or radio failure.
 *
 * Android folds many distinct telephony causes (unreachable, unobtainable,
 * invalid number, switched off, congestion, out of service) into generic
 * `DisconnectCause.ERROR` while preserving the specific cause name inside
 * `DisconnectCause.reason`. Therefore reason keywords are evaluated alongside
 * [GsmDisconnectKind].
 */
object GsmDisconnectSipMapper {

  data class SipFailureStatus(
    val statusCode: Int,
    val reasonPhrase: String
  )

  fun map(kind: GsmDisconnectKind?, reason: String?): SipFailureStatus {
    val upper = reason.orEmpty().uppercase()
    fun has(vararg keywords: String): Boolean = keywords.any { upper.contains(it) }

    return when {
      kind == GsmDisconnectKind.BUSY || has("USER_BUSY", "BUSY") ->
        SipFailureStatus(486, "Busy Here")

      kind == GsmDisconnectKind.REJECTED || has("CALL_REJECTED", "INCOMING_REJECTED") ->
        SipFailureStatus(603, "Decline")

      has("UNOBTAINABLE_NUMBER", "UNASSIGNED_NUMBER", "NO_ROUTE_TO_DESTINATION") ->
        SipFailureStatus(404, "Number Not In Service")

      has("INVALID_NUMBER", "INVALID_NUMBER_FORMAT") ->
        SipFailureStatus(484, "Address Incomplete")

      kind == GsmDisconnectKind.RESTRICTED || has("CALL_BARRED", "FDN_BLOCKED", "RESTRICTED") ->
        SipFailureStatus(403, "Call Barred")

      has("NUMBER_UNREACHABLE", "POWER_OFF", "NO_ANSWER", "TIMED_OUT", "NO_USER_RESPONDING") ||
        kind == GsmDisconnectKind.MISSED ->
        SipFailureStatus(480, "Not Reachable")

      has(
        "OUT_OF_SERVICE",
        "EMERGENCY_ONLY",
        "RADIO_OFF",
        "ICC_ERROR",
        "CONGESTION",
        "OUT_OF_NETWORK",
        "NOT_VALID"
      ) || kind == GsmDisconnectKind.CONNECTION_MANAGER_NOT_SUPPORTED ->
        SipFailureStatus(503, "Service Unavailable")

      kind == GsmDisconnectKind.CANCELED || kind == GsmDisconnectKind.LOCAL ->
        SipFailureStatus(487, "Request Terminated")

      else ->
        SipFailureStatus(480, "Temporarily Unavailable")
    }
  }
}
