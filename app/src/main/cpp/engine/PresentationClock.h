#pragma once

#include <atomic>
#include <cstdint>

namespace trakvion {

// Registro curto do que cada callback entregou à saída de áudio, para converter "frame que está
// saindo no alto-falante agora" em posição da sessão.
//
// Cada callback grava um trecho: a partir do frame entregue `deliveredStart`, `frames` frames saíram
// e correspondem à sessão a partir de `sessionStart`, avançando só `advanced` (menos que `frames` em
// pausas, fades, buscas e faltas de dados). `epoch` muda a cada busca: um frame de antes da busca
// nunca é traduzido para uma posição de depois dela.
//
// Concorrência: um único escritor (callback) e leitores na thread de controle. Cada posição do
// registro usa um contador de sequência (seqlock): o leitor descarta leituras feitas no meio de uma
// escrita. Sem locks nem alocação no callback.
class PresentationClock {
public:
    static constexpr int kSlots = 256;  // ~1 s de callbacks de 192 frames.

    // Thread de áudio.
    void record(int64_t sessionStart, int32_t frames, int32_t advanced, uint32_t epoch);

    // Total de frames entregues desde a criação (contador próprio, na taxa da sessão).
    int64_t deliveredFrames() const { return delivered_.load(std::memory_order_acquire); }

    // Thread de controle: posição da sessão correspondente ao frame entregue `delivered`. Se esse
    // frame for de outra época (antes da última busca) ou já tiver saído do registro, devolve
    // `fallback`.
    int64_t sessionPositionAt(int64_t delivered, uint32_t currentEpoch, int64_t fallback) const;

private:
    struct Slot {
        std::atomic<uint32_t> sequence{0};
        std::atomic<int64_t> deliveredStart{0};
        std::atomic<int64_t> sessionStart{0};
        std::atomic<int32_t> frames{0};
        std::atomic<int32_t> advanced{0};
        std::atomic<uint32_t> epoch{0};
    };

    Slot slots_[kSlots];
    std::atomic<int64_t> delivered_{0};
    std::atomic<uint64_t> count_{0};
};

}  // namespace trakvion
