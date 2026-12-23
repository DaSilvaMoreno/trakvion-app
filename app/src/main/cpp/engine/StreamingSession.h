#pragma once

#include <array>
#include <atomic>
#include <cstdint>
#include <functional>
#include <memory>
#include <thread>
#include <vector>

#include "engine/SpscRing.h"
#include "engine/StreamingConfig.h"
#include "engine/TrackStreamReader.h"

namespace trakvion {

// Faixa em streaming: leitor (usado só pela thread de preparação) e fila SPSC para o mixer.
struct StreamTrack {
    std::unique_ptr<TrackStreamReader> reader;
    SpscRing ring;
    std::function<void()> onClose;
    int32_t channels = 0;
    int64_t frames = 0;   // Duração na taxa da sessão.
    bool refilling = true;  // Só a thread de preparação usa.
    int32_t lap = 0;        // Voltas do loop já escritas na fila (só a thread de preparação usa).
};

// Uma passagem pelo fim do trecho em loop (Etapa 4.6). A preparação decide uma vez por passagem,
// para todas as faixas, se volta ao início do trecho ou segue; o consumidor (mixer) segue a mesma
// decisão no mesmo frame, então as faixas continuam alinhadas.
//
// Na fila de cada faixa, depois do fim do trecho, vêm: `skip` frames escritos em linha reta antes
// da decisão (descartados pelo consumidor), `preRoll` frames do áudio logo antes do início do
// trecho (para a junção sem estalo) e então o áudio a partir do início do trecho.
struct LoopPass {
    static constexpr int32_t kUndecided = 0;
    static constexpr int32_t kWrap = 1;
    static constexpr int32_t kContinue = 2;
    static constexpr size_t kMaxTracks = 64;

    std::atomic<int32_t> decision{kUndecided};
    std::atomic<int64_t> start{0};
    std::atomic<int64_t> end{0};
    // Frames de junção antes do início do trecho (iguais para todas as faixas que tocam nele).
    std::atomic<int32_t> preRoll{0};
    // Passagem de um salto (Etapa 4.9): volta uma vez só; o pedido já foi desarmado ao decidir.
    std::atomic<bool> jump{false};
    // Por faixa: frames a descartar depois do fim do trecho; -1 enquanto a faixa não voltou.
    std::array<std::atomic<int64_t>, kMaxTracks> skip{};
};

// Sessão em streaming: uma fila limitada por faixa e UMA thread de preparação que lê, converte e
// reamostra os blocos à frente do mixer. Nada da faixa inteira fica na memória.
//
// Busca por gerações (protocolo com MixerCore::seek):
//  1. beginSeek(): incrementa a geração pedida. A partir daí dataReady() é falso e o mixer para de
//     ler as filas.
//  2. O mixer espera os callbacks em andamento terminarem (nenhum consumidor ativo).
//  3. commitSeek(): entrega a geração e o alvo à thread de preparação, que esvazia as filas,
//     reposiciona todos os leitores no mesmo frame da sessão, pré-preenche e só então marca a
//     geração como pronta. Buscas seguidas descartam o trabalho das gerações antigas.
//
// Propriedade: as fontes (onClose) e as filas pertencem à sessão e são liberadas no destrutor,
// depois que a thread termina. Quem destrói a sessão garante que nenhum callback a usa mais.
class StreamingSession {
public:
    StreamingSession(int32_t sampleRate, int64_t budgetBytes, const StreamingConfig& config = StreamingConfig());
    ~StreamingSession();
    StreamingSession(const StreamingSession&) = delete;
    StreamingSession& operator=(const StreamingSession&) = delete;

    // Antes de start(). Em caso de sucesso a sessão assume a fonte e chamará onClose; em caso de
    // falha quem chamou continua dono dela. Recusa sem alocar se ultrapassar o orçamento.
    int32_t addTrack(ReadAtFn readAt, const PcmSourceFormat& format, std::function<void()> onClose);

    // Aloca a memória de trabalho, inicia a thread e prepara a posição 0.
    int32_t start();

    // Memória comprometida (filas + memória de trabalho + estruturas por faixa).
    int64_t usedBytes() const { return usedBytes_; }
    int64_t budgetBytes() const { return budgetBytes_; }
    int32_t sampleRate() const { return sampleRate_; }
    int64_t totalFrames() const { return totalFrames_; }
    const StreamingConfig& config() const { return config_; }

    // Mixer (callback): faixas e filas. Válidas enquanto a sessão existir.
    size_t trackCount() const { return tracks_.size(); }
    StreamTrack& track(size_t index) { return *tracks_[index]; }

    // Verdadeiro quando as filas contêm dados da geração atual e não houve erro de leitura.
    bool dataReady() const;

    uint64_t beginSeek();
    void commitSeek(uint64_t generation, int64_t frame);

    // Primeiro erro de leitura (0 = nenhum) e a faixa em que ocorreu.
    int32_t error() const { return error_.load(); }
    int32_t errorTrack() const { return errorTrack_.load(); }

