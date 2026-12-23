#pragma once

#include <cstddef>
#include <cstdint>

namespace trakvion {

// Os valores precisam ser iguais a PcmEncoding.nativeCode em Kotlin.
enum class PcmEncoding : int32_t {
    U8 = 1,
    S16 = 2,
    S24 = 3,
    S32 = 4,
    F32 = 5,
};

bool isValidEncoding(int32_t code);

int32_t bytesPerSample(PcmEncoding encoding);

// Converte `sampleCount` amostras little-endian em float no intervalo [-1, 1].
// Amostras float não finitas (NaN, infinito) viram 0.
void convertToFloat(const uint8_t* src, PcmEncoding encoding, size_t sampleCount, float* dst);

}  // namespace trakvion
