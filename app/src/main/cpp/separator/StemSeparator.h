#pragma once

// Separação de faixas por IA (HT-Demucs v4): a receita do Demucs (normalização, trechos de 7,8 s com
// sobreposição, STFT/iSTFT) em C++, com a rede rodando num Backend (ONNX Runtime no PC; Core ML ou
// outro motor depois). Conferida contra o Demucs oficial por separator/tools/check_onnx.py.
// Sem dependência de Android, Windows ou JNI: o mesmo arquivo serve a todas as plataformas.

#include <cstdint>
#include <functional>
#include <string>
#include <vector>

namespace trakvion {
namespace separator {

constexpr int kSources = 4;             // Ordem do modelo: bateria, baixo, outros, vocais.
constexpr int kSampleRate = 44100;
constexpr int kSegment = 343980;        // int(39/5 * 44100): o trecho de treino do HT-Demucs.
constexpr int kNfft = 4096;
constexpr int kHop = 1024;
constexpr int kBins = kNfft / 2;        // 2048 (a última faixa de frequência fica de fora).
constexpr int kFrames = (kSegment + kHop - 1) / kHop;  // 336
constexpr double kOverlap = 0.25;

// Roda a rede num trecho. Tamanhos fixos (ver tools/export_htdemucs_onnx.py):
//   mix      [2, kSegment]                       entrada
//   spec     [4, kBins, kFrames]                 entrada (L.re, L.im, R.re, R.im)
//   specOut  [kSources, 4, kBins, kFrames]       saída
//   waveOut  [kSources, 2, kSegment]             saída
class Backend {
public:
    virtual ~Backend() = default;
    virtual bool run(const float* mix, const float* spec, float* specOut, float* waveOut, std::string& error) = 0;
};

// Lê `count` quadros estéreo intercalados (L, R) a 44,1 kHz a partir do quadro `frame` em `out`.
// Antes do começo ou depois do fim, o separador não pede nada (completa com zero sozinho).
using ReadFn = std::function<bool(int64_t frame, int32_t count, float* out)>;
// Recebe quadros estéreo intercalados prontos da fonte `source`, em ordem, sem repetir.
using WriteFn = std::function<bool(int source, const float* stereo, int32_t frames)>;
// Progresso de 0 a 1; devolver falso cancela.
using ProgressFn = std::function<bool(double)>;

enum class Result { Ok, Cancelled, ReadFailed, WriteFailed, BackendFailed, Empty };

// Separa uma música de `totalFrames` quadros. Memória: alguns trechos (~30 MB), nunca a música inteira.
Result separate(Backend& backend, int64_t totalFrames, const ReadFn& read, const WriteFn& write,
                const ProgressFn& progress, std::string& error);

// Peças da receita, expostas para os testes.
void stftSegment(const float* mix, float* spec);                       // [2, kSegment] -> [4, kBins, kFrames]
void istftSegment(const float* spec, float* out);                      // [4 (re/im de 2 canais), kBins, kFrames] -> [2, kSegment]

}  // namespace separator
}  // namespace trakvion
