#include "engine/Transposer.h"

#include <algorithm>

#include "third_party/signalsmith/signalsmith-stretch.h"

namespace trakvion {

struct Transposer::Impl {
    signalsmith::stretch::SignalsmithStretch<float> stretch;
};

Transposer::Transposer() : impl_(std::make_unique<Impl>()) {
    for (auto& channel : in_) channel.assign(kMaxFrames, 0.0f);
    for (auto& channel : out_) channel.assign(kMaxFrames, 0.0f);
}

Transposer::~Transposer() = default;

void Transposer::configure(int32_t rate) {
    if (rate <= 0 || rate == rate_) return;
    // Preset padrão (blocos de 120 ms) com o cálculo espalhado pelas amostras: o custo de cada
    // bloco do áudio fica parecido, sem picos que estourem o callback.
    impl_->stretch.presetDefault(2, static_cast<float>(rate), true);
    rate_ = rate;
    latency_ = impl_->stretch.inputLatency() + impl_->stretch.outputLatency();
    delayRing_.assign(2 * static_cast<size_t>(latency_), 0.0f);
    delayPos_ = 0;
    appliedSemitones_ = 0;
    impl_->stretch.setTransposeSemitones(0.0f);
    impl_->stretch.reset();
}

void Transposer::setSemitones(int32_t semitones) {
    semitones_.store(std::clamp(semitones, kMinSemitones, kMaxSemitones), std::memory_order_relaxed);
}

void Transposer::reset() {
    if (rate_ <= 0) return;
    impl_->stretch.reset();
    std::fill(delayRing_.begin(), delayRing_.end(), 0.0f);
    delayPos_ = 0;
}

void Transposer::delay(float* interleaved, int32_t frames) {
    if (delayRing_.empty()) return;
    const size_t length = delayRing_.size() / 2;
    for (int32_t i = 0; i < frames; ++i) {
        float* slot = &delayRing_[2 * delayPos_];
        const float left = slot[0];
        const float right = slot[1];
        slot[0] = interleaved[2 * i];
        slot[1] = interleaved[2 * i + 1];
        interleaved[2 * i] = left;
        interleaved[2 * i + 1] = right;
        if (++delayPos_ == length) delayPos_ = 0;
    }
}

void Transposer::process(float* interleaved, int32_t frames) {
    if (rate_ <= 0 || frames <= 0) return;
    const int32_t wanted = semitones_.load(std::memory_order_relaxed);
    if (wanted != appliedSemitones_) {
        // A troca de tom é contínua: a biblioteca passa a usar o novo fator no próximo bloco.
        impl_->stretch.setTransposeSemitones(static_cast<float>(wanted));
        appliedSemitones_ = wanted;
    }
    for (int32_t done = 0; done < frames;) {
        const int32_t count = std::min(kMaxFrames, frames - done);
        float* chunk = interleaved + 2 * static_cast<size_t>(done);
        for (int32_t i = 0; i < count; ++i) {
            in_[0][static_cast<size_t>(i)] = chunk[2 * i];
            in_[1][static_cast<size_t>(i)] = chunk[2 * i + 1];
        }
        float* inputs[2] = {in_[0].data(), in_[1].data()};
        float* outputs[2] = {out_[0].data(), out_[1].data()};
        impl_->stretch.process(inputs, count, outputs, count);
        for (int32_t i = 0; i < count; ++i) {
            chunk[2 * i] = out_[0][static_cast<size_t>(i)];
            chunk[2 * i + 1] = out_[1][static_cast<size_t>(i)];
        }
        done += count;
    }
}

}  // namespace trakvion
