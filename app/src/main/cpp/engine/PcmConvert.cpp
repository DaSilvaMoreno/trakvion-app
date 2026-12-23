#include "engine/PcmConvert.h"

#include <cmath>
#include <cstring>

namespace trakvion {

bool isValidEncoding(int32_t code) {
    return code >= static_cast<int32_t>(PcmEncoding::U8) && code <= static_cast<int32_t>(PcmEncoding::F32);
}

int32_t bytesPerSample(PcmEncoding encoding) {
    switch (encoding) {
        case PcmEncoding::U8: return 1;
        case PcmEncoding::S16: return 2;
        case PcmEncoding::S24: return 3;
        case PcmEncoding::S32: return 4;
        case PcmEncoding::F32: return 4;
    }
    return 0;
}

static inline uint32_t readLe32(const uint8_t* p) {
    return static_cast<uint32_t>(p[0]) | (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) | (static_cast<uint32_t>(p[3]) << 24);
}

void convertToFloat(const uint8_t* src, PcmEncoding encoding, size_t sampleCount, float* dst) {
    switch (encoding) {
        case PcmEncoding::U8:
            for (size_t i = 0; i < sampleCount; ++i) {
                dst[i] = (static_cast<int32_t>(src[i]) - 128) * (1.0f / 128.0f);
            }
            break;
        case PcmEncoding::S16:
            for (size_t i = 0; i < sampleCount; ++i) {
                const uint8_t* p = src + i * 2;
                const auto value = static_cast<int16_t>(static_cast<uint16_t>(p[0] | (p[1] << 8)));
                dst[i] = value * (1.0f / 32768.0f);
            }
            break;
        case PcmEncoding::S24:
            for (size_t i = 0; i < sampleCount; ++i) {
                const uint8_t* p = src + i * 3;
                const uint32_t raw = static_cast<uint32_t>(p[0]) | (static_cast<uint32_t>(p[1]) << 8) |
                                     (static_cast<uint32_t>(p[2]) << 16);
                // Desloca para os bits altos e volta com sinal para estender o bit 23.
                const int32_t value = static_cast<int32_t>(raw << 8) >> 8;
                dst[i] = static_cast<float>(value) * (1.0f / 8388608.0f);
            }
            break;
        case PcmEncoding::S32:
            for (size_t i = 0; i < sampleCount; ++i) {
                const auto value = static_cast<int32_t>(readLe32(src + i * 4));
                dst[i] = static_cast<float>(static_cast<double>(value) / 2147483648.0);
            }
            break;
        case PcmEncoding::F32:
            for (size_t i = 0; i < sampleCount; ++i) {
                const uint32_t bits = readLe32(src + i * 4);
                float value;
                std::memcpy(&value, &bits, sizeof(value));
                dst[i] = std::isfinite(value) ? value : 0.0f;
            }
            break;
    }
}

}  // namespace trakvion
