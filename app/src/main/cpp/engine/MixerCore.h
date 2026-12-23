#pragma once

#include <array>
#include <atomic>
#include <cstdint>
#include <memory>

#include "engine/Metronome.h"
#include "engine/PresentationClock.h"
#include "engine/StreamingSession.h"
#include "engine/Transposer.h"

namespace trakvion {

// Mixer de uma sessão em streaming: soma todas as faixas num único buffer estéreo, avançando um
// único relógio em frames. Independente de Oboe para poder ser testado isoladamente.
//
// Threads:
//  - render() roda na thread de áudio: sem alocação, sem locks, sem I/O, sem esperar o produtor.
//    Só lê as filas SPSC já preenchidas pela thread de preparação.
//  - Os demais métodos rodam na thread de controle (AudioEngine serializa com um mutex).
//
// Fades: pausa reduz o ganho linearmente até zero em fadeDurationMs; a posição para no frame em
// que o som zerou. Retomar a partir de uma posição > 0 sobe o ganho na mesma rampa. Começar do
// frame 0 é imediato. O ganho de fade é um só para a sessão, então as faixas continuam alinhadas.
//
// Falta de dados (underrun): antes de cada bloco o mixer confere se TODAS as faixas que ainda têm
// áudio dispõem do bloco mais a rampa de fade. Se alguma não dispõe, faz o fade-out com os dados
// que existem e congela o relógio de todas as faixas juntas (nenhuma avança sozinha, nada é
// repetido). Volta com fade-in quando todas tiverem resumeAfterUnderrunMs. A posição exibida é o
// próprio relógio, então nunca diverge do áudio.
//
// Fade de performance (Etapa 3.6): rampa longa (segundos) pedida pelo músico, separada do fade
// anti-clique e multiplicada por ele. Curva quadrática: ganho = (1 - t)², que desce devagar no
// começo e chega a zero com inclinação nula, sem degrau no fim. Só avança nos frames que tocam (um
// underrun congela a rampa junto com o relógio). Ao chegar a zero, o mixer para no frame em que
// o som zerou e sinaliza a conclusão; quem controla então faz o stop. A thread de controle só
// publica o pedido (duração + geração); o render() é o único dono do progresso da rampa.
//
// Transição entre músicas (crossfade, Etapa 4.4): dois decks, cada um com sessão, relógio e mixagem
// próprios, somados na mesma saída. A próxima música é "armada" (já preparada, na mesma taxa) com o
// frame da atual em que deve entrar. No primeiro bloco em que a atual chega a esse frame (tocando),
// o render() troca os papéis: a próxima vira a principal (posição, duração e relógio exibidos são
// dela) e a anterior sai. Curva de potência constante: sai = cos(t·π/2), entra = sin(t·π/2), com t
// contado em frames tocados (pausa e underrun congelam a transição junto com os dois relógios). A
// anterior chega a ganho zero exatamente no fim dela. O render() nunca libera nada: quando a
// anterior termina, sinaliza (Transition::Finished) e a thread de controle chama retireOutgoing().
// Fade anti-clique, fade de performance e Master valem para a soma; cada deck tem a sua mixagem.
// Trecho tocado da música (Etapa 4.13), em frames dela: começa em `start`, termina em `end`
// (-1 = fim do arquivo), com fade in nos primeiros `fadeIn` frames e fade out nos últimos `fadeOut`.
// Curvas: entra = sen(t·π/2), sai = cos(t·π/2) (sai devagar e cai rápido no fim, como no desenho da
// onda). Fora do trecho a música não toca: a busca fica dentro dele e ela termina em `end`.
struct SongTrim {
    int64_t start = 0;
    int64_t end = -1;
    int64_t fadeIn = 0;
    int64_t fadeOut = 0;
};

class MixerCore {
public:
    static constexpr int32_t kDefaultFadeMs = 25;
    // Maior bloco processado de uma vez; callbacks maiores são divididos (memória fixa, sem alocação).
    static constexpr int32_t kMaxBlockFrames = 4096;

