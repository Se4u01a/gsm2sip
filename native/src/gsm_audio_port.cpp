#include "gsm_audio_port.hpp"

#include <pjsua-lib/pjsua.h>
#include <pjmedia/port.h>
#include <pjmedia/signatures.h>

#include <cstring>

namespace gsm2sip {
namespace {

[[noreturn]] void raisePjError(pj_status_t status, const char* op, int line) {
    throw pj::Error(status, op, "", __FILE__, line);
}

struct PortData {
    std::shared_ptr<GsmAudioPort::Queues>* queuesRef{nullptr};
    pj_pool_t* pool{nullptr};
    uint32_t samplesPerFrame{0};
    size_t bytesPerFrame{0};
};

pj_status_t gsmPortGetFrame(pjmedia_port* port, pjmedia_frame* frame) {
    auto* pdata = static_cast<PortData*>(port->port_data.pdata);
    if (!pdata || !pdata->queuesRef || !frame || !frame->buf) {
        if (frame) {
            frame->type = PJMEDIA_FRAME_TYPE_NONE;
            frame->size = 0;
        }
        return PJ_SUCCESS;
    }

    const size_t expectedBytes = pdata->bytesPerFrame;
    if (frame->size < expectedBytes) {
        frame->type = PJMEDIA_FRAME_TYPE_NONE;
        frame->size = 0;
        return PJ_SUCCESS;
    }

    auto& queues = *(*pdata->queuesRef);
    auto* outSamples = static_cast<int16_t*>(frame->buf);
    // Empty queue fills exact PCM zeros so PJSIP encodes proper silence (0xD5 PCMA / 0xFF PCMU).
    queues.uplink.pop(outSamples, pdata->samplesPerFrame, nullptr);
    frame->type = PJMEDIA_FRAME_TYPE_AUDIO;
    frame->size = expectedBytes;
    return PJ_SUCCESS;
}

pj_status_t gsmPortPutFrame(pjmedia_port* port, pjmedia_frame* frame) {
    auto* pdata = static_cast<PortData*>(port->port_data.pdata);
    if (!pdata || !pdata->queuesRef || !frame) {
        return PJ_SUCCESS;
    }

    auto& queues = *(*pdata->queuesRef);
    const uint32_t gen = queues.activeGeneration.load(std::memory_order_acquire);

    if (frame->type == PJMEDIA_FRAME_TYPE_AUDIO &&
        frame->buf != nullptr &&
        frame->size >= pdata->bytesPerFrame) {
        queues.downlink.push(static_cast<const int16_t*>(frame->buf),
                             pdata->samplesPerFrame,
                             gen);
    } else {
        // When conference bridge delivers FRAME_TYPE_NONE (e.g. peer silence/hold),
        // push an explicit zero frame so downlink playback stays paced cleanly.
        int16_t silence[FrameQueue::kMaxSamplesPerFrame]{};
        queues.downlink.push(silence, pdata->samplesPerFrame, gen);
    }
    return PJ_SUCCESS;
}

pj_status_t gsmPortOnDestroy(pjmedia_port* port) {
    auto* pdata = static_cast<PortData*>(port->port_data.pdata);
    if (!pdata) {
        return PJ_SUCCESS;
    }
    pj_pool_t* pool = pdata->pool;
    auto* queuesRef = pdata->queuesRef;
    pdata->queuesRef = nullptr;
    pdata->pool = nullptr;

    delete queuesRef;
    if (pool) {
        pj_pool_release(pool);
    }
    return PJ_SUCCESS;
}

} // namespace

GsmAudioPort::GsmAudioPort(uint32_t sampleRateHz,
                           uint32_t targetFrames,
                           uint32_t maxFrames)
    : sampleRateHz_(sampleRateHz == 8000 ? 8000u : 16000u),
      queues_(std::make_shared<Queues>(sampleRateHz_, targetFrames, maxFrames)) {}

GsmAudioPort::~GsmAudioPort() {
    destroy();
}

void GsmAudioPort::create(const std::string& name) {
    if (registered_ || port_ != nullptr) {
        raisePjError(PJ_EEXISTS, "GsmAudioPort::create", __LINE__);
    }

    pj_pool_t* pool = pjsua_pool_create("gsmport%p", 1024, 512);
    if (!pool) {
        raisePjError(PJ_ENOMEM, "pjsua_pool_create", __LINE__);
    }

    auto* port = PJ_POOL_ZALLOC_T(pool, pjmedia_port);
    pj_str_t pjName;
    pj_strdup2_with_null(pool, &pjName, name.c_str());

    const unsigned spf = queues_->uplink.samplesPerFrame();
    pj_status_t status = pjmedia_port_info_init(
        &port->info,
        &pjName,
        PJMEDIA_SIG_CLASS_APP('g', 's', 'm'),
        sampleRateHz_,
        1,    // mono
        16,   // bits per sample
        spf
    );
    if (status != PJ_SUCCESS) {
        pj_pool_release(pool);
        raisePjError(status, "pjmedia_port_info_init", __LINE__);
    }

    auto* pdata = PJ_POOL_ZALLOC_T(pool, PortData);
    pdata->queuesRef = new std::shared_ptr<Queues>(queues_);
    pdata->pool = pool;
    pdata->samplesPerFrame = spf;
    pdata->bytesPerFrame = queues_->uplink.bytesPerFrame();

    port->port_data.pdata = pdata;
    port->get_frame = &gsmPortGetFrame;
    port->put_frame = &gsmPortPutFrame;
    port->on_destroy = &gsmPortOnDestroy;

    status = pjmedia_port_init_grp_lock(port, pool, nullptr);
    if (status != PJ_SUCCESS) {
        delete pdata->queuesRef;
        pdata->queuesRef = nullptr;
        pj_pool_release(pool);
        raisePjError(status, "pjmedia_port_init_grp_lock", __LINE__);
    }

    try {
        registerMediaPort2(port, pool);
    } catch (...) {
        pjmedia_port_destroy(port);
        throw;
    }

    port_ = port;
    registered_ = true;
}

void GsmAudioPort::destroy() {
    if (registered_) {
        registered_ = false;
        try {
            unregisterMediaPort();
        } catch (...) {
            // Best effort during shutdown
        }
    }
    if (port_) {
        pjmedia_port* p = port_;
        port_ = nullptr;
        // Decrements our ref on grp_lock; actual pool/queuesRef free runs in gsmPortOnDestroy
        // once the conference bridge finishes async port removal.
        pjmedia_port_destroy(p);
    }
}

void GsmAudioPort::resetSession(uint32_t newGeneration, bool resetStats) noexcept {
    queues_->activeGeneration.store(newGeneration, std::memory_order_release);
    queues_->uplink.reset(newGeneration);
    queues_->downlink.reset(newGeneration);
    if (resetStats) {
        queues_->uplink.resetStats();
        queues_->downlink.resetStats();
    }
}

} // namespace gsm2sip
