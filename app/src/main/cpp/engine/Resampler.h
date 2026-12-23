#pragma once

#include <cstdint>

namespace trakvion {

// Número de frames após converter `inFrames` de `inRate` para `outRate` (arredondado para cima).
// Deve ser igual a PlaybackPlanning.resampledFrames em Kotlin. Retorna -1 se a conta estourar.
int64_t resampledFrameCount(int64_t inFrames, int32_t inRate, int32_t outRate);

// Interpolação Hermite de 4 pontos entre x0 e x1, com t em [0, 1). Usada pelo conversor de
// buffer completo e pelo leitor em blocos, para que os dois produzam valores idênticos.
inline float hermite(float xm1, float x0, float x1, float x2, float t) {
    const float c1 = 0.5f * (x1 - xm1);
    const float c2 = xm1 - 2.5f * x0 + 2.0f * x1 - 0.5f * x2;
    const float c3 = 0.5f * (x2 - xm1) + 1.5f * (x0 - x1);
    return ((c3 * t + c2) * t + c1) * t + x0;
}

// Conversão de taxa de amostragem por interpolação Hermite de 4 pontos, sobre um buffer
// intercalado completo. Não aplica filtro anti-aliasing ao reduzir a taxa.
void resampleHermite(const float* in, int64_t inFrames, int32_t channels, int32_t inRate,
                     int32_t outRate, float* out, int64_t outFrames);

}  // namespace trakvion
