#include "gsm_audio_port.hpp"
#include "sip_filter.hpp"

#include <jni.h>
#include <pjsua-lib/pjsua.h>

#include <atomic>
#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

/**
 * JNI entry points linked directly into libpjsua2.so.
 *
 * Package `org.pjsip.gsm2sip.Gsm2SipJni` is chosen deliberately so symbol names
 * (`Java_org_pjsip_gsm2sip_Gsm2SipJni_*`) match PJSIP's upstream version script
 * `pjsip-apps/src/swig/pjsua2jni.map` (`Java_org_pjsip_*;`) without modifying
 * downloaded PJPROJECT files and without colliding with pjlib's `JNI_OnLoad`.
 */

namespace {

std::mutex g_portsMutex;
std::unique_ptr<gsm2sip::GsmAudioPort> g_port8k;
std::unique_ptr<gsm2sip::GsmAudioPort> g_port16k;

// Lock-free published snapshots of each port's SPSC Queues for the 20 ms audio hot path.
// Updated under g_portsMutex during create/destroy; read via atomic_load in push/pop/stats
// so real-time audio threads never contend with pjsua_conf_connect/disconnect/destroy.
std::shared_ptr<gsm2sip::GsmAudioPort::Queues> g_queues8k;
std::shared_ptr<gsm2sip::GsmAudioPort::Queues> g_queues16k;

gsm2sip::GsmAudioPort* selectPortLocked(jint sampleRateHz) {
    return (sampleRateHz == 8000) ? g_port8k.get() : g_port16k.get();
}

std::shared_ptr<gsm2sip::GsmAudioPort::Queues> loadQueues(jint sampleRateHz) noexcept {
    return std::atomic_load_explicit(
        (sampleRateHz == 8000) ? &g_queues8k : &g_queues16k,
        std::memory_order_acquire);
}

std::vector<std::string> jstringArrayToVector(JNIEnv* env, jobjectArray arr) {
    std::vector<std::string> out;
    if (!arr) {
        return out;
    }
    const jsize len = env->GetArrayLength(arr);
    out.reserve(static_cast<size_t>(len));
    for (jsize i = 0; i < len; ++i) {
        auto* jstr = static_cast<jstring>(env->GetObjectArrayElement(arr, i));
        if (!jstr) {
            continue;
        }
        const char* chars = env->GetStringUTFChars(jstr, nullptr);
        if (chars) {
            out.emplace_back(chars);
            env->ReleaseStringUTFChars(jstr, chars);
        }
        env->DeleteLocalRef(jstr);
    }
    return out;
}

} // namespace

