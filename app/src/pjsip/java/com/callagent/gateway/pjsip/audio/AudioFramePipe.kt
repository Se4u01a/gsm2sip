package com.callagent.gateway.pjsip.audio

import com.callagent.gateway.pjsip.PjSipNativeBridge
import java.nio.ByteBuffer

/**
 * Lock-free PCM 20 ms frame exchange boundary between [GsmAudioEngine] and PJSIP's
 * native C++ `GsmAudioPort`.
 *
 * Implementations MUST NOT call `pjlib` or PJSUA2 APIs from audio threads.
 */
interface AudioFramePipe {
  val sampleRateHz: Int
  val generation: Int

  /** Push one 20 ms mono S16LE frame from GSM capture into the SIP uplink queue. */
  fun pushUplink(directBuf: ByteBuffer, byteCount: Int): Boolean

  /** Pop one 20 ms mono S16LE frame from SIP downlink queue (fills zeros on underrun). */
  fun popDownlink(directBuf: ByteBuffer, byteCount: Int): PjSipNativeBridge.DownlinkPopResult

  /** Snapshot uplink and downlink queue depth / underrun / overrun / drift counters. */
  fun getQueueStats(): PjSipNativeBridge.PortStats
}

/**
 * Production [AudioFramePipe] backed by [PjSipNativeBridge] and C++ SPSC `FrameQueue`.
 */
class PjSipAudioFramePipe(
  override val sampleRateHz: Int,
  override val generation: Int
) : AudioFramePipe {

  override fun pushUplink(directBuf: ByteBuffer, byteCount: Int): Boolean =
    PjSipNativeBridge.pushUplinkFrame(sampleRateHz, directBuf, byteCount, generation)

  override fun popDownlink(
    directBuf: ByteBuffer,
    byteCount: Int
  ): PjSipNativeBridge.DownlinkPopResult =
    PjSipNativeBridge.popDownlinkFrame(sampleRateHz, directBuf, byteCount)

  override fun getQueueStats(): PjSipNativeBridge.PortStats =
    PjSipNativeBridge.getQueueStats(sampleRateHz)
}
