#pragma once

#include "frame_queue.hpp"

#include <pjsua2/media.hpp>

#include <cstdint>
#include <memory>
#include <string>

namespace gsm2sip {

/**
 * Custom PJMEDIA conference bridge port bridging GSM PCM16 20 ms frames to PJSIP
 * via two lock-free SPSC FrameQueues.
 *
 * Lifecycle (per PJSIP 2.18 migration plan):
 *  - Inherits pj::AudioMedia and registers via registerMediaPort2().
 *  - Created once per sample rate (8 kHz and 16 kHz) at engine startup; lives until shutdown.
 *  - PJSIP media thread calls get_frame()/put_frame() purely in C++ without touching JNI/Java.
 *  - Kotlin audio threads call pushUplink()/popDownlink() directly on lock-free SPSC queues
 *    without calling pjlib or registering with PJSIP.
 *  - Underlying pj_pool_t and shared queue reference are freed strictly in port.on_destroy()
 *    managed by pjmedia_port_init_grp_lock() so async bridge removal never causes UAF.
 */
class GsmAudioPort : public pj::AudioMedia {
public:
    struct Queues {
        FrameQueue uplink;    // GSM capture -> PJSIP (read in get_frame)
        FrameQueue downlink;  // PJSIP -> GSM playback (written in put_frame)
        std::atomic<uint32_t> activeGeneration{0};

        Queues(uint32_t sampleRateHz, uint32_t targetFrames, uint32_t maxFrames) noexcept
            : uplink(sampleRateHz, targetFrames, maxFrames),
              downlink(sampleRateHz, targetFrames, maxFrames) {}
    };

    explicit GsmAudioPort(uint32_t sampleRateHz,
                          uint32_t targetFrames = 2,
                          uint32_t maxFrames = 6);
    ~GsmAudioPort() override;

    GsmAudioPort(const GsmAudioPort&) = delete;
    GsmAudioPort& operator=(const GsmAudioPort&) = delete;

    /**
     * Allocates the pjmedia_port, initializes group lock + on_destroy, and registers
     * the port into PJSUA conference bridge via AudioMedia::registerMediaPort2().
     * Must be called from a PJSIP-registered thread (sip-control).
     */
    void create(const std::string& name);

    /**
     * Unregisters the port from conference bridge and drops our reference to the
     * pjmedia_port (actual memory release happens asynchronously in on_destroy).
     * Must be called from a PJSIP-registered thread (sip-control).
     */
    void destroy();

    uint32_t sampleRateHz() const noexcept { return sampleRateHz_; }
    uint32_t samplesPerFrame() const noexcept { return queues_->uplink.samplesPerFrame(); }
    size_t bytesPerFrame() const noexcept { return queues_->uplink.bytesPerFrame(); }

    /**
     * Advances call generation on both queues so stale audio from a previous call
     * cannot bleed into the new call.
     */
    void resetSession(uint32_t newGeneration, bool resetStats = true) noexcept;

    /** Push one 20 ms frame captured from GSM into uplink queue (GSM -> SIP). */
    bool pushUplink(const int16_t* pcm, size_t sampleCount, uint32_t generation) noexcept {
        return queues_->uplink.push(pcm, sampleCount, generation);
    }

    /** Pop one 20 ms frame received from SIP out of downlink queue (SIP -> GSM). */
    bool popDownlink(int16_t* outPcm, size_t sampleCount, bool* outWasEmpty = nullptr) noexcept {
        return queues_->downlink.pop(outPcm, sampleCount, outWasEmpty);
    }

    FrameQueue::Stats uplinkStats() const noexcept { return queues_->uplink.snapshot(); }
    FrameQueue::Stats downlinkStats() const noexcept { return queues_->downlink.snapshot(); }

    std::shared_ptr<Queues> queues() const noexcept { return queues_; }

private:
    uint32_t sampleRateHz_;
    std::shared_ptr<Queues> queues_;
    pjmedia_port* port_{nullptr};
    bool registered_{false};
};

} // namespace gsm2sip
