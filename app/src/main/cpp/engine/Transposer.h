#pragma once

#include <array>
#include <atomic>
#include <cstdint>
#include <memory>
#include <vector>

namespace trakvion {

// Transpose de uma música (Etapa 4.14): muda o tom da mistura estéreo em semitons sem mudar o
// andamento, com a Signalsmith Stretch (MIT, third_party/signalsmith). O som sai atrasado de
// latencyFrames() (o mixer compensa no relógio, no metrônomo e nas faixas que não transpõem).
//
// Threads: configure() na thread de controle (aloca); setSemitones() em qualquer thread;
// reset() e process() só no render() (sem alocação).
class Transposer {
public:
    // Maior trecho processado de uma vez (o mesmo bloco do mixer).
    static constexpr int32_t kMaxFrames = 4096;
    static constexpr int32_t kMinSemitones = -6;
    static constexpr int32_t kMaxSemitones = 6;

    Transposer();
    ~Transposer();
    Transposer(const Transposer&) = delete;
    Transposer& operator=(const Transposer&) = delete;

    // Prepara para a taxa `rate` (no-op se já está nela). Só com o render() fora deste transposer.
    void configure(int32_t rate);
    int32_t rate() const { return rate_; }
    // Atraso entre a entrada e a saída, em frames (fixo para a taxa).
    int32_t latencyFrames() const { return latency_; }

    void setSemitones(int32_t semitones);
    int32_t semitones() const { return semitones_.load(std::memory_order_relaxed); }

    // render(): esquece o áudio guardado (busca, música nova, volta ao modo sem transpose).
    void reset();
    // render(): transforma `frames` frames estéreo intercalados no lugar. A saída é a entrada de
    // latencyFrames() atrás, no tom pedido.
    void process(float* interleaved, int32_t frames);
    // render(): só atrasa (latencyFrames()), sem mudar o tom: faixas "Não transpor" e o resto que
    // precisa continuar alinhado com o som transposto.
    void delay(float* interleaved, int32_t frames);

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
    int32_t rate_ = 0;
    int32_t latency_ = 0;
    std::atomic<int32_t> semitones_{0};
    int32_t appliedSemitones_ = 0;  // Só o render().
    std::array<std::vector<float>, 2> in_;
    std::array<std::vector<float>, 2> out_;
    // Anel estéreo de latencyFrames() frames para delay().
    std::vector<float> delayRing_;
    size_t delayPos_ = 0;
};

}  // namespace trakvion
