#pragma once

#include <cstdint>
#include <memory>

#include "engine/TrackLoader.h"

namespace trakvion {

// MP3 tocado direto, sem cópia WAV: decodificado aos poucos (minimp3), com busca exata por amostra.
// Visto de fora é um PCM de 16 bits intercalado: readPcm() recebe o deslocamento em bytes desse
// PCM, como o ReadAtFn de um WAV. Guarda só um bloco decodificado e uma cauda curta para as
// releituras do conversor de taxa; nunca a faixa inteira. Uma thread por vez.
class Mp3Stream {
public:
    // Lê o arquivo do começo ao fim uma vez (só os cabeçalhos dos quadros) para saber a duração e
    // montar o índice da busca. `fileReadAt` precisa continuar válido enquanto o stream existir.
    static int32_t open(ReadAtFn fileReadAt, int64_t fileSize, std::shared_ptr<Mp3Stream>& out);
    ~Mp3Stream();
    Mp3Stream(const Mp3Stream&) = delete;
    Mp3Stream& operator=(const Mp3Stream&) = delete;

    int32_t channels() const;
    int32_t sampleRate() const;
    // Quadros depois de cortar o atraso e o enchimento do codificador (cabeçalho LAME/Xing).
    int64_t frames() const;

    // PCM S16 intercalado a partir do byte `offset`. Retorna os bytes copiados (0 no fim) ou kLoadReadError.
    int64_t readPcm(int64_t offset, uint8_t* buffer, int64_t length);

private:
    struct Impl;
    explicit Mp3Stream(std::unique_ptr<Impl> impl);
    std::unique_ptr<Impl> impl_;
};

}  // namespace trakvion
