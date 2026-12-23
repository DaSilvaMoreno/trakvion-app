#pragma once

#include <array>
#include <atomic>
#include <vector>
#include <memory>
#include <mutex>

#include <oboe/Oboe.h>

#include "engine/MixerCore.h"
#include "engine/StreamingSession.h"

namespace trakvion {

// Códigos de retorno compartilhados com Kotlin (NativeStatus).
enum EngineStatus : int32_t {
    kEngineOk = 0,
    kEngineNoSession = -10,
    kEngineOpenFailed = -11,
    kEngineFormatMismatch = -12,
    kEngineStartFailed = -13,
    // Pedido que exige reprodução em andamento (ex.: fade de performance com o som parado).
    kEngineNotPlaying = -14,
    // Pedido recusado porque uma transição entre músicas está em andamento.
    kEngineBusy = -15,
    // Trecho de loop fora da música ou mais curto que o mínimo (1 s).
    kEngineInvalidRange = -16,
    // Os dados da posição atual não ficaram prontos no tempo pedido.
    kEngineTimeout = -20,
};

// Saída de áudio da sessão: um único stream Oboe estéreo em float cujo callback chama o mixer.
// Métodos de controle são serializados por um mutex; o callback nunca toma esse mutex.
class AudioEngine : public oboe::AudioStreamDataCallback, public oboe::AudioStreamErrorCallback {
public:
    AudioEngine() = default;
    ~AudioEngine() override;

    // Substitui a sessão carregada e inicia a preparação dela. Fecha o stream, porque a taxa de
    // amostragem pode mudar. Em falha a sessão é destruída (fecha as fontes).
    int32_t commitSession(std::unique_ptr<StreamingSession> session);
    int32_t play();
    int32_t pause();
    // Fade-out, para o stream e volta todas as faixas ao início. Uma próxima armada é descartada;
    // durante uma transição, a música que sai é liberada e a nova fica no início. Desliga o loop.
    int32_t stop();

    // ---- Loop de seção (Etapa 4.6) ----
    // Liga o loop no trecho [startFrame, endFrame) da música atual (substitui outro). kEngineNoSession
    // sem música, kEngineBusy durante uma transição, kEngineInvalidRange fora da música ou com menos
    // de 1 s.
    int32_t setLoop(int64_t startFrame, int64_t endFrame);
    // Desliga: a passagem atual termina (se a volta dela já foi decidida, ainda volta uma vez).
    void clearLoop();
    // Salto natural (Etapa 4.9): ao chegar a `fromFrame`, continua em `toFrame`, uma vez, com a
    // junção do loop. Substitui o loop; clearLoop() cancela antes da decisão (≈ 1 s antes).
    // kEngineNoSession, kEngineBusy (transição em andamento) ou kEngineInvalidRange.
    int32_t armJump(int64_t fromFrame, int64_t toFrame);
    bool jumpPending() const { return mixer_.jumpPending(); }
    bool loopEnabled() const { return mixer_.loopEnabled(); }
    bool loopExiting() const { return mixer_.loopExiting(); }
    int32_t loopWraps() const { return mixer_.loopWraps(); }

    // ---- Medidores de sinal (Etapa 4.8) ----
    // Picos desde a leitura anterior (ver MixerCore::readMeters). Mesma thread dos outros comandos.
    int32_t readMeters(float* out, int32_t capacity) { return mixer_.readMeters(out, capacity); }