    enum class Transition : int32_t {
        None = 0,      // Só a música principal.
        Armed = 1,     // Próxima pronta, esperando o frame de entrada.
        Running = 2,   // As duas soando.
        Finished = 3,  // A anterior chegou a zero; falta liberá-la (retireOutgoing).
    };

    MixerCore();
    ~MixerCore();
    MixerCore(const MixerCore&) = delete;
    MixerCore& operator=(const MixerCore&) = delete;

    // Troca a sessão. Espera qualquer render() em andamento terminar antes de destruir a anterior
    // (o que encerra a thread de preparação dela e fecha os arquivos), então a thread de áudio nunca
    // acessa memória já liberada. Volta ao início, pausado.
    void setSession(std::unique_ptr<StreamingSession> session);

    void play();
    // Inicia o fade-out; a posição fica onde o som zerar.
    void pause();

    // Fade de performance de `ms` milissegundos. Só começa se estiver tocando; retorna se começou.
    bool beginPerformanceFade(int32_t ms);
    // Frames que faltam para o fade de performance zerar o som, ou -1 sem fade ativo.
    int64_t performanceFadeRemainingFrames() const { return perfRemaining_.load(); }
    // Verdadeiro uma única vez depois que um fade de performance zerou o som.
    bool consumePerformanceFadeCompleted() { return perfCompleted_.exchange(false); }

    // Reposiciona todas as faixas no frame `frame` (limitado à duração). Corte seco se houver som:
    // quem chama faz o fade-out antes (AudioEngine). Até as filas da nova posição ficarem prontas o
    // mixer emite silêncio e o relógio fica parado; se a intenção for tocar, volta com fade-in.
    void seek(int64_t frame);

    // Verdadeiro quando não há som saindo.
    bool isSilent() const { return !playing_.load() && fadeGain_.load() <= 0.0f; }

    // Zera o fade na hora. Só quando render() não está rodando (stream parado ou fechado).
    void settleSilent();

    void setFadeDurationMs(int32_t ms) { fadeMs_.store(ms < 0 ? 0 : ms); }
    int32_t fadeDurationMs() const { return fadeMs_.load(); }
    float fadeGain() const { return fadeGain_.load(); }

    // Posição lógica: frames já processados pelo mixer. Referência para busca, stop e sincronia.
    int64_t positionFrames() const;
    // Posição apresentada: o frame da sessão que está saindo na saída de áudio, considerando que o
    // áudio entregue leva `latencyFrames` para ser ouvido. Nunca passa da posição lógica; antes de
    // uma busca ser ouvida, mostra o alvo da busca.
    int64_t presentedPositionFrames(int64_t latencyFrames) const;
    int64_t deliveredFrames() const { return clock_.deliveredFrames(); }
    int64_t totalFrames() const { return totalFrames_.load(); }
    int32_t sampleRate() const { return sampleRate_.load(); }
    bool isPlaying() const { return playing_.load(); }

    // Dados da posição atual prontos (após carregar ou buscar) e sem erro de leitura.
    bool dataReady() const;
    // Esperando dados: preparando após carga/busca ou recuperando de um underrun.
    bool isBuffering() const { return buffering_.load(); }
    int32_t underrunCount() const { return underruns_.load(); }
    int32_t streamError() const;
    int32_t streamErrorTrack() const;

    // Verdadeiro uma única vez depois que a reprodução chega ao fim da sessão.
    bool consumeFinished() { return finished_.exchange(false); }

