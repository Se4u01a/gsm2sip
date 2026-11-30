package org.pjsip.gsm2sip

import java.nio.ByteBuffer

/**
 * Low-level JNI declarations for gsm2sip's custom C++ layer linked directly into libpjsua2.so.
 *
 * Package `org.pjsip.gsm2sip` matches PJPROJECT 2.18's `pjsip-apps/src/swig/pjsua2jni.map`
 * (`Java_org_pjsip_*;`), guaranteeing symbol export without modifying upstream PJPROJECT files.
 */
object Gsm2SipJni {
  @Volatile
  private var loaded: Boolean = false

  @Synchronized
  fun ensureLoaded(): String {
    if (!loaded) {
      // Explicitly load both shared libraries and fail loudly on any UnsatisfiedLinkError.
      // Upstream SWIG's pjsua2JNI static initializer catches and swallows UnsatisfiedLinkError,
      // which would otherwise fail obscurely later.
      System.loadLibrary("c++_shared")
      System.loadLibrary("pjsua2")
      loaded = true
    }
    return nativeSelfTest()
  }

  @JvmStatic
  external fun nativeSelfTest(): String

  @JvmStatic
  external fun nativeInstallSipFilter(allowedServerIps: Array<String>): Int
  @JvmStatic
  external fun nativeUpdateAllowedServerIps(allowedServerIps: Array<String>)
  @JvmStatic
  external fun nativeUninstallSipFilter()

  @JvmStatic
  external fun nativeCreateAudioPorts(targetFrames: Int, maxFrames: Int): Int
  @JvmStatic
  external fun nativeDestroyAudioPorts()
  @JvmStatic
  external fun nativeGetAudioPortId(sampleRateHz: Int): Int
  @JvmStatic
  external fun nativeConnectAudioPortToCall(sampleRateHz: Int, callConfSlot: Int): Int
  @JvmStatic
  external fun nativeDisconnectAudioPortFromCall(sampleRateHz: Int, callConfSlot: Int): Int
  @JvmStatic
  external fun nativeResetAudioSession(sampleRateHz: Int, generation: Int, resetStats: Boolean)

  @JvmStatic
  external fun nativePushUplinkFrame(
    sampleRateHz: Int,
    directBuf: ByteBuffer,
    byteCount: Int,
    generation: Int
  ): Boolean

  @JvmStatic
  external fun nativePopDownlinkFrame(
    sampleRateHz: Int,
    directBuf: ByteBuffer,
    byteCount: Int
  ): Int

  @JvmStatic
  external fun nativeGetQueueStats(sampleRateHz: Int): LongArray
}