    // Diagnóstico e testes: frames já preparados na fila da faixa.
    size_t bufferedFrames(size_t index) const;

    // ---- Loop de seção (Etapa 4.6) ----
    // Duração da junção (mistura do fim do trecho com o áudio antes do início dele).
    static constexpr int32_t kLoopJunctionMs = 10;
    // Passagens guardadas ao mesmo tempo (o consumidor usa uma; a preparação, no máximo a seguinte).
    static constexpr int32_t kLoopPasses = 4;

    // Thread de controle: trecho [start, end) em frames da sessão e se repete. Desligar vale para a
    // passagem ainda não decidida; a decisão é tomada quando o consumidor está a menos de
    // refillBelowMs do fim do trecho (antes disso a preparação não escreve além do fim).
    void setLoop(int64_t start, int64_t end, bool enabled);
    // Salto natural (Etapa 4.9): ao chegar a `from`, continua em `to` (antes ou depois), com a
    // mesma junção do loop e uma vez só. Ocupa o lugar do loop (um substitui o outro); desligar com
    // setLoop(..., false) cancela enquanto não houver decisão.
    void setJump(int64_t from, int64_t to);
    // Consumidor (mixer): volta e posição atuais, publicadas a cada bloco.
    void setConsumer(int32_t lap, int64_t position);
    // Loop ou salto pedido agora: o mixer não segue além de um fim ligado e ainda sem decisão.
    bool loopEnabled() const { return loopMode() != kLoopOff; }
    static constexpr uint32_t kLoopOff = 0;
    static constexpr uint32_t kLoopRepeat = 1;
    static constexpr uint32_t kLoopJump = 2;
    uint32_t loopMode() const { return loopState_.load(std::memory_order_acquire) & 3u; }
    int64_t loopEnd() const { return loopEnd_.load(std::memory_order_relaxed); }
    // Registro da passagem `lap` (lido pelo consumidor ao chegar ao fim do trecho).
    const LoopPass& loopPass(int32_t lap) const { return passes_[slot(lap)]; }
    // Frames de junção na fila da faixa `index` depois do pulo (0 se ela termina antes do trecho).
    int32_t loopPreRollFrames(const LoopPass& pass, size_t index) const;
    // Frames de junção para esta taxa (kLoopJunctionMs).
    int32_t loopJunctionFrames() const { return static_cast<int32_t>(msToFrames(kLoopJunctionMs)); }

    // Estimativas usadas no orçamento (mesmas fórmulas de PlaybackPlanning.kt).
    static int64_t ringFrames(int32_t sessionRate, int64_t trackFrames, const StreamingConfig& config);
    static int64_t scratchBytes(int64_t chunkFrames, int64_t maxWindowFrames);

private:
    void run();
    bool produceInto(size_t index, int64_t frames);
    int64_t msToFrames(int32_t ms) const { return static_cast<int64_t>(sampleRate_) * ms / 1000; }

    // Loop (só a thread de preparação).
    static size_t slot(int32_t lap) { return static_cast<size_t>(lap) % static_cast<size_t>(kLoopPasses); }
    static void resetPass(LoopPass& pass);
    // Decide a passagem atual do consumidor quando ele chega perto do fim do trecho.
    void decideLoopIfDue();
    // Faz a volta da faixa (pulo + junção + início do trecho) quando a passagem dela pede e ela já
    // chegou ao fim do trecho. Falso em erro de leitura.
    bool serviceLoop(size_t index);
    // Quantos frames a faixa pode escrever agora sem passar de um fim de trecho ainda não decidido.
    int64_t loopWriteLimit(size_t index) const;

    StreamingConfig config_;
    int32_t sampleRate_;
    int64_t budgetBytes_;
    int64_t usedBytes_ = 0;
    int64_t totalFrames_ = 0;
    int64_t maxWindowFrames_ = 0;

    std::vector<std::unique_ptr<StreamTrack>> tracks_;
    ReaderScratch scratch_;
    std::vector<float> produced_;
    std::thread worker_;

    std::atomic<bool> stop_{false};
    std::atomic<uint64_t> requestedGeneration_{0};
    std::atomic<uint64_t> workGeneration_{0};
    std::atomic<uint64_t> readyGeneration_{0};
    std::atomic<int64_t> seekTarget_{0};
    std::atomic<int32_t> error_{0};
    std::atomic<int32_t> errorTrack_{-1};

    // Loop: trecho pedido pela thread de controle e posição publicada pelo consumidor.
    std::atomic<int64_t> loopStart_{-1};
    std::atomic<int64_t> loopEnd_{-1};
    // (geração << 2) | modo: a geração impede que a preparação desarme um pedido mais novo.
    std::atomic<uint32_t> loopState_{0};
    void storeLoopMode(uint32_t mode);
    std::atomic<int32_t> consumerLap_{0};
    std::atomic<int64_t> consumerPosition_{0};
    std::array<LoopPass, kLoopPasses> passes_{};
};

}  // namespace trakvion