    // ---- Crossfade (Etapa 4.4) ----
    // Prepara a próxima música (já montada na taxa da atual; inicia a leitura dela) e a arma para
    // entrar quando a atual chegar a `startFrame`, com `lengthFrames` de transição. Não fecha o
    // stream nem mexe na atual. Substitui uma próxima já armada. kEngineNoSession sem música atual,
    // kEngineFormatMismatch com taxa diferente, kEngineBusy durante uma transição; em falha a sessão
    // é destruída (fecha as fontes).
    int32_t prepareNext(std::unique_ptr<StreamingSession> session, int64_t startFrame, int64_t lengthFrames);
    // Trecho tocado (Etapa 4.13): começo, fim (<= 0 ou >= duração = fim do arquivo) e fades, em
    // frames. Da música atual (busca para dentro se a posição ficar fora) ou da próxima armada (que
    // passa a começar no começo do trecho). Valores fora dos limites são ajustados.
    int32_t setTrim(int64_t startFrame, int64_t endFrame, int64_t fadeInFrames, int64_t fadeOutFrames);
    int32_t setNextTrim(int64_t startFrame, int64_t endFrame, int64_t fadeInFrames, int64_t fadeOutFrames);
    // Saída escolhida (Etapa 4.16.2): id do aparelho do Android; 0 = automático (o Android escolhe).
    // Tocando, o som desce (fade da pausa), a saída troca e a música volta do mesmo ponto.
    int32_t setOutputDevice(int32_t deviceId);
    // Aparelho em que o stream está tocando agora (0 sem stream).
    int32_t outputDeviceId();
    // Teste de saídas (Etapa 4.16): abre e fecha na hora uma saída compartilhada no aparelho
    // `deviceId` com `channels` canais, sem conversão de canais. Em sucesso, devolve kEngineOk e
    // quantos canais e que taxa o Android abriu de fato. Não mexe no stream da música.
    static int32_t probeOutput(int32_t deviceId, int32_t channels, int32_t& openedChannels, int32_t& openedRate);
    static SongTrim makeTrim(int64_t total, int64_t startFrame, int64_t endFrame, int64_t fadeInFrames,
                             int64_t fadeOutFrames);
    // Estado da próxima armada: kEngineOk = pronta; kEngineTimeout = ainda preparando; erro de
    // leitura (< 0) da próxima; kEngineNoSession = nada armado.
    int32_t nextStatus();
    // Descarta a próxima armada (antes de a transição começar).
    void cancelNext();
    // Libera a música que saiu (depois que a transição terminou). Falso se não havia.
    bool retireOutgoing();
    // MixerCore::Transition como inteiro (0 nenhuma, 1 armada, 2 em andamento, 3 concluída).
    int32_t transitionState() const { return static_cast<int32_t>(mixer_.transition()); }
    // Frames que faltam para a música que sai zerar, ou -1 sem transição em andamento.
    int64_t transitionRemainingFrames() const { return mixer_.transitionRemainingFrames(); }
    // Verdadeiro uma única vez depois que a próxima virou a atual.
    bool consumeTransitionStarted() { return mixer_.consumeTransitionStarted(); }
    // Mixagem da próxima armada (sem lock, como setTrackGain).
    void setNextTrackGain(int32_t index, float gain) { mixer_.setNextTrackGain(index, gain); }
    void setNextTrackPan(int32_t index, float pan) { mixer_.setNextTrackPan(index, pan); }
    // Reposiciona todas as faixas. Tocando: fade-out, prepara a nova posição e volta com fade-in.
    int32_t seek(int64_t frame);
    // Fade de performance (segundos): só inicia a rampa e retorna; não espera nem segura o mutex.
    // Quando o som zera, consumeFadeCompleted() fica verdadeiro e quem controla faz o stop.
    int32_t fadeOut(int32_t ms);
    // Espera os dados da posição atual ficarem prontos. kEngineOk, erro de leitura ou kEngineTimeout.
    int32_t awaitReady(int32_t timeoutMs);
    // Para a reprodução, fecha o stream e libera as faixas.
    void unload();
    void setFadeDurationMs(int32_t ms);
    // Mixer (Etapa 3.10): só gravam o alvo; a rampa acontece no callback. Sem lock.
    void setTrackGain(int32_t index, float gain) { mixer_.setTrackGain(index, gain); }
    void setTrackPan(int32_t index, float pan) { mixer_.setTrackPan(index, pan); }
    void setMasterGain(float gain) { mixer_.setMasterGain(gain); }

    // Fade de volume: abaixa (ou volta) o volume de tudo sem parar (ver MixerCore::setVolumeFade).
    void setVolumeFade(float level, int32_t ms) { mixer_.setVolumeFade(level, ms); }
    float volumeFadeLevel() const { return mixer_.volumeFadeLevel(); }

    // ---- Metrônomo (Etapa 4.12) ----
    // Grade, modo e volume (sem lock: valem no próximo bloco). originMs = 1º tempo na música.
    void setMetronome(bool enabled, double bpm, int32_t beatsPerBar, int32_t subdivisions, double originMs, int32_t mode,
                      float gain);
    // Som do click (0 Clássico, 1 Madeira, 2 Baqueta, 3 Cowbell).
    void setMetronomeClickKit(int32_t kit);
    // Panorama do metrônomo (-1 a 1), na hora.
    void setMetronomePan(float pan);
    // Transpose (Etapa 4.14): semitons (-6 a 6) da atual ou da próxima armada; faixa que não muda
    // de tom (índice na ordem da sessão). Na hora.
    void setTranspose(int32_t semitones) { mixer_.setTranspose(semitones); }
    int32_t setNextTranspose(int32_t semitones);
    void setTrackTransposeFixed(int32_t index, bool fixed) { mixer_.setTrackTransposeFixed(index, fixed); }
    void setNextTrackTransposeFixed(int32_t index, bool fixed) { mixer_.setNextTrackTransposeFixed(index, fixed); }
    // Modo dividido (Etapa 4.16.3): L = banda (faixas marcadas e metrônomo), R = mesa. Na hora.
    void setSplitMode(bool on) { mixer_.setSplitMode(on); }
    void setTrackSplitLeft(int32_t index, bool left) { mixer_.setTrackSplitLeft(index, left); }
    void setNextTrackSplitLeft(int32_t index, bool left) { mixer_.setNextTrackSplitLeft(index, left); }
    // Voz que conta o tempo number (1 a 12), mono em rate Hz; vazia apaga.
    void setMetronomeVoice(int32_t number, std::vector<float> samples, int32_t rate);
    // Metrônomo sozinho: mantém o stream ligado com a música parada. kEngineOk ou erro ao abrir.
    int32_t setMetronomeFreeRunning(bool on);