    // Mixer (Etapa 3.10). Ganhos lineares, limitados a [0, kMaxGain]. A thread de controle só grava
    // o alvo; o render() chega nele com uma rampa de kGainRampMs (por unidade de ganho), sem degrau.
    // Com o som zerado (pausado, parado, antes do primeiro play) o ganho salta direto para o alvo.
    static constexpr int32_t kGainRampMs = 20;
    static constexpr float kMaxGain = 4.0f;
    static constexpr size_t kMaxMixTracks = 64;
    void setMasterGain(float gain);
    // Índice na ordem em que as faixas entraram na sessão. Índice fora da faixa é ignorado.
    void setTrackGain(int32_t index, float gain);
    float trackGainTarget(int32_t index) const;
    void setTrackPan(int32_t index, float pan);
    float trackPanTarget(int32_t index) const;
    void setNextTrackPan(int32_t index, float pan);

    // ---- Transição (thread de controle) ----
    // Arma `next` para entrar quando a música principal chegar a `startFrame` (frames dela), com
    // `lengthFrames` de transição (limitado ao que faltar da principal). Recusa, deixando `next` com
    // quem chamou, sem música principal, com outra transição pendente, sem `next` ou com taxa
    // diferente. Em caso de sucesso o mixer passa a ser dono de `next`.
    bool armTransition(std::unique_ptr<StreamingSession>& next, int64_t startFrame, int64_t lengthFrames);
    // Desarma antes de começar e destrói a próxima. Falso se nada estava armado ou já começou.
    bool cancelArmedTransition();
    // Tira a música que está saindo (transição em andamento ou concluída) e a destrói, depois que
    // nenhum render() a usa mais. Falso se não havia música saindo.
    bool retireOutgoing();
    Transition transition() const { return static_cast<Transition>(transition_.load()); }
    // Verdadeiro uma única vez depois que a próxima virou a principal.
    bool consumeTransitionStarted() { return transitionStarted_.exchange(false); }
    // Frames que faltam para a música anterior zerar, ou -1 sem transição em andamento.
    int64_t transitionRemainingFrames() const { return transitionRemaining_.load(); }
    // Posição da música que está saindo (diagnóstico e testes); -1 sem transição em andamento.
    int64_t outgoingPositionFrames() const;
    // Próxima armada com os dados prontos.
    bool nextDataReady() const;
    // Erro de leitura da próxima armada (0 = nenhum, ou nada armado).
    int32_t nextStreamError() const;
    // Mixagem da próxima armada (mesmas regras de setTrackGain). Ignorado sem próxima armada.
    void setNextTrackGain(int32_t index, float gain);

    // ---- Trecho tocado (Etapa 4.13) ----
    // Da música principal. Vale no próximo bloco; se a posição estiver fora do novo trecho, quem
    // chama busca para dentro dele (AudioEngine). Thread de controle.
    void setTrim(const SongTrim& trim);
    SongTrim trim() const;
    // Da próxima armada: ela passa a começar em `trim.start` (a preparação já lê dali). Falso sem
    // próxima armada ou se a transição já começou.
    bool setNextTrim(const SongTrim& trim);
    // Duração da próxima armada (0 sem próxima armada).
    int64_t nextTotalFrames() const;
    // Ganho do trecho no frame `frame` (1 fora dos fades). Público para testes.
    static float trimGain(const SongTrim& trim, int64_t totalFrames, int64_t frame);

    // ---- Modo dividido (Etapa 4.16.3) ----
    // Para placas de 2 saídas: as faixas marcadas vão em mono para o L (banda: click, guia) e as
    // outras em mono para o R (mesa); o pan das faixas não vale; o metrônomo vai para o L. Vale nas
    // duas músicas da transição. Thread de controle; vale no próximo bloco.
    void setSplitMode(bool on);
    bool splitMode() const { return splitMode_.load(std::memory_order_relaxed); }
    void setTrackSplitLeft(int32_t index, bool left);
    void setNextTrackSplitLeft(int32_t index, bool left);

