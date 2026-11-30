#include "frame_queue.hpp"

#include <array>
#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <thread>
#include <vector>

namespace {

int g_failures = 0;

void expect(bool cond, const char* expr, int line) {
    if (!cond) {
        std::fprintf(stderr, "FAIL [test_frame_queue.cpp:%d]: %s\n", line, expr);
        ++g_failures;
    }
}

#define EXPECT(expr) expect((expr), #expr, __LINE__)

void fillConstant(std::vector<int16_t>& buf, int16_t value) {
    for (auto& s : buf) {
        s = value;
    }
}

void testEmptyUnderrunZeros() {
    gsm2sip::FrameQueue q(16000, 2, 6);
    EXPECT(q.sampleRateHz() == 16000u);
    EXPECT(q.samplesPerFrame() == 320u);
    EXPECT(q.bytesPerFrame() == 640u);

    std::vector<int16_t> out(320, 12345);
    bool wasEmpty = false;
    const bool ok = q.pop(out.data(), out.size(), &wasEmpty);
    EXPECT(!ok);
    EXPECT(wasEmpty);
    for (int16_t s : out) {
        EXPECT(s == 0);
    }

    const auto stats = q.snapshot();
    EXPECT(stats.underruns == 1u);
    EXPECT(stats.depthFrames == 0u);
    EXPECT(stats.wasEmpty);
}

void testFifoAnd8k16kGeometry() {
    for (uint32_t rate : {8000u, 16000u}) {
        const size_t spf = (rate == 8000u) ? 160u : 320u;
        gsm2sip::FrameQueue q(rate, 2, 6);
        q.reset(1u);

        std::vector<int16_t> in1(spf, 100);
        std::vector<int16_t> in2(spf, -250);
        EXPECT(q.push(in1.data(), spf, 1u));
        EXPECT(q.push(in2.data(), spf, 1u));
        EXPECT(q.depthFrames() == 2u);

        // Wrong sample count must be rejected.
        EXPECT(!q.push(in1.data(), spf - 1, 1u));

        std::vector<int16_t> out(spf, 0);
        bool wasEmpty = false;
        EXPECT(q.pop(out.data(), spf, &wasEmpty));
        EXPECT(wasEmpty); // First pop after empty triggers fade-in flag
        EXPECT(out[0] == 100 && out[spf - 1] == 100);

        EXPECT(q.pop(out.data(), spf, &wasEmpty));
        EXPECT(!wasEmpty); // Second contiguous pop does not re-trigger fade-in
        EXPECT(out[0] == -250 && out[spf - 1] == -250);

        EXPECT(!q.pop(out.data(), spf, &wasEmpty));
        EXPECT(wasEmpty);
        EXPECT(out[0] == 0);
    }
}

void testOverrunWhenReaderStalls() {
    gsm2sip::FrameQueue q(16000, 2, 4);
    q.reset(7u);

    std::vector<int16_t> frame(320, 500);
    for (int i = 0; i < 4; ++i) {
        EXPECT(q.push(frame.data(), frame.size(), 7u));
    }
    // 5th push exceeds maxFrames=4 -> overrun
    EXPECT(!q.push(frame.data(), frame.size(), 7u));
    EXPECT(!q.push(frame.data(), frame.size(), 7u));

    const auto stats = q.snapshot();
    EXPECT(stats.depthFrames == 4u);
    EXPECT(stats.framesWritten == 4u);
    EXPECT(stats.overruns == 2u);
}

void testClockDriftDropsQuieterFrameAndPreservesOrder() {
    // targetFrames=2, maxFrames=6, driftHighStreakLimit=3
    gsm2sip::FrameQueue q(8000, 2, 6, 3);
    q.reset(1u);

    std::vector<int16_t> f1(160), f2(160), f3(160), f4(160), f5(160), f6(160);
    fillConstant(f1, 1000);
    fillConstant(f2, 2000);
    fillConstant(f3, 50);    // quiet frame
    fillConstant(f4, 8000);  // loud frame
    fillConstant(f5, 3000);
    fillConstant(f6, 4000);

    // Push 6 frames so depth stays > targetFrames (2) across first 3 pops.
    EXPECT(q.push(f1.data(), 160, 1u));
    EXPECT(q.push(f2.data(), 160, 1u));
    EXPECT(q.push(f3.data(), 160, 1u));
    EXPECT(q.push(f4.data(), 160, 1u));
    EXPECT(q.push(f5.data(), 160, 1u));
    EXPECT(q.push(f6.data(), 160, 1u));

    std::vector<int16_t> out(160, 0);
    // Pop 1: depth=6 > 2 -> streak=1 -> normal pop f1
    EXPECT(q.pop(out.data(), 160));
    EXPECT(out[0] == 1000);

    // Pop 2: depth=5 > 2 -> streak=2 -> normal pop f2
    EXPECT(q.pop(out.data(), 160));
    EXPECT(out[0] == 2000);

    // Pop 3: depth=4 > 2 -> streak=3 == limit -> compares f3 (energy 50) vs f4 (8000),
    // drops quieter f3 and returns louder f4!
    EXPECT(q.pop(out.data(), 160));
    EXPECT(out[0] == 8000);
    EXPECT(q.snapshot().droppedDrift == 1u);

    // Remaining frames must arrive strictly in temporal order: f5, f6
    EXPECT(q.pop(out.data(), 160));
    EXPECT(out[0] == 3000);
    EXPECT(q.pop(out.data(), 160));
    EXPECT(out[0] == 4000);
    EXPECT(!q.pop(out.data(), 160));
}

void testGenerationFencingRejectsStaleAndDrainsOld() {
    gsm2sip::FrameQueue q(16000, 2, 6);
    q.reset(10u);

    std::vector<int16_t> oldFrame(320, 777);
    EXPECT(q.push(oldFrame.data(), 320, 10u));
    EXPECT(q.push(oldFrame.data(), 320, 10u));

    // Advance generation as if call ended and new call started.
    q.reset(11u);

    // Stale thread trying to write generation 10 must be rejected.
    EXPECT(!q.push(oldFrame.data(), 320, 10u));
    EXPECT(q.snapshot().staleWrites == 1u);

    // Pop before any gen-11 frame arrives must lazily drain old gen-10 slots and return zeros!
    std::vector<int16_t> out(320, 999);
    bool wasEmpty = false;
    EXPECT(!q.pop(out.data(), 320, &wasEmpty));
    EXPECT(wasEmpty);
    EXPECT(out[0] == 0);

    // Now write gen-11 frame and verify clean pop.
    std::vector<int16_t> newFrame(320, -4321);
    EXPECT(q.push(newFrame.data(), 320, 11u));
    EXPECT(q.pop(out.data(), 320, &wasEmpty));
    EXPECT(wasEmpty);
    EXPECT(out[0] == -4321);
}

void testSpscConcurrentStressLossless() {
    constexpr int kTotalFrames = 5000;
    // Set driftHighStreakLimit above kTotalFrames to test strict lossless SPSC ordering.
    gsm2sip::FrameQueue q(16000, 4, 12, static_cast<uint32_t>(kTotalFrames + 10));
    q.reset(42u);

    std::atomic<bool> producerDone{false};
    int lastSeenSeq = -1;
    int goodFrames = 0;

    std::thread producer([&]() {
        std::vector<int16_t> frame(320);
        for (int seq = 0; seq < kTotalFrames; ++seq) {
            const int16_t marker = static_cast<int16_t>(seq & 0x7FFF);
            fillConstant(frame, marker);
            while (!q.push(frame.data(), frame.size(), 42u)) {
                std::this_thread::yield();
            }
        }
        producerDone.store(true, std::memory_order_release);
    });

    std::thread consumer([&]() {
        std::vector<int16_t> out(320);
        while (!producerDone.load(std::memory_order_acquire) || q.depthFrames() > 0) {
            if (q.pop(out.data(), out.size())) {
                const int16_t first = out[0];
                bool intact = true;
                for (size_t i = 1; i < out.size(); ++i) {
                    if (out[i] != first) {
                        intact = false;
                        break;
                    }
                }
                EXPECT(intact);
                EXPECT(first == static_cast<int16_t>((lastSeenSeq + 1) & 0x7FFF));
                lastSeenSeq = (lastSeenSeq + 1);
                ++goodFrames;
            } else {
                std::this_thread::yield();
            }
        }
    });

    producer.join();
    consumer.join();

    EXPECT(goodFrames == kTotalFrames);
    EXPECT(lastSeenSeq == kTotalFrames - 1);
    EXPECT(q.snapshot().droppedDrift == 0u);
}

void testSpscConcurrentStressWithDriftDrop() {
    constexpr int kTotalFrames = 2000;
    gsm2sip::FrameQueue q(16000, 2, 6, 5);
    q.reset(99u);

    std::atomic<bool> producerDone{false};
    int lastSeenSeq = -1;
    int poppedCount = 0;

    std::thread producer([&]() {
        std::vector<int16_t> frame(320);
        for (int seq = 0; seq < kTotalFrames; ++seq) {
            fillConstant(frame, static_cast<int16_t>(seq));
            while (!q.push(frame.data(), frame.size(), 99u)) {
                std::this_thread::yield();
            }
        }
        producerDone.store(true, std::memory_order_release);
    });

    std::thread consumer([&]() {
        std::vector<int16_t> out(320);
        while (!producerDone.load(std::memory_order_acquire) || q.depthFrames() > 0) {
            if (q.pop(out.data(), out.size())) {
                const int16_t first = out[0];
                bool intact = true;
                for (size_t i = 1; i < out.size(); ++i) {
                    if (out[i] != first) {
                        intact = false;
                        break;
                    }
                }
                EXPECT(intact);
                // Even with drift drops, sequence numbers MUST remain strictly increasing.
                EXPECT(static_cast<int>(first) > lastSeenSeq);
                lastSeenSeq = static_cast<int>(first);
                ++poppedCount;
            } else {
                std::this_thread::yield();
            }
        }
    });

    producer.join();
    consumer.join();

    const auto stats = q.snapshot();
    EXPECT(static_cast<uint64_t>(poppedCount) + stats.droppedDrift == static_cast<uint64_t>(kTotalFrames));
}

} // namespace

int main() {
    testEmptyUnderrunZeros();
    testFifoAnd8k16kGeometry();
    testOverrunWhenReaderStalls();
    testClockDriftDropsQuieterFrameAndPreservesOrder();
    testGenerationFencingRejectsStaleAndDrainsOld();
    testSpscConcurrentStressLossless();
    testSpscConcurrentStressWithDriftDrop();

    if (g_failures > 0) {
        std::fprintf(stderr, "test_frame_queue FAILED (%d failures)\n", g_failures);
        return 1;
    }
    std::printf("test_frame_queue PASSED (7 suites)\n");
    return 0;
}
