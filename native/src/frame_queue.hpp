#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <cstring>

namespace gsm2sip {

/**
 * Lock-free Single-Producer Single-Consumer (SPSC) queue of 20 ms mono PCM16 frames.
 *
 * Design invariants (per PJSIP migration plan):
 *  - ZERO pjlib/pjmedia calls and ZERO mutexes on push/pop so Kotlin audio threads
 *    do NOT need pj_thread_register / libRegisterThread and PJSIP media thread
 *    never blocks or calls into Java.
 *  - Empty pop writes exact zeros (silence) and increments underruns.
 *  - Generation fencing: reset(newGen) advances activeGeneration_; stale writes
 *    from a previous call's lingering thread are rejected, and any in-flight slot
 *    tagged with an old generation is lazily discarded on pop() without racing on
 *    head/tail indices.
 *  - Clock-drift protection: when queue depth stays above targetFrames for
 *    driftHighStreakLimit consecutive pops, consumer drops the quieter of the
 *    next two 20 ms frames while preserving temporal order.
 */
class FrameQueue {
public:
    static constexpr uint32_t kFrameDurationMs = 20;
    static constexpr uint32_t kMaxSamplesPerFrame = 320; // 20 ms @ 16 kHz mono
    static constexpr uint32_t kRingCapacity = 16;        // Power of 2 (up to 300 ms)
    static constexpr uint32_t kRingMask = kRingCapacity - 1;

    struct Stats {
        uint32_t depthFrames = 0;
        uint64_t underruns = 0;
        uint64_t overruns = 0;
        uint64_t droppedDrift = 0;
        uint64_t staleWrites = 0;
        uint64_t framesWritten = 0;
        uint64_t framesRead = 0;
        uint32_t activeGeneration = 0;
        bool wasEmpty = true;
    };

    explicit FrameQueue(
        uint32_t sampleRateHz = 16000,
        uint32_t targetFrames = 2,          // 40 ms initial target
        uint32_t maxFrames = 6,             // 120 ms initial upper bound
        uint32_t driftHighStreakLimit = 5   // 100 ms sustained excess before dropping 1 frame
    ) noexcept
        : sampleRateHz_(sampleRateHz == 8000 ? 8000u : 16000u),
          samplesPerFrame_(sampleRateHz_ / (1000u / kFrameDurationMs)),
          targetFrames_(clampTarget(targetFrames, maxFrames)),
          maxFrames_(clampMax(maxFrames)),
          driftHighStreakLimit_(driftHighStreakLimit == 0 ? 1u : driftHighStreakLimit) {}

    uint32_t sampleRateHz() const noexcept { return sampleRateHz_; }
    uint32_t samplesPerFrame() const noexcept { return samplesPerFrame_; }
    size_t bytesPerFrame() const noexcept { return static_cast<size_t>(samplesPerFrame_) * sizeof(int16_t); }
    uint32_t targetFrames() const noexcept { return targetFrames_; }
    uint32_t maxFrames() const noexcept { return maxFrames_; }

    /**
     * Start a new call generation. Safe to call from control thread even if a
     * lingering thread from the previous generation is mid-push: stale slots are
     * rejected on push and lazily drained on pop.
     */
    void reset(uint32_t newGeneration) noexcept {
        activeGeneration_.store(newGeneration, std::memory_order_release);
        wasEmpty_.store(true, std::memory_order_release);
    }

    /**
     * Reset diagnostic counters (intended for start-of-call or test setup).
     */
    void resetStats() noexcept {
        underruns_.store(0, std::memory_order_relaxed);
        overruns_.store(0, std::memory_order_relaxed);
        droppedDrift_.store(0, std::memory_order_relaxed);
        staleWrites_.store(0, std::memory_order_relaxed);
        framesWritten_.store(0, std::memory_order_relaxed);
        framesRead_.store(0, std::memory_order_relaxed);
    }

    uint32_t activeGeneration() const noexcept {
        return activeGeneration_.load(std::memory_order_acquire);
    }

    /**
     * Producer side: enqueue one 20 ms PCM16 frame for the given call generation.
     * Returns false if generation is stale, sampleCount mismatches, or queue is full.
     */
    bool push(const int16_t* pcm, size_t sampleCount, uint32_t generation) noexcept {
        if (pcm == nullptr || sampleCount != samplesPerFrame_) {
            return false;
        }
        if (generation != activeGeneration_.load(std::memory_order_acquire)) {
            staleWrites_.fetch_add(1, std::memory_order_relaxed);
            return false;
        }

        const uint32_t tail = tail_.load(std::memory_order_relaxed);
        const uint32_t head = head_.load(std::memory_order_acquire);
        const uint32_t depth = tail - head;
        if (depth >= maxFrames_ || depth >= (kRingCapacity - 1u)) {
            overruns_.fetch_add(1, std::memory_order_relaxed);
            return false;
        }

        Slot& slot = slots_[tail & kRingMask];
        std::memcpy(slot.samples, pcm, bytesPerFrame());
        slot.energy = computeEnergy(pcm, samplesPerFrame_);
        slot.generation = generation;

        tail_.store(tail + 1u, std::memory_order_release);
        framesWritten_.fetch_add(1, std::memory_order_relaxed);
        return true;
    }