    // ---- Transpose (Etapa 4.14) ----
    // Semitons da música principal (-6 a 6). Tocando, de um valor para outro a mudança é contínua;
    // de 0 para outro valor, o som direto desce em kTransposeSwitchMs e o transposto entra depois do
    // atraso dele; de outro valor para 0, segue pelo transposer (em 0) até a música ficar em
    // silêncio (pausa, busca, parada). Com o transpose, o som sai latency frames depois: o relógio,
    // o metrônomo e as faixas "Não transpor" são atrasados junto; no fim da música, o que ficou no
    // transposer ainda sai antes de ela terminar. Thread de controle.
    static constexpr int32_t kTransposeSwitchMs = 30;
    void setTranspose(int32_t semitones);
    int32_t transpose() const;
    // Da próxima armada (falso sem próxima armada).
    bool setNextTranspose(int32_t semitones);
    // Faixa que não muda de tom (click, guia): só é atrasada para continuar alinhada.
    void setTrackTransposeFixed(int32_t index, bool fixed);
    void setNextTrackTransposeFixed(int32_t index, bool fixed);
    // Atraso do transpose na saída agora (0 sem transpose), em frames da música principal.
    int64_t transposeLatencyFrames() const { return wetLatency_.load(std::memory_order_relaxed); }

    // ---- Loop de seção (Etapa 4.6) ----
    // Trecho [start, end) da música principal, em frames dela. A preparação monta a volta (ver
    // LoopPass); o render() segue a decisão de cada passagem: no fim do trecho descarta o pulo, mistura
    // a junção nos últimos frames antes do fim (linear, kLoopJunctionMs) e continua do início, sem
    // fade e com as faixas alinhadas. Num fim ligado ainda sem decisão (loop ligado em cima da hora),
    // espera em silêncio em vez de seguir em linha reta. Com o loop ligado (ou uma volta decidida), a
    // transição armada não começa e a música não termina.
    void setLoop(int64_t start, int64_t end, bool enabled);
    // Voltas feitas desde a criação (diagnóstico e testes).
    int32_t loopWraps() const { return loopWraps_.load(); }
    // Salto natural (Etapa 4.9): ao chegar a `from`, a música principal continua em `to`, com a
    // junção do loop, uma vez. Substitui o loop; setLoop(..., false) cancela antes da decisão.
    void setJump(int64_t from, int64_t to);
    // Salto pedido ou já decidido e ainda não feito.
    bool jumpPending() const;
    // Loop (repetição) ligado na música principal.
    bool loopEnabled() const;
    // Loop desligado, mas a volta desta passagem já tinha sido decidida: ainda volta uma vez.
    bool loopExiting() const;

    // ---- Metrônomo (Etapa 4.12) ----
    // Tocando, o clique segue a posição da música (antes do fade e do Master). Com a música em
    // silêncio e o relógio próprio ligado (setMetronomeFreeRunning), toca sozinho na taxa de saída.
    Metronome& metronome() { return metronome_; }
    // Troca os sons e libera os anteriores depois que nenhum render() os usa. Thread de controle.
    void installMetronomeBank(std::unique_ptr<MetronomeBank> bank);
    void setMetronomeFreeRunning(bool on) { metronomeFree_.store(on, std::memory_order_relaxed); }
    bool metronomeFreeRunning() const { return metronomeFree_.load(std::memory_order_relaxed); }
    // Taxa do stream aberto (sem música carregada, o metrônomo sozinho usa esta).
    void setOutputRate(int32_t rate) { outputRate_.store(rate, std::memory_order_relaxed); }

    // ---- Fade de volume (abaixar sem parar) ----
    // Leva o volume de tudo (música e metrônomo tocando junto) a `level` (0 a 1) em `ms`
    // milissegundos para um percurso inteiro, sem parar a reprodução (diferente do fade de
    // performance, que para no fim). Curva quadrática: ganho = nível². ms <= 0 ou som zerado: na
    // hora. Thread de controle; vale no próximo bloco.
    void setVolumeFade(float level, int32_t ms);
    // Nível atual (0 a 1), publicado a cada bloco.
    float volumeFadeLevel() const { return volumeLevel_.load(std::memory_order_relaxed); }

