#pragma once

// Entrada do modelo de estrutura (All-In-One): o espectrograma que o allin1 calcula com o madmom, para cada um dos
// 4 stems do HT-Demucs. Mono, 44,1 kHz, quadros de 2048 amostras a cada 441 (100 por segundo, centrados), janela
// de Hann, módulo dos 1024 primeiros bins, banco de filtros triangulares logarítmico (12 por oitava, 30-17000 Hz,
// normalizados, sem repetir bin: 81 bandas) e log10(1 + x). Validado contra o madmom portado em
// tools/allin1-poc/madmom_port.py.

#include <cstdint>
#include <vector>

namespace trakvion {
namespace analyzer {

constexpr int kSampleRate = 44100;
constexpr int kFps = 100;
constexpr int kFrameSize = 2048;
constexpr int kHopSize = kSampleRate / kFps;  // 441
constexpr int kStems = 4;                     // baixo, bateria, outros, vocais (ordem do allin1)

// Bandas do banco de filtros (81). Sai do mesmo cálculo do madmom; conferido no teste.
int numBands();

// Quadros de um sinal de [samples] amostras: ceil(samples / 441).
int64_t numFrames(int64_t samples);

// Espectrograma de um sinal mono em [-1, 1] (float, como o int16 do madmom dividido por 32767):
// out[quadro * numBands() + banda], com numFrames(samples) quadros.
void spectrogram(const float* mono, int64_t samples, std::vector<float>& out);

}  // namespace analyzer
}  // namespace trakvion
