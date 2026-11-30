package com.callagent.gateway.sip.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class GsmDisconnectSipMapperTest {

  @Test
  fun mapsBusyAndRejectedByCodeOrReason() {
    assertEquals(486, GsmDisconnectSipMapper.map(GsmDisconnectKind.BUSY, null).statusCode)
    assertEquals(486, GsmDisconnectSipMapper.map(GsmDisconnectKind.ERROR, "USER_BUSY").statusCode)
    assertEquals(603, GsmDisconnectSipMapper.map(GsmDisconnectKind.REJECTED, null).statusCode)
    assertEquals(603, GsmDisconnectSipMapper.map(GsmDisconnectKind.ERROR, "CALL_REJECTED").statusCode)
  }

  @Test
  fun mapsUnobtainableAndInvalidNumbersFromErrorReason() {
    assertEquals(404, GsmDisconnectSipMapper.map(GsmDisconnectKind.ERROR, "UNOBTAINABLE_NUMBER").statusCode)
    assertEquals(404, GsmDisconnectSipMapper.map(GsmDisconnectKind.ERROR, "UNASSIGNED_NUMBER").statusCode)
    assertEquals(404, GsmDisconnectSipMapper.map(GsmDisconnectKind.ERROR, "NO_ROUTE_TO_DESTINATION").statusCode)
    assertEquals(484, GsmDisconnectSipMapper.map(GsmDisconnectKind.ERROR, "INVALID_NUMBER_FORMAT").statusCode)
    assertEquals(484, GsmDisconnectSipMapper.map(GsmDisconnectKind.ERROR, "INVALID_NUMBER").statusCode)
  }

  @Test
  fun mapsBarredAndRestrictedTo403() {
    assertEquals(403, GsmDisconnectSipMapper.map(GsmDisconnectKind.RESTRICTED, null).statusCode)
    assertEquals(403, GsmDisconnectSipMapper.map(GsmDisconnectKind.ERROR, "CALL_BARRED").statusCode)
    assertEquals(403, GsmDisconnectSipMapper.map(GsmDisconnectKind.ERROR, "FDN_BLOCKED").statusCode)
  }

  @Test
  fun mapsUnreachablePowerOffMissedTo480() {
    assertEquals(480, GsmDisconnectSipMapper.map(GsmDisconnectKind.MISSED, null).statusCode)
    assertEquals(480, GsmDisconnectSipMapper.map(GsmDisconnectKind.ERROR, "POWER_OFF").statusCode)
    assertEquals(480, GsmDisconnectSipMapper.map(GsmDisconnectKind.ERROR, "NUMBER_UNREACHABLE").statusCode)
    assertEquals(480, GsmDisconnectSipMapper.map(GsmDisconnectKind.ERROR, "NO_USER_RESPONDING").statusCode)
  }

  @Test
  fun mapsRadioAndNetworkOutageTo503() {
    assertEquals(503, GsmDisconnectSipMapper.map(GsmDisconnectKind.ERROR, "OUT_OF_SERVICE").statusCode)
    assertEquals(503, GsmDisconnectSipMapper.map(GsmDisconnectKind.ERROR, "RADIO_OFF").statusCode)
    assertEquals(503, GsmDisconnectSipMapper.map(GsmDisconnectKind.ERROR, "ICC_ERROR").statusCode)
    assertEquals(503, GsmDisconnectSipMapper.map(GsmDisconnectKind.ERROR, "CONGESTION").statusCode)
    assertEquals(
      503,
      GsmDisconnectSipMapper.map(GsmDisconnectKind.CONNECTION_MANAGER_NOT_SUPPORTED, null).statusCode
    )
  }

  @Test
  fun mapsCanceledAndLocalTo487AndUnknownFallbackTo480() {
    assertEquals(487, GsmDisconnectSipMapper.map(GsmDisconnectKind.CANCELED, null).statusCode)
    assertEquals(487, GsmDisconnectSipMapper.map(GsmDisconnectKind.LOCAL, null).statusCode)
    assertEquals(480, GsmDisconnectSipMapper.map(GsmDisconnectKind.REMOTE, null).statusCode)
    assertEquals(480, GsmDisconnectSipMapper.map(null, null).statusCode)
  }
}
