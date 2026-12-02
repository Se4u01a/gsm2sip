#include "gsm_audio_port.hpp"
#include "sip_filter.hpp"

#include <pjsua-lib/pjsua.h>
#include <pjsua2.hpp>

#include <arpa/inet.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstring>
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

class TestEndpoint final : public pj::Endpoint {
public:
    std::atomic<int> expectedSrc{-1};
    std::atomic<int> expectedDst{-1};
    std::atomic<int> connectCallbackCount{0};
    std::atomic<int> lastConnectStatus{-1};

    void onAudioMediaOpCompleted(pj::OnAudioMediaOpCompletedParam& prm) override {
        if (prm.opType == PJMEDIA_CONF_OP_CONNECT_PORTS) {
            const int src = static_cast<int>(prm.opParam.connectInfo.mediaId);
            const int dst = static_cast<int>(prm.opParam.connectInfo.targetMediaId);
            if (src == expectedSrc.load() && dst == expectedDst.load()) {
                lastConnectStatus.store(static_cast<int>(prm.status));
                connectCallbackCount.fetch_add(1);
            }
        }
    }
};

int parsePortFromHostPort(const std::string& hostPort) {
    const size_t colon = hostPort.rfind(':');
    if (colon == std::string::npos) {
        return -1;
    }
    try {
        return std::stoi(hostPort.substr(colon + 1));
    } catch (...) {
        return -1;
    }
}

std::string sendUdpSipAndRecv(int targetPort, const std::string& packetTemplate, int timeoutMs) {
    const int fd = ::socket(AF_INET, SOCK_DGRAM, 0);
    if (fd < 0) {
        return "";
    }

    sockaddr_in local{};
    local.sin_family = AF_INET;
    local.sin_addr.s_addr = ::htonl(INADDR_LOOPBACK);
    local.sin_port = 0;
    if (::bind(fd, reinterpret_cast<sockaddr*>(&local), sizeof(local)) != 0) {
        ::close(fd);
        return "";
    }

    socklen_t localLen = sizeof(local);
    if (::getsockname(fd, reinterpret_cast<sockaddr*>(&local), &localLen) != 0) {
        ::close(fd);
        return "";
    }
    const int clientPort = static_cast<int>(::ntohs(local.sin_port));

    std::string packet = packetTemplate;
    const std::string placeholder = "{CLIENT_PORT}";
    size_t pos = 0;
    while ((pos = packet.find(placeholder, pos)) != std::string::npos) {
        packet.replace(pos, placeholder.size(), std::to_string(clientPort));
    }

    timeval tv{};
    tv.tv_sec = timeoutMs / 1000;
    tv.tv_usec = (timeoutMs % 1000) * 1000;
    ::setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));

    sockaddr_in dest{};
    dest.sin_family = AF_INET;
    dest.sin_addr.s_addr = ::htonl(INADDR_LOOPBACK);
    dest.sin_port = ::htons(static_cast<uint16_t>(targetPort));

    const ssize_t sent = ::sendto(
        fd, packet.data(), packet.size(), 0,
        reinterpret_cast<const sockaddr*>(&dest), sizeof(dest));
    if (sent < 0) {
        ::close(fd);
        return "";
    }

    char buf[4096];
    const ssize_t n = ::recvfrom(fd, buf, sizeof(buf) - 1, 0, nullptr, nullptr);
    ::close(fd);
    if (n <= 0) {
        return "";
    }
    return std::string(buf, static_cast<size_t>(n));
}

bool hasHeaderPrefix(const std::string& sipMessage, const std::string& prefix) {
    size_t pos = 0;
    while (pos < sipMessage.size()) {
        size_t end = sipMessage.find("\r\n", pos);
        if (end == std::string::npos) {
            end = sipMessage.size();
        }
        const std::string line = sipMessage.substr(pos, end - pos);
        if (line.empty()) {
            break; // End of SIP headers
        }
        if (line.rfind(prefix, 0) == 0) {
            return true;
        }
        pos = end + 2;
    }
    return false;
}

std::string extractAllowHeaderLine(const std::string& sipResponse) {
    size_t pos = 0;
    while (pos < sipResponse.size()) {
        size_t end = sipResponse.find("\r\n", pos);
        if (end == std::string::npos) {
            end = sipResponse.size();
        }
        const std::string line = sipResponse.substr(pos, end - pos);
        if (line.rfind("Allow:", 0) == 0 || line.rfind("allow:", 0) == 0) {
            return line;
        }
        pos = end + 2;
    }
    return "";
}

} // namespace

