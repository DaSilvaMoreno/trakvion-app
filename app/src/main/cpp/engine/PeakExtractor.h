#pragma once

#include <cstdint>
#include <memory>
#include <vector>

#include "engine/TrackLoader.h"

namespace trakvion {

// Picos de amplitude de uma faixa WAV para desenhar a forma de onda (Etapa 3.7).
//
// Um pico por bloco de 10 ms de tempo (não de frames): o bloco k cobre os frames
// [k·taxa/100, (k+1)·taxa/100), então faixas de 44,1 e 48 kHz ficam alinhadas sem conversão de
// taxa. Cada pico é o maior |amostra| do bloco em todos os canais, guardado em 1 byte (0–255).
//
// Independente do motor de reprodução: não usa MixerCore, AudioEngine nem a thread de áudio. Lê o
// arquivo em blocos de tamanho fixo (memória constante, qualquer duração) e trabalha em passos para
// quem chama poder pausar e cancelar entre eles. Uso numa única thread.
class PeakExtractor {
public:
    static constexpr int32_t kBucketMs = 10;
    // Frames lidos por vez do arquivo.
    static constexpr int64_t kChunkFrames = 16384;

    // Valida o formato e aloca os picos e o bloco de leitura.
    static int32_t create(ReadAtFn readAt, const PcmSourceFormat& format, std::unique_ptr<PeakExtractor>& out);

    int64_t bucketCount() const { return bucketCount_; }
    int64_t bucketsDone() const { return next_; }
    bool done() const { return next_ >= bucketCount_; }

    // Processa até `maxBuckets` blocos. kLoadOk ou kLoadReadError. Se o arquivo acabar antes do
    // esperado (cortado), a forma de onda termina ali.
    int32_t step(int64_t maxBuckets);

    // Picos dos blocos já processados (todos, quando done()).
    const std::vector<uint8_t>& peaks() const { return peaks_; }

private:
    PeakExtractor(ReadAtFn readAt, const PcmSourceFormat& format, int64_t sourceFrames, int64_t bucketCount);

    int64_t bucketStart(int64_t bucket) const;
    // Garante que `frame` está no bloco decodificado. Falso no fim do arquivo; erro em `status`.
    bool ensureFrame(int64_t frame, int32_t& status);

    ReadAtFn readAt_;
    PcmSourceFormat format_;
    int64_t frameBytes_;
    int64_t sourceFrames_;
    int64_t bucketCount_;
    int64_t next_ = 0;
    std::vector<uint8_t> peaks_;
    std::vector<uint8_t> raw_;
    std::vector<float> decoded_;
    int64_t bufStart_ = 0;
    int64_t bufEnd_ = 0;
};

}  // namespace trakvion