    int64_t positionFrames() const { return mixer_.positionFrames(); }
    // Posição estimada do áudio que está saindo agora (ver PresentationClock). Com o stream parado,
    // igual à posição lógica.
    int64_t presentedPositionFrames();
    // Última latência de saída estimada (ms) e se veio de um timestamp válido do dispositivo.
    double outputLatencyMs() const { return lastLatencyMs_.load(); }
    bool latencyFromTimestamp() const { return latencyFromTimestamp_.load(); }
    int64_t totalFrames() const { return mixer_.totalFrames(); }
    int32_t sampleRate() const { return mixer_.sampleRate(); }
    bool consumeFinished() { return mixer_.consumeFinished(); }
    // Frames que faltam no fade de performance, ou -1 sem fade ativo.
    int64_t fadeRemainingFrames() const { return mixer_.performanceFadeRemainingFrames(); }
    bool consumeFadeCompleted() { return mixer_.consumePerformanceFadeCompleted(); }
    bool isBuffering() const { return mixer_.isBuffering(); }
    int32_t underrunCount() const { return mixer_.underrunCount(); }
    // Erro de leitura da sessão (0 = nenhum) e a faixa correspondente.
    int32_t streamReadError();
    int32_t streamReadErrorTrack();
    // Erro informado pelo Oboe depois de fechar o stream (ex.: fone desconectado). 0 = nenhum.
    int32_t consumeStreamError() { return streamError_.exchange(0); }
    int32_t xRunCount();

    oboe::DataCallbackResult onAudioReady(oboe::AudioStream* stream, void* audioData,
                                          int32_t numFrames) override;
    void onErrorAfterClose(oboe::AudioStream* stream, oboe::Result error) override;

private:
    int32_t openStreamLocked();
    // Metrônomo sozinho ligado e o stream parado: abre (se preciso) e liga o stream.
    int32_t resumeFreeMetronomeLocked();
    // Remonta os sons do metrônomo na taxa rate (clicks do kit + vozes reamostradas).
    void rebuildMetronomeBankLocked(int32_t rate);
    void closeStreamLocked();
    // Espera o fade-out do mixer terminar e para o stream de forma síncrona.
    void quietStreamLocked();
    // Espera o fade-out terminar sem parar o stream (usado na busca).
    void waitSilentLocked();
    // Busca com o mutex já travado (seek e setTrim).
    int32_t seekLocked(int64_t frame);

    std::mutex mutex_;
    std::shared_ptr<oboe::AudioStream> stream_;
    // Protegido por mutex_: o stream recebeu requestStart() e ainda não foi parado.
    bool streamStarted_ = false;
    // Protegido por mutex_: frames entregues pelo mixer quando o stream atual foi aberto.
    int64_t deliveredAtOpen_ = 0;
    int64_t lastDiagnosticNs_ = 0;
    std::atomic<double> lastLatencyMs_{0.0};
    std::atomic<bool> latencyFromTimestamp_{false};
    MixerCore mixer_;
    std::atomic<int32_t> streamError_{0};
    std::atomic<bool> streamClosedByError_{false};
    // Saída escolhida (Etapa 4.16.2), sob o mutex; oboe::kUnspecified (0) = automático.
    int32_t preferredDevice_ = 0;
    // Protegido por mutex_: trecho do loop pedido (para desligar mantendo o trecho da passagem).
    int64_t loopStart_ = -1;
    int64_t loopEnd_ = -1;
    // Protegidos por mutex_: metrônomo (Etapa 4.12).
    int32_t metronomeKit_ = 0;
    std::array<std::vector<float>, MetronomeBank::kMaxVoices> metronomeVoices_{};
    std::array<int32_t, MetronomeBank::kMaxVoices> metronomeVoiceRates_{};
    int32_t metronomeBankRate_ = 0;
    bool metronomeFree_ = false;
};

}  // namespace trakvion