    /**
     * Consumer side: dequeue one 20 ms PCM16 frame.
     * Always fills outPcm with samplesPerFrame() samples:
     *  - returns true if real audio was dequeued;
     *  - returns false and writes exact zeros on underrun (empty queue).
     * If outWasEmpty is non-null, receives true when the queue had been empty
     * since the previous successful pop (for fade-in support).
     */
    bool pop(int16_t* outPcm, size_t sampleCount, bool* outWasEmpty = nullptr) noexcept {
        if (outPcm == nullptr || sampleCount != samplesPerFrame_) {
            return false;
        }

        const uint32_t activeGen = activeGeneration_.load(std::memory_order_acquire);
        uint32_t head = head_.load(std::memory_order_relaxed);
        const uint32_t tail = tail_.load(std::memory_order_acquire);

        // Lazily drop any frames belonging to an older generation.
        while (head != tail) {
            if (slots_[head & kRingMask].generation == activeGen) {
                break;
            }
            ++head;
        }

        const uint32_t depth = tail - head;
        if (depth == 0u) {
            head_.store(head, std::memory_order_release);
            std::memset(outPcm, 0, bytesPerFrame());
            underruns_.fetch_add(1, std::memory_order_relaxed);
            wasEmpty_.store(true, std::memory_order_release);
            highDepthStreak_ = 0u;
            if (outWasEmpty != nullptr) {
                *outWasEmpty = true;
            }
            return false;
        }

        // Check for sustained clock drift (depth above targetFrames).
        if (depth > targetFrames_) {
            ++highDepthStreak_;
        } else {
            highDepthStreak_ = 0u;
        }

        if (highDepthStreak_ >= driftHighStreakLimit_ && depth >= 2u) {
            const Slot& first = slots_[head & kRingMask];
            const Slot& second = slots_[(head + 1u) & kRingMask];
            if (second.generation == activeGen) {
                // Drop the quieter of the two frames while keeping order.
                const Slot& chosen = (first.energy <= second.energy) ? second : first;
                std::memcpy(outPcm, chosen.samples, bytesPerFrame());
                head_.store(head + 2u, std::memory_order_release);
                droppedDrift_.fetch_add(1, std::memory_order_relaxed);
                highDepthStreak_ = 0u;

                const bool prevEmpty = wasEmpty_.exchange(false, std::memory_order_acq_rel);
                if (outWasEmpty != nullptr) {
                    *outWasEmpty = prevEmpty;
                }
                framesRead_.fetch_add(1, std::memory_order_relaxed);
                return true;
            }
        }

        const Slot& slot = slots_[head & kRingMask];
        std::memcpy(outPcm, slot.samples, bytesPerFrame());
        head_.store(head + 1u, std::memory_order_release);

        const bool prevEmpty = wasEmpty_.exchange(false, std::memory_order_acq_rel);
        if (outWasEmpty != nullptr) {
            *outWasEmpty = prevEmpty;
        }
        framesRead_.fetch_add(1, std::memory_order_relaxed);
        return true;
    }

    uint32_t depthFrames() const noexcept {
        const uint32_t tail = tail_.load(std::memory_order_acquire);
        const uint32_t head = head_.load(std::memory_order_acquire);
        return tail - head;
    }

    Stats snapshot() const noexcept {
        Stats s;
        s.depthFrames = depthFrames();
        s.underruns = underruns_.load(std::memory_order_relaxed);
        s.overruns = overruns_.load(std::memory_order_relaxed);
        s.droppedDrift = droppedDrift_.load(std::memory_order_relaxed);
        s.staleWrites = staleWrites_.load(std::memory_order_relaxed);
        s.framesWritten = framesWritten_.load(std::memory_order_relaxed);
        s.framesRead = framesRead_.load(std::memory_order_relaxed);
        s.activeGeneration = activeGeneration_.load(std::memory_order_acquire);
        s.wasEmpty = wasEmpty_.load(std::memory_order_acquire);
        return s;
    }

private:
    struct Slot {
        uint32_t generation = 0;
        uint64_t energy = 0;
        int16_t samples[kMaxSamplesPerFrame]{};
    };

    static uint32_t clampMax(uint32_t maxFrames) noexcept {
        if (maxFrames < 2u) return 2u;
        if (maxFrames >= kRingCapacity) return kRingCapacity - 1u;
        return maxFrames;
    }

    static uint32_t clampTarget(uint32_t targetFrames, uint32_t maxFrames) noexcept {
        const uint32_t clampedMax = clampMax(maxFrames);
        if (targetFrames < 1u) return 1u;
        if (targetFrames >= clampedMax) return clampedMax - 1u;
        return targetFrames;
    }

    static uint64_t computeEnergy(const int16_t* pcm, uint32_t count) noexcept {
        uint64_t sum = 0;
        for (uint32_t i = 0; i < count; ++i) {
            const int32_t v = pcm[i];
            sum += static_cast<uint64_t>(v < 0 ? -v : v);
        }
        return sum;
    }

    uint32_t sampleRateHz_;
    uint32_t samplesPerFrame_;
    uint32_t targetFrames_;
    uint32_t maxFrames_;
    uint32_t driftHighStreakLimit_;

    Slot slots_[kRingCapacity]{};

    alignas(64) std::atomic<uint32_t> head_{0};
    alignas(64) std::atomic<uint32_t> tail_{0};
    alignas(64) std::atomic<uint32_t> activeGeneration_{0};

    std::atomic<uint64_t> underruns_{0};
    std::atomic<uint64_t> overruns_{0};
    std::atomic<uint64_t> droppedDrift_{0};
    std::atomic<uint64_t> staleWrites_{0};
    std::atomic<uint64_t> framesWritten_{0};
    std::atomic<uint64_t> framesRead_{0};
    std::atomic<bool> wasEmpty_{true};

    // Consumer-thread-only state (not touched by producer or control thread).
    uint32_t highDepthStreak_{0};
};

} // namespace gsm2sip
