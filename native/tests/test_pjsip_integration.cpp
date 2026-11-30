#include "gsm_audio_port.hpp"
#include "sip_filter.hpp"

#include <pjsua-lib/pjsua.h>
#include <pjsua2.hpp>

#include <chrono>
#include <cstdio>
#include <string>
#include <thread>
#include <vector>

namespace {

int g_failures = 0;

void expect(bool cond, const char* expr, int line) {
    if (!cond) {
        std::fprintf(stderr, "FAIL [test_pjsip_integration.cpp:%d]: %s\n", line, expr);
        ++g_failures;
    }
}

#define EXPECT(expr) expect((expr), #expr, __LINE__)

} // namespace

int main() {
    try {
        pj::Endpoint ep;
        ep.libCreate();

        pj::EpConfig epCfg;
        epCfg.uaConfig.maxCalls = 4;
        epCfg.uaConfig.threadCnt = 1;
        epCfg.logConfig.level = 3;
        epCfg.logConfig.consoleLevel = 2;

        epCfg.medConfig.clockRate = 16000;
        epCfg.medConfig.sndClockRate = 16000;
        epCfg.medConfig.audioFramePtime = 20;
        epCfg.medConfig.noVad = true;
        epCfg.medConfig.ecTailLen = 0;
        epCfg.medConfig.sndAutoCloseTime = -1;

        ep.libInit(epCfg);

        // Install custom pre-transaction SIP filter BEFORE creating transports.
        const int filterRc = gsm2sip::installSipFilter({"127.0.0.1"});
        EXPECT(filterRc == PJ_SUCCESS);
        EXPECT(gsm2sip::isSipFilterInstalled());
        EXPECT(pjsip_cfg()->endpt.use_compact_form == PJ_TRUE);

        pj::TransportConfig udpCfg;
        udpCfg.port = 0; // Ephemeral port for deterministic host testing
        ep.transportCreate(PJSIP_TRANSPORT_UDP, udpCfg);

        pj::TransportConfig tcpCfg;
        tcpCfg.port = 0;
        ep.transportCreate(PJSIP_TRANSPORT_TCP, tcpCfg);

        ep.libStart();
        ep.audDevManager().setNullDev();

        // Verify compile-time codec policy: ONLY PCMA, PCMU, G722 present.
        bool hasPcma = false;
        bool hasPcmu = false;
        bool hasG722 = false;
        bool hasUnexpected = false;
        for (const auto& ci : ep.codecEnum2()) {
            const std::string& id = ci.codecId;
            if (id == "PCMA/8000/1") {
                hasPcma = true;
            } else if (id == "PCMU/8000/1") {
                hasPcmu = true;
            } else if (id == "G722/16000/1") {
                hasG722 = true;
            } else {
                std::fprintf(stderr, "Unexpected codec compiled into PJSIP: %s\n", id.c_str());
                hasUnexpected = true;
            }
        }
        EXPECT(hasPcma);
        EXPECT(hasPcmu);
        EXPECT(hasG722);
        EXPECT(!hasUnexpected);

        // Create both 8 kHz and 16 kHz GsmAudioPorts and connect 8k -> 16k through
        // the 16 kHz conference bridge (verifies libresample is active and bridge ticks).
        gsm2sip::GsmAudioPort port8k(8000, 2, 6);
        gsm2sip::GsmAudioPort port16k(16000, 2, 6);
        port8k.create("test-gsm-8k");
        port16k.create("test-gsm-16k");
        EXPECT(port8k.getPortId() >= 0);
        EXPECT(port16k.getPortId() >= 0);

        port8k.resetSession(1u, true);
        port16k.resetSession(1u, true);

        const pj_status_t connRc = pjsua_conf_connect(port8k.getPortId(), port16k.getPortId());
        EXPECT(connRc == PJ_SUCCESS);

        // Push 5 non-zero 20 ms frames into 8 kHz uplink and let null-dev clock pump them.
        std::vector<int16_t> tone8k(160, 4000);
        for (int i = 0; i < 5; ++i) {
            EXPECT(port8k.pushUplink(tone8k.data(), tone8k.size(), 1u));
        }

        std::this_thread::sleep_for(std::chrono::milliseconds(260));

        // Verify 8 kHz uplink drained and 16 kHz downlink received non-zero resampled audio.
        const auto upStats = port8k.uplinkStats();
        EXPECT(upStats.framesRead >= 5u);

        bool sawNonZero = false;
        std::vector<int16_t> out16k(320, 0);
        for (int i = 0; i < 16; ++i) {
            if (!port16k.popDownlink(out16k.data(), out16k.size())) {
                break;
            }
            for (int16_t s : out16k) {
                if (s != 0) {
                    sawNonZero = true;
                    break;
                }
            }
        }
        EXPECT(sawNonZero);

        // Verify generation reset drops stale writes cleanly.
        port8k.resetSession(2u, false);
        EXPECT(!port8k.pushUplink(tone8k.data(), tone8k.size(), 1u));

        pjsua_conf_disconnect(port8k.getPortId(), port16k.getPortId());
        port8k.destroy();
        port16k.destroy();

        gsm2sip::updateAllowedServerIps({"172.16.10.113"});
        gsm2sip::uninstallSipFilter();
        EXPECT(!gsm2sip::isSipFilterInstalled());

        ep.libDestroy();
    } catch (const pj::Error& err) {
        std::fprintf(stderr, "PJ::Error: %s\n", err.info().c_str());
        return 1;
    } catch (const std::exception& ex) {
        std::fprintf(stderr, "std::exception: %s\n", ex.what());
        return 1;
    }

    if (g_failures > 0) {
        std::fprintf(stderr, "test_pjsip_integration FAILED (%d failures)\n", g_failures);
        return 1;
    }
    std::printf("test_pjsip_integration PASSED\n");
    return 0;
}
