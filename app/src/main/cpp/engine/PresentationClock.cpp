#include "engine/PresentationClock.h"

#include <algorithm>

namespace trakvion {

void PresentationClock::record(int64_t sessionStart, int32_t frames, int32_t advanced, uint32_t epoch) {
    const uint64_t index = count_.load(std::memory_order_relaxed);
    Slot& slot = slots_[index % kSlots];
    const int64_t start = delivered_.load(std::memory_order_relaxed);

    slot.sequence.fetch_add(1, std::memory_order_acq_rel);  // Ímpar: escrevendo.
    slot.deliveredStart.store(start, std::memory_order_relaxed);
    slot.sessionStart.store(sessionStart, std::memory_order_relaxed);
    slot.frames.store(frames, std::memory_order_relaxed);
    slot.advanced.store(advanced, std::memory_order_relaxed);
    slot.epoch.store(epoch, std::memory_order_relaxed);
    slot.sequence.fetch_add(1, std::memory_order_release);  // Par: pronto.

    delivered_.store(start + frames, std::memory_order_release);
    count_.store(index + 1, std::memory_order_release);
}

int64_t PresentationClock::sessionPositionAt(int64_t delivered, uint32_t currentEpoch, int64_t fallback) const {
    const uint64_t count = count_.load(std::memory_order_acquire);
    if (count == 0) return fallback;
    const uint64_t oldest = count > static_cast<uint64_t>(kSlots) ? count - kSlots : 0;

    // Do mais recente para o mais antigo: o frame audível costuma estar a poucos callbacks atrás.
    for (uint64_t i = count; i > oldest; --i) {
        const Slot& slot = slots_[(i - 1) % kSlots];
        for (int attempt = 0; attempt < 4; ++attempt) {
            const uint32_t before = slot.sequence.load(std::memory_order_acquire);
            if (before & 1u) continue;  // Sendo escrito agora.
            const int64_t start = slot.deliveredStart.load(std::memory_order_relaxed);
            const int64_t session = slot.sessionStart.load(std::memory_order_relaxed);
            const int32_t frames = slot.frames.load(std::memory_order_relaxed);
            const int32_t advanced = slot.advanced.load(std::memory_order_relaxed);
            const uint32_t epoch = slot.epoch.load(std::memory_order_relaxed);
            std::atomic_thread_fence(std::memory_order_acquire);
            if (slot.sequence.load(std::memory_order_relaxed) != before) continue;  // Leitura rasgada.

            if (delivered < start) break;  // Está num trecho mais antigo.
            if (epoch != currentEpoch) return fallback;
            const int64_t offset = std::min<int64_t>(delivered - start, frames);
            // Dentro do trecho, a sessão só anda até o que foi realmente tocado.
            return session + std::min<int64_t>(offset, advanced);
        }
    }
    return fallback;
}

}  // namespace trakvion