    // ---- Medidores de sinal (Etapa 4.8) ----
    // Pico (valor absoluto, linear) de cada faixa da música principal, depois do fader da faixa e
    // dos fades, e do Master na saída, desde a leitura anterior. Thread de controle; zera ao ler.
    // Escreve `out[0]` = Master e `out[1 + i]` = faixa i (até `capacity - 1` faixas); devolve quantas
    // faixas a música principal tem (pode ser mais que o espaço dado).
    int32_t readMeters(float* out, int32_t capacity);

    // Thread de áudio: escreve `numFrames` frames estéreo intercalados em `out`.
    void render(float* out, int32_t numFrames);

    // Limitador suave: inalterado até -1 dBFS e nunca ultrapassa ±1.
    static float softClip(float x);

private:
    // Uma música dentro do mixer (Etapa 4.4): sessão, relógio próprio e mixagem por faixa. Hoje o
    // mixer tem um deck só; o crossfade acrescenta um segundo, somado na mesma saída. O que vale para
    // o som inteiro (fade anti-clique, fade de performance, Master, congelamento por underrun) fica
    // no mixer, fora do deck.
    struct Deck {
        std::atomic<StreamingSession*> session{nullptr};
        // Frames já processados desta sessão.
        std::atomic<int64_t> position{0};
        // Alvos gravados pela thread de controle; ganhos atuais, só pelo render().
        std::array<std::atomic<float>, kMaxMixTracks> trackTarget{};
        std::array<std::atomic<float>, kMaxMixTracks> trackPanTarget{};
        std::array<float, kMaxMixTracks> trackGain{};
        std::array<float, kMaxMixTracks> trackPan{};
        // Passagens pelo fim do trecho em loop (só o render(); zera em busca e sessão nova).
        int32_t lap = 0;
        // Cópia de `lap` publicada a cada bloco, para consultas da thread de controle.
        std::atomic<int32_t> sharedLap{0};
        // Medidores: maior pico desde a última leitura (render() aumenta, readMeters() zera).
        std::array<std::atomic<float>, kMaxMixTracks> peak{};
        // Trecho tocado (Etapa 4.13), gravado pela thread de controle.
        std::atomic<int64_t> trimStart{0};
        std::atomic<int64_t> trimEnd{-1};
        std::atomic<int64_t> trimFadeIn{0};
        std::atomic<int64_t> trimFadeOut{0};

        // Transpose (Etapa 4.14): tom e faixas fixas (thread de controle); modo e progresso, só o
        // render(). `transposeReset` pede ao render() que esqueça o estado (música nova).
        Transposer transposer;
        std::array<std::atomic<bool>, kMaxMixTracks> trackFixed{};
        // Modo dividido (Etapa 4.16.3): ligado (cópia do do mixer) e faixas que vão para o L.
        std::atomic<bool> splitMode{false};
        std::array<std::atomic<bool>, kMaxMixTracks> trackSplitLeft{};
        std::atomic<bool> transposeReset{false};
        bool wet = false;          // Passando pelo transposer.
        int32_t dryFadeLeft = -1;  // Descendo o som direto para ligar o transpose (frames).
        int64_t tailLeft = -1;     // No fim da música: frames que ainda saem do transposer.
        int64_t warmup = -1;       // Frames desde que o transposer começou (o som dele entra em rampa).

        SongTrim loadTrim() const;
        void storeTrim(const SongTrim& trim);
        // Último frame tocado + 1: o fim do trecho, ou o da sessão.
        int64_t endFrame(const StreamingSession& session) const;

        // Sem mixagem (todas as faixas em 1). Só com o deck fora do render().
        void resetGains();
        // Som zerado: os ganhos saltam direto para o alvo (render()).
        void snapGains();
    };

