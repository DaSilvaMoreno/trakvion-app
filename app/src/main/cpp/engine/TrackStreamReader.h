#pragma once

#include <cstdint>
#include <memory>
#include <vector>

#include "engine/TrackLoader.h"

namespace trakvion {

// Memória de trabalho do leitor, compartilhada por todas as faixas porque só a thread de
// preparação a usa. Pré-alocada em StreamingSession::start().
struct ReaderScratch {
    std::vector<uint8_t> raw;     // bytes PCM lidos do arquivo
    std::vector<float> window;    // amostras de origem convertidas para float
};

// Lê uma faixa WAV em blocos, convertendo para float e para a taxa da sessão sob demanda.
//
// O conversor não guarda estado entre blocos: cada bloco relê os poucos frames vizinhos de que a
// interpolação Hermite precisa. Assim o resultado é idêntico ao do conversor de buffer completo
// (resampleHermite) em qualquer fronteira de bloco, e uma busca é só mudar a posição de saída.
// Usado apenas pela thread de preparação.
class TrackStreamReader {
public:
    // Valida o formato e calcula os tamanhos com checagem de estouro.
    static int32_t create(ReadAtFn readAt, const PcmSourceFormat& format, int32_t sessionRate,
                          std::unique_ptr<TrackStreamReader>& out);

    int32_t channels() const { return format_.channels; }
    int32_t sourceRate() const { return format_.sampleRate; }
    // Duração em frames na taxa da sessão.
    int64_t totalFrames() const { return outFrames_; }
    int64_t position() const { return next_; }
    bool atEnd() const { return next_ >= outFrames_; }

    // Reposiciona a leitura no frame `frame` da sessão (limitado à duração).
    void seek(int64_t frame);

    // Frames de origem que um bloco de `outFrames` frames pode exigir (para dimensionar ReaderScratch).
    int64_t maxSourceWindow(int32_t outFrames) const;

    // Produz até `maxFrames` frames intercalados em `out` a partir da posição atual e avança.
    // Retorna os frames produzidos (0 no fim) ou um código negativo (kLoadReadError).
    int32_t produce(float* out, int32_t maxFrames, ReaderScratch& scratch);

private:
    TrackStreamReader(ReadAtFn readAt, const PcmSourceFormat& format, int32_t sessionRate,
                      int64_t sourceFrames, int64_t outFrames);
    bool readSource(int64_t firstFrame, int64_t count, ReaderScratch& scratch, float* dst);

    ReadAtFn readAt_;
    PcmSourceFormat format_;
    int32_t sessionRate_;
    int64_t frameBytes_;
    int64_t sourceFrames_;
    int64_t outFrames_;
    int64_t next_ = 0;
};

}  // namespace trakvion