int main() {
    try {
        TestEndpoint ep;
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
        // Start with a non-loopback IP so loopback UDP packets exercise foreign-IP filtering.
        const int filterRc = gsm2sip::installSipFilter({"192.0.2.10"});
        EXPECT(filterRc == PJ_SUCCESS);
        EXPECT(gsm2sip::isSipFilterInstalled());
        EXPECT(pjsip_cfg()->endpt.use_compact_form == PJ_FALSE);

        pj::TransportConfig udpCfg;
        udpCfg.boundAddress = "127.0.0.1";
        udpCfg.port = 0; // Ephemeral port for deterministic host testing
        const pj::TransportId udpId = ep.transportCreate(PJSIP_TRANSPORT_UDP, udpCfg);
        const int udpPort = parsePortFromHostPort(ep.transportGetInfo(udpId).localName);
        EXPECT(udpPort > 0);

        pj::TransportConfig tcpCfg;
        tcpCfg.boundAddress = "127.0.0.1";
        tcpCfg.port = 0;
        ep.transportCreate(PJSIP_TRANSPORT_TCP, tcpCfg);

        ep.libStart();
        ep.audDevManager().setNullDev();

        // Live UDP security filter verification against real PJSIP transport:
        // 1. Foreign OPTIONS -> stateless 403 Forbidden with full SIP header names.
        const std::string foreignOptions =
            "OPTIONS sip:gateway@127.0.0.1:" + std::to_string(udpPort) + " SIP/2.0\r\n"
            "Via: SIP/2.0/UDP 127.0.0.1:{CLIENT_PORT};rport;branch=z9hG4bK-foreign-opt\r\n"
            "Max-Forwards: 70\r\n"
            "From: <sip:scanner@192.0.2.99>;tag=scan1\r\n"
            "To: <sip:gateway@127.0.0.1>\r\n"
            "Call-ID: foreign-opt-1@127.0.0.1\r\n"
            "CSeq: 1 OPTIONS\r\n"
            "Content-Length: 0\r\n\r\n";
        const std::string resp403 = sendUdpSipAndRecv(udpPort, foreignOptions, 1500);
        EXPECT(resp403.find("SIP/2.0 403") != std::string::npos);
        EXPECT(hasHeaderPrefix(resp403, "Via:"));
        EXPECT(hasHeaderPrefix(resp403, "From:"));
        EXPECT(hasHeaderPrefix(resp403, "To:"));
        EXPECT(hasHeaderPrefix(resp403, "Call-ID:"));
        EXPECT(hasHeaderPrefix(resp403, "Content-Length:"));
        EXPECT(!hasHeaderPrefix(resp403, "v:"));
        EXPECT(!hasHeaderPrefix(resp403, "f:"));
        EXPECT(!hasHeaderPrefix(resp403, "t:"));
        EXPECT(!hasHeaderPrefix(resp403, "i:"));
        EXPECT(!hasHeaderPrefix(resp403, "l:"));

        // 2. Foreign ACK -> silently dropped (RFC 3261: never respond to ACK).
        const std::string foreignAck =
            "ACK sip:gateway@127.0.0.1:" + std::to_string(udpPort) + " SIP/2.0\r\n"
            "Via: SIP/2.0/UDP 127.0.0.1:{CLIENT_PORT};rport;branch=z9hG4bK-foreign-ack\r\n"
            "Max-Forwards: 70\r\n"
            "From: <sip:scanner@192.0.2.99>;tag=scan2\r\n"
            "To: <sip:gateway@127.0.0.1>;tag=none\r\n"
            "Call-ID: foreign-ack-1@127.0.0.1\r\n"
            "CSeq: 1 ACK\r\n"
            "Content-Length: 0\r\n\r\n";
        const std::string respAck = sendUdpSipAndRecv(udpPort, foreignAck, 250);
        EXPECT(respAck.empty());

        // 3. Allowed-IP SIP MESSAGE -> 405 Method Not Allowed with full headers and Allow without MESSAGE.
        gsm2sip::updateAllowedServerIps({"127.0.0.1"});
        const std::string allowedMessage =
            "MESSAGE sip:gateway@127.0.0.1:" + std::to_string(udpPort) + " SIP/2.0\r\n"
            "Via: SIP/2.0/UDP 127.0.0.1:{CLIENT_PORT};rport;branch=z9hG4bK-msg-405\r\n"
            "Max-Forwards: 70\r\n"
            "From: <sip:freeswitch@127.0.0.1>;tag=fs1\r\n"
            "To: <sip:gateway@127.0.0.1>\r\n"
            "Call-ID: allowed-msg-1@127.0.0.1\r\n"
            "CSeq: 1 MESSAGE\r\n"
            "Content-Type: text/plain\r\n"
            "Content-Length: 4\r\n\r\n"
            "ping";
        const std::string resp405 = sendUdpSipAndRecv(udpPort, allowedMessage, 1500);
        EXPECT(resp405.find("SIP/2.0 405") != std::string::npos);
        EXPECT(hasHeaderPrefix(resp405, "Via:"));
        EXPECT(hasHeaderPrefix(resp405, "Call-ID:"));
        EXPECT(hasHeaderPrefix(resp405, "Content-Length:"));
        EXPECT(!hasHeaderPrefix(resp405, "v:"));
        EXPECT(!hasHeaderPrefix(resp405, "l:"));
        const std::string allowLine = extractAllowHeaderLine(resp405);
        EXPECT(!allowLine.empty());
        EXPECT(allowLine.find("MESSAGE") == std::string::npos);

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

        // Invalid destination slot must be rejected synchronously before queuing.
        EXPECT(pjsua_conf_connect(port8k.getPortId(), 9999) == PJ_EINVAL);

        port8k.resetSession(1u, true);
        port16k.resetSession(1u, true);

        ep.expectedSrc.store(port8k.getPortId());
        ep.expectedDst.store(port16k.getPortId());
        const pj_status_t connRc = pjsua_conf_connect(port8k.getPortId(), port16k.getPortId());
        EXPECT(connRc == PJ_SUCCESS);

        // Push 5 non-zero 20 ms frames into 8 kHz uplink and let null-dev clock pump them.
        std::vector<int16_t> tone8k(160, 4000);
        for (int i = 0; i < 5; ++i) {
            EXPECT(port8k.pushUplink(tone8k.data(), tone8k.size(), 1u));
        }

        std::this_thread::sleep_for(std::chrono::milliseconds(260));

        // Verify PJSIP 2.18 async onAudioMediaOpCompleted callback reported PJ_SUCCESS.
        EXPECT(ep.connectCallbackCount.load() >= 1);
        EXPECT(ep.lastConnectStatus.load() == PJ_SUCCESS);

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

        // BUG-08 stress test: concurrent atomic_load of published Queues + push/pop while
        // generation resets and port snapshots occur across threads (no mutex on audio hot path).
        {
            std::shared_ptr<gsm2sip::GsmAudioPort::Queues> published8k;
            std::shared_ptr<gsm2sip::GsmAudioPort::Queues> published16k;
            std::atomic_store_explicit(&published8k, port8k.queues(), std::memory_order_release);
            std::atomic_store_explicit(&published16k, port16k.queues(), std::memory_order_release);

            std::atomic<bool> stopStress{false};
            std::atomic<uint32_t> currentGen{3u};
            port8k.resetSession(3u, true);
            port16k.resetSession(3u, true);

            std::thread producer([&]() {
                std::vector<int16_t> buf(160, 1234);
                while (!stopStress.load(std::memory_order_relaxed)) {
                    auto q = std::atomic_load_explicit(&published8k, std::memory_order_acquire);
                    if (q) {
                        q->uplink.push(buf.data(), buf.size(), currentGen.load(std::memory_order_acquire));
                    }
                    std::this_thread::yield();
                }
            });
            std::thread consumer([&]() {
                std::vector<int16_t> buf(320, 0);
                bool wasEmpty = false;
                while (!stopStress.load(std::memory_order_relaxed)) {
                    auto q = std::atomic_load_explicit(&published16k, std::memory_order_acquire);
                    if (q) {
                        q->downlink.pop(buf.data(), buf.size(), &wasEmpty);
                    }
                    std::this_thread::yield();
                }
            });

            for (uint32_t g = 4u; g <= 10u; ++g) {
                std::this_thread::sleep_for(std::chrono::milliseconds(15));
                currentGen.store(g, std::memory_order_release);
                port8k.resetSession(g, false);
                port16k.resetSession(g, false);
            }
            // Clear published pointers while worker threads are still running (simulating destroy).
            std::atomic_store_explicit(
                &published8k, std::shared_ptr<gsm2sip::GsmAudioPort::Queues>{}, std::memory_order_release);
            std::atomic_store_explicit(
                &published16k, std::shared_ptr<gsm2sip::GsmAudioPort::Queues>{}, std::memory_order_release);
            std::this_thread::sleep_for(std::chrono::milliseconds(15));
            stopStress.store(true, std::memory_order_relaxed);
            producer.join();
            consumer.join();
            EXPECT(port8k.uplinkStats().framesWritten > 0u);
        }

        pjsua_conf_disconnect(port8k.getPortId(), port16k.getPortId());
        port8k.destroy();
        port16k.destroy();

        // Intentionally destroy Endpoint WITHOUT calling uninstallSipFilter() to verify
        // that pjsip_module::unload clears g_installed so subsequent Endpoint restarts
        // always re-register the security filter.
        ep.libDestroy();
        EXPECT(!gsm2sip::isSipFilterInstalled());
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