    // Funções do render() sobre um deck. Nenhuma aloca, trava ou espera.
    // Todas as faixas ainda ativas têm a reserva para sair de um underrun?
    static bool hasResumeReserve(StreamingSession& session, int64_t position);
    // Frames que todas as faixas podem fornecer (até `frames`); `starving` fica verdadeiro se faltar
    // folga para o bloco mais `reserveFrames`.
    static int64_t usableFrames(StreamingSession& session, int64_t position, int64_t frames,
                                int64_t reserveFrames, bool& starving);
    // Soma `count` frames de cada faixa em `out`, cada uma com a rampa do seu ganho, sem consumir.
    // Com `peaks`, guarda nele o maior valor absoluto de cada faixa já com o ganho dela.
    // Com `envelope`, cada frame k sai multiplicado por envelope[k] (fades do trecho).
    // Com `fixedOut`, as faixas "Não transpor" vão para ele em vez de `out`.
    static void mixTracks(Deck& deck, StreamingSession& session, int64_t position, int64_t count,
                          float* out, float gainStep, float* peaks = nullptr, const float* envelope = nullptr,
                          float* fixedOut = nullptr);
    // Fades do trecho de `deck` em [position, position+count): preenche `out` e devolve verdadeiro, ou
    // falso quando o bloco inteiro está fora dos fades (ganho 1, nada a aplicar).
    static bool fillTrimEnvelope(const Deck& deck, const StreamingSession& session, int64_t position,
                                 int64_t count, float* out);
    // Consome das filas os `count` frames que realmente tocaram.
    static void consumeTracks(StreamingSession& session, int64_t position, int64_t count);
    // Loop: soma em `out` os `count` frames da junção que correspondem a [position, position+count),
    // lidos depois do fim do trecho e do pulo de cada faixa (sem consumir, com o ganho atual).
    // Falso se alguma faixa ainda não tem esses dados.
    static bool mixLoopJunction(Deck& deck, StreamingSession& session, const LoopPass& pass,
                                int64_t position, int64_t count, float* out, float* fixedOut = nullptr);
    // Transpose (render()): decide o modo do deck no começo do bloco; `silent` = sem som saindo.
    void updateTransposeMode(Deck& deck, int32_t rate, bool silent);
    void enterTranspose(Deck& deck, bool midPlay);
    // Aplica o transpose a `out` (e o atraso a `fixed`, somado a `out`) ou, no som direto, a rampa
    // que antecede ligar o transpose. Só no render().
    void transposeDeckOutput(Deck& deck, float* out, float* fixed, int64_t count, bool allowSwitch);
    static void applyTransposeWarmup(Deck& deck, float* out, int64_t count);
    // Loop: no fim do trecho, descarta pulo e junção de cada faixa e volta ao início. Falso se os
    // dados da volta ainda não chegaram (nada é consumido).
    bool tryLoopWrap(Deck& deck, StreamingSession& session, int64_t& position);

    // Um trecho de até kMaxBlockFrames (o corpo do render()); devolve quantos frames de saída cobriu
    // (menos que `numFrames` quando para num ponto do loop).
    int32_t renderBlock(float* out, int32_t numFrames);
    void waitRendersDrained();
    // Descarta o fade de performance (volume cheio no próximo som). Só com o som zerado.
    void cancelPerformanceFade();
    // Encerra qualquer transição (armada ou em andamento) e destrói a outra sessão. Thread de controle.
    void dropOtherDeck();
    Deck& primaryDeck() { return decks_[primary_.load(std::memory_order_acquire)]; }
    const Deck& primaryDeck() const { return decks_[primary_.load(std::memory_order_acquire)]; }

