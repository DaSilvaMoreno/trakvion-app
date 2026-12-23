#include "engine/Resampler.h"

#include <algorithm>

namespace trakvion {

int64_t resampledFrameCount(int64_t inFrames, int32_t inRate, int32_t outRate) {
    if (inFrames <= 0 || inRate <= 0 || outRate <= 0) return 0;
    if (inRate == outRate) return inFrames;
    int64_t scaled;
    int64_t rounded;
    if (__builtin_mul_overflow(inFrames, static_cast<int64_t>(outRate), &scaled) ||
        __builtin_add_overflow(scaled, static_cast<int64_t>(inRate) - 1, &rounded)) {
        return -1;
    }
    return rounded / inRate;
}

void resampleHermite(const float* in, int64_t inFrames, int32_t channels, int32_t inRate,
                     int32_t outRate, float* out, int64_t outFrames) {
    const int64_t last = inFrames - 1;
    auto sample = [&](int64_t frame, int32_t channel) {
        const int64_t clamped = std::clamp<int64_t>(frame, 0, last);
        return in[clamped * channels + channel];
    };

    for (int64_t i = 0; i < outFrames; ++i) {
        // Posição exata na entrada como fração racional, sem acumular erro de ponto flutuante.
        const int64_t numerator = i * inRate;
        const int64_t index = numerator / outRate;
        const float t = static_cast<float>(numerator % outRate) / static_cast<float>(outRate);

        for (int32_t c = 0; c < channels; ++c) {
            out[i * channels + c] =
                hermite(sample(index - 1, c), sample(index, c), sample(index + 1, c), sample(index + 2, c), t);
        }
    }
}

}  // namespace trakvion