extern "C" {

/**
 * Stage 1 verification hook: confirms our custom C++ layer inside libpjsua2.so
 * loaded and linked properly (not just SWIG wrappers).
 */
JNIEXPORT jstring JNICALL
Java_org_pjsip_gsm2sip_Gsm2SipJni_nativeSelfTest(JNIEnv* env, jclass) {
    const std::string info = std::string("gsm2sip-pjsip-") + pj_get_version();
    return env->NewStringUTF(info.c_str());
}

JNIEXPORT jint JNICALL
Java_org_pjsip_gsm2sip_Gsm2SipJni_nativeInstallSipFilter(
    JNIEnv* env, jclass, jobjectArray allowedServerIps) {
    const auto ips = jstringArrayToVector(env, allowedServerIps);
    return static_cast<jint>(gsm2sip::installSipFilter(ips));
}

JNIEXPORT void JNICALL
Java_org_pjsip_gsm2sip_Gsm2SipJni_nativeUpdateAllowedServerIps(
    JNIEnv* env, jclass, jobjectArray allowedServerIps) {
    const auto ips = jstringArrayToVector(env, allowedServerIps);
    gsm2sip::updateAllowedServerIps(ips);
}

JNIEXPORT void JNICALL
Java_org_pjsip_gsm2sip_Gsm2SipJni_nativeUninstallSipFilter(JNIEnv*, jclass) {
    gsm2sip::uninstallSipFilter();
}

/**
 * Creates persistent 8 kHz and 16 kHz GsmAudioPorts on the conference bridge.
 * Must be called from the PJSIP-registered sip-control thread after libStart().
 * Returns 0 on success, negative error code on failure.
 */
JNIEXPORT jint JNICALL
Java_org_pjsip_gsm2sip_Gsm2SipJni_nativeCreateAudioPorts(
    JNIEnv*, jclass, jint targetFrames, jint maxFrames) {
    std::lock_guard<std::mutex> lock(g_portsMutex);
    try {
        if (!g_port8k) {
            auto p8 = std::make_unique<gsm2sip::GsmAudioPort>(
                8000,
                static_cast<uint32_t>(targetFrames),
                static_cast<uint32_t>(maxFrames));
            p8->create("gsm-audio-8k");
            std::atomic_store_explicit(&g_queues8k, p8->queues(), std::memory_order_release);
            g_port8k = std::move(p8);
        }
        if (!g_port16k) {
            auto p16 = std::make_unique<gsm2sip::GsmAudioPort>(
                16000,
                static_cast<uint32_t>(targetFrames),
                static_cast<uint32_t>(maxFrames));
            p16->create("gsm-audio-16k");
            std::atomic_store_explicit(&g_queues16k, p16->queues(), std::memory_order_release);
            g_port16k = std::move(p16);
        }
        return 0;
    } catch (const pj::Error& err) {
        return static_cast<jint>(err.status != 0 ? -err.status : -1);
    } catch (...) {
        return -1;
    }
}

JNIEXPORT void JNICALL
Java_org_pjsip_gsm2sip_Gsm2SipJni_nativeDestroyAudioPorts(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(g_portsMutex);
    std::atomic_store_explicit(
        &g_queues8k, std::shared_ptr<gsm2sip::GsmAudioPort::Queues>{}, std::memory_order_release);
    std::atomic_store_explicit(
        &g_queues16k, std::shared_ptr<gsm2sip::GsmAudioPort::Queues>{}, std::memory_order_release);
    if (g_port8k) {
        g_port8k->destroy();
        g_port8k.reset();
    }
    if (g_port16k) {
        g_port16k->destroy();
        g_port16k.reset();
    }
}

JNIEXPORT jint JNICALL
Java_org_pjsip_gsm2sip_Gsm2SipJni_nativeGetAudioPortId(JNIEnv*, jclass, jint sampleRateHz) {
    std::lock_guard<std::mutex> lock(g_portsMutex);
    auto* port = selectPortLocked(sampleRateHz);
    return port ? static_cast<jint>(port->getPortId()) : static_cast<jint>(PJSUA_INVALID_ID);
}

JNIEXPORT jint JNICALL
Java_org_pjsip_gsm2sip_Gsm2SipJni_nativeConnectAudioPortToCall(
    JNIEnv*, jclass, jint sampleRateHz, jint callConfSlot) {
    std::lock_guard<std::mutex> lock(g_portsMutex);
    auto* port = selectPortLocked(sampleRateHz);
    if (!port || port->getPortId() == PJSUA_INVALID_ID || callConfSlot < 0) {
        return static_cast<jint>(PJ_EINVAL);
    }
    const int portId = port->getPortId();
    const pj_status_t st1 = pjsua_conf_connect(portId, callConfSlot);
    if (st1 != PJ_SUCCESS) {
        return static_cast<jint>(st1);
    }
    const pj_status_t st2 = pjsua_conf_connect(callConfSlot, portId);
    if (st2 != PJ_SUCCESS) {
        // Roll back the first direction so no half-duplex conference connection leaks.
        pjsua_conf_disconnect(portId, callConfSlot);
        return static_cast<jint>(st2);
    }
    return static_cast<jint>(PJ_SUCCESS);
}

JNIEXPORT jint JNICALL
Java_org_pjsip_gsm2sip_Gsm2SipJni_nativeDisconnectAudioPortFromCall(
    JNIEnv*, jclass, jint sampleRateHz, jint callConfSlot) {
    std::lock_guard<std::mutex> lock(g_portsMutex);
    auto* port = selectPortLocked(sampleRateHz);
    if (!port || port->getPortId() == PJSUA_INVALID_ID || callConfSlot < 0) {
        return static_cast<jint>(PJ_EINVAL);
    }
    const int portId = port->getPortId();
    pj_status_t st1 = pjsua_conf_disconnect(portId, callConfSlot);
    pj_status_t st2 = pjsua_conf_disconnect(callConfSlot, portId);
    return static_cast<jint>(st1 != PJ_SUCCESS ? st1 : st2);
}

JNIEXPORT void JNICALL
Java_org_pjsip_gsm2sip_Gsm2SipJni_nativeResetAudioSession(
    JNIEnv*, jclass, jint sampleRateHz, jint generation, jboolean resetStats) {
    std::lock_guard<std::mutex> lock(g_portsMutex);
    auto* port = selectPortLocked(sampleRateHz);
    if (port) {
        port->resetSession(static_cast<uint32_t>(generation), resetStats == JNI_TRUE);
    }
}

/**
 * Zero-copy DirectByteBuffer push into uplink FrameQueue (GSM capture -> SIP).
 * Lock-free on the audio hot path (no g_portsMutex, no pjlib calls); falls back
 * to an aligned stack copy if the DirectByteBuffer address is not 2-byte aligned.
 */
JNIEXPORT jboolean JNICALL
Java_org_pjsip_gsm2sip_Gsm2SipJni_nativePushUplinkFrame(
    JNIEnv* env, jclass, jint sampleRateHz, jobject directBuf, jint byteCount, jint generation) {
    if (!directBuf || byteCount <= 0 || (byteCount % static_cast<jint>(sizeof(int16_t))) != 0) {
        return JNI_FALSE;
    }
    void* rawPtr = env->GetDirectBufferAddress(directBuf);
    const jlong cap = env->GetDirectBufferCapacity(directBuf);
    if (!rawPtr || cap < byteCount) {
        return JNI_FALSE;
    }

    const auto queues = loadQueues(sampleRateHz);
    if (!queues) {
        return JNI_FALSE;
    }
    const size_t sampleCount = static_cast<size_t>(byteCount) / sizeof(int16_t);
    bool ok = false;
    if ((reinterpret_cast<uintptr_t>(rawPtr) % alignof(int16_t)) == 0) {
        ok = queues->uplink.push(
            static_cast<const int16_t*>(rawPtr), sampleCount, static_cast<uint32_t>(generation));
    } else if (sampleCount <= gsm2sip::FrameQueue::kMaxSamplesPerFrame) {
        int16_t aligned[gsm2sip::FrameQueue::kMaxSamplesPerFrame];
        std::memcpy(aligned, rawPtr, static_cast<size_t>(byteCount));
        ok = queues->uplink.push(aligned, sampleCount, static_cast<uint32_t>(generation));
    }
    return ok ? JNI_TRUE : JNI_FALSE;
}

/**
 * Zero-copy DirectByteBuffer pop from downlink FrameQueue (SIP -> GSM playback).
 * Lock-free on the audio hot path (no g_portsMutex, no pjlib calls).
 * Returns bitmask:
 *   bit 0 (1): real audio popped (0 = underrun, buffer filled with exact zeros)
 *   bit 1 (2): queue had been empty since last real pop (fade-in trigger)
 *   -1: invalid buffer or port not created
 */
JNIEXPORT jint JNICALL
Java_org_pjsip_gsm2sip_Gsm2SipJni_nativePopDownlinkFrame(
    JNIEnv* env, jclass, jint sampleRateHz, jobject directBuf, jint byteCount) {
    if (!directBuf || byteCount <= 0 || (byteCount % static_cast<jint>(sizeof(int16_t))) != 0) {
        return -1;
    }
    void* rawPtr = env->GetDirectBufferAddress(directBuf);
    const jlong cap = env->GetDirectBufferCapacity(directBuf);
    if (!rawPtr || cap < byteCount) {
        return -1;
    }

    const auto queues = loadQueues(sampleRateHz);
    if (!queues) {
        return -1;
    }
    const size_t sampleCount = static_cast<size_t>(byteCount) / sizeof(int16_t);
    bool wasEmpty = false;
    bool gotAudio = false;
    if ((reinterpret_cast<uintptr_t>(rawPtr) % alignof(int16_t)) == 0) {
        gotAudio = queues->downlink.pop(static_cast<int16_t*>(rawPtr), sampleCount, &wasEmpty);
    } else if (sampleCount <= gsm2sip::FrameQueue::kMaxSamplesPerFrame) {
        int16_t aligned[gsm2sip::FrameQueue::kMaxSamplesPerFrame];
        gotAudio = queues->downlink.pop(aligned, sampleCount, &wasEmpty);
        std::memcpy(rawPtr, aligned, static_cast<size_t>(byteCount));
    } else {
        return -1;
    }
    return (gotAudio ? 1 : 0) | (wasEmpty ? 2 : 0);
}

/**
 * Returns 12-element long array of queue stats for logging every 10 s:
 * [0..5]  uplink:   depth, underruns, overruns, droppedDrift, staleWrites, framesWritten
 * [6..11] downlink: depth, underruns, overruns, droppedDrift, staleWrites, framesRead
 */
JNIEXPORT jlongArray JNICALL
Java_org_pjsip_gsm2sip_Gsm2SipJni_nativeGetQueueStats(JNIEnv* env, jclass, jint sampleRateHz) {
    const auto queues = loadQueues(sampleRateHz);

    jlong vals[12]{};
    if (queues) {
        const auto up = queues->uplink.snapshot();
        const auto dn = queues->downlink.snapshot();
        vals[0] = static_cast<jlong>(up.depthFrames);
        vals[1] = static_cast<jlong>(up.underruns);
        vals[2] = static_cast<jlong>(up.overruns);
        vals[3] = static_cast<jlong>(up.droppedDrift);
        vals[4] = static_cast<jlong>(up.staleWrites);
        vals[5] = static_cast<jlong>(up.framesWritten);
        vals[6] = static_cast<jlong>(dn.depthFrames);
        vals[7] = static_cast<jlong>(dn.underruns);
        vals[8] = static_cast<jlong>(dn.overruns);
        vals[9] = static_cast<jlong>(dn.droppedDrift);
        vals[10] = static_cast<jlong>(dn.staleWrites);
        vals[11] = static_cast<jlong>(dn.framesRead);
    }
    jlongArray arr = env->NewLongArray(12);
    if (arr) {
        env->SetLongArrayRegion(arr, 0, 12, vals);
    }
    return arr;
}

} // extern "C"