    // decks_[primary_] é a música principal; o outro guarda a próxima (Armed) ou a que sai
    // (Running/Finished). Só o render() troca primary_, e só ao começar uma transição.
    std::array<Deck, 2> decks_;
    std::atomic<int32_t> primary_{0};
    std::atomic<int32_t> transition_{static_cast<int32_t>(Transition::None)};
    std::atomic<int64_t> transitionStart_{0};
    std::atomic<int64_t> transitionLength_{0};
    std::atomic<bool> transitionStarted_{false};
    std::atomic<int64_t> transitionRemaining_{-1};
    // Só o render() usa: tamanho e progresso da transição em andamento.
    int64_t transitionTotal_ = 0;
    int64_t transitionDone_ = 0;
    // Soma da música que sai, antes da curva (memória fixa). Também guarda a junção do loop (as
    // duas coisas nunca acontecem no mesmo bloco).
    std::array<float, static_cast<size_t>(kMaxBlockFrames) * 2> outgoingMix_{};
    // Fades do trecho do bloco (memória fixa; um deck por vez).
    std::array<float, static_cast<size_t>(kMaxBlockFrames)> envelope_{};
    // Transpose: faixas "Não transpor" do bloco e da junção do loop (memória fixa).
    std::array<float, static_cast<size_t>(kMaxBlockFrames) * 2> fixedMix_{};
    std::array<float, static_cast<size_t>(kMaxBlockFrames) * 2> junctionFixed_{};
    // Atraso do transpose da principal, publicado a cada bloco (relógio exibido).
    std::atomic<int64_t> wetLatency_{0};
    std::atomic<bool> splitMode_{false};
    // Só o render(): frames da música em que o metrônomo não toca depois de ligar o transpose
    // tocando (os tempos desse trecho já soaram no som direto).
    int64_t metronomeHold_ = 0;
    std::atomic<int32_t> loopWraps_{0};

    std::atomic<int32_t> rendersInFlight_{0};
    std::atomic<int64_t> pendingSeek_{-1};
    std::atomic<bool> playing_{false};
    std::atomic<bool> finished_{false};
    std::atomic<float> masterGain_{1.0f};
    // Escrito só pelo render() (e por settleSilent()/seek() sem consumidor ativo).
    std::atomic<float> fadeGain_{0.0f};
    std::atomic<int32_t> fadeMs_{kDefaultFadeMs};
    std::atomic<bool> stalled_{false};
    std::atomic<bool> buffering_{false};
    std::atomic<int32_t> underruns_{0};
    std::atomic<int64_t> totalFrames_{0};
    std::atomic<int32_t> sampleRate_{0};
    // Relógio de apresentação: escrito só pelo render(), lido pela thread de controle.
    PresentationClock clock_;
    std::atomic<uint32_t> epoch_{0};
    std::atomic<int64_t> epochStart_{0};

    // Fade de performance: pedido publicado pela thread de controle (duração, depois geração).
    std::atomic<int64_t> perfRequestFrames_{0};
    std::atomic<uint32_t> perfGeneration_{0};
    std::atomic<int64_t> perfRemaining_{-1};
    std::atomic<bool> perfCompleted_{false};
    // Só o render() usa.
    uint32_t perfSeenGeneration_ = 0;
    int64_t perfTotal_ = 0;
    int64_t perfDone_ = 0;

    // Master atual, só pelo render().
    float masterCurrent_ = 1.0f;
    // Fade de volume: alvo e duração (thread de controle); nível atual (só o render()) e publicado.
    std::atomic<float> volumeTarget_{1.0f};
    std::atomic<int32_t> volumeFadeMs_{0};
    float volumeCurrent_ = 1.0f;
    std::atomic<float> volumeLevel_{1.0f};
    // Medidores: pico do Master desde a última leitura; picos do bloco (só o render()).
    std::atomic<float> masterPeak_{0.0f};
    std::array<float, kMaxMixTracks> blockPeaks_{};

    // Metrônomo (Etapa 4.12).
    Metronome metronome_;
    std::atomic<bool> metronomeFree_{false};
    std::atomic<int32_t> outputRate_{0};
    // Só o render(): o bloco anterior já tocava pelo relógio próprio.
    bool metronomeWasFree_ = false;
};

}  // namespace trakvion
