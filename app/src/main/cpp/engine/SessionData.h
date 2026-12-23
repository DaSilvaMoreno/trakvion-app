#pragma once

#include <cstdint>
#include <vector>

namespace trakvion {

// Faixa decodificada inteira em float, na taxa da sessão. Desde a Etapa 3.3 o motor não usa mais
// este formato para tocar (ele lê em blocos via StreamingSession); ele permanece como saída do
// carregador de referência loadPcmTrack(), usado nos testes para conferir que o streaming produz
// exatamente as mesmas amostras.
struct TrackData {
    std::vector<float> samples;
    int32_t channels = 0;
    int64_t frames = 0;
};

}  // namespace trakvion
