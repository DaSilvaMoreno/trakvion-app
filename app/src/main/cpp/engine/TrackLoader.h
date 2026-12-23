#pragma once

#include <cstdint>
#include <functional>

#include "engine/PcmConvert.h"
#include "engine/SessionData.h"

namespace trakvion {

// Códigos de retorno compartilhados com Kotlin (NativeStatus).
enum LoadStatus : int32_t {
    kLoadOk = 0,
    kLoadReadError = -1,
    kLoadUnsupported = -2,
    kLoadOutOfMemory = -3,
    kLoadInvalid = -4,
    // O tamanho calculado estoura a aritmética ou não cabe num único buffer deste processo.
    kLoadTooLarge = -5,
    // A faixa caberia, mas ultrapassa o orçamento de memória restante da sessão.
    kLoadOverBudget = -6,
    // A fonte não é um arquivo com leitura por posição (ex.: pipe de provedor na nuvem).
    kLoadNotSeekable = -7,
    // A sessão já tem o número máximo de faixas (StreamingConfig::maxTracks).
    kLoadTooManyTracks = -8,
};

// Lê até `length` bytes a partir de `offset`. Retorna os bytes lidos (0 no fim) ou negativo em erro.
using ReadAtFn = std::function<int64_t(int64_t offset, uint8_t* buffer, int64_t length)>;

struct PcmSourceFormat {
    int64_t dataOffset = 0;
    int64_t dataBytes = 0;
    PcmEncoding encoding = PcmEncoding::S16;
    int32_t channels = 0;
    int32_t sampleRate = 0;
};

// Valida o formato (canais, codificação, taxas, offset/tamanho) e calcula, com checagem de
// estouro, os frames de origem e os frames na taxa `targetRate`. Não considera memória: serve ao
// streaming, que nunca guarda a faixa inteira.
int32_t validatePcmFormat(const PcmSourceFormat& format, int32_t targetRate, int64_t& sourceFrames,
                          int64_t& targetFrames);

// Pico de memória (bytes) que loadPcmTrack() precisa para esta faixa: amostras decodificadas,
// cópia convertida de taxa (quando houver) e o bloco de leitura. Valor negativo = código de erro
// (kLoadInvalid, kLoadUnsupported ou kLoadTooLarge), calculado sem alocar nada.
int64_t estimateLoadPeakBytes(const PcmSourceFormat& format, int32_t targetRate);

// Lê todas as amostras PCM, converte para float e, se necessário, para `targetRate`.
// Recusa a faixa antes de alocar se o pico estimado passar de `maxBytes`. Em qualquer falha,
// `out` fica intacto e toda memória temporária é liberada.
// Executado numa thread de carregamento, nunca no callback de áudio.
//
// Limitação: a faixa inteira fica na memória em float (4 bytes por amostra). Um WAV estéreo de
// 5 min a 44,1 kHz ocupa ~106 MB decodificado. A leitura em blocos durante a reprodução
// (streaming) é uma etapa futura.
int32_t loadPcmTrack(const ReadAtFn& readAt, const PcmSourceFormat& format, int32_t targetRate,
                     int64_t maxBytes, TrackData& out);

}  // namespace trakvion
