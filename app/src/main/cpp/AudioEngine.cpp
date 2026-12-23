#include "AudioEngine.h"

#include <android/log.h>

#include <time.h>

#include <chrono>
#include <thread>

#define LOG_TAG "TrakvionEngine"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace trakvion {

namespace {
// Taxa do stream quando o metrônomo toca sozinho sem música carregada.
constexpr int32_t kFreeMetronomeRate = 48000;
}  // namespace

AudioEngine::~AudioEngine() {
    unload();
}

int32_t AudioEngine::commitSession(std::unique_ptr<StreamingSession> session) {
    std::lock_guard<std::mutex> lock(mutex_);
    mixer_.pause();
    quietStreamLocked();
    closeStreamLocked();
    mixer_.setSession(nullptr);  // Libera a sessão anterior antes de a nova alocar memória de trabalho.
    loopStart_ = loopEnd_ = -1;  // Sessão nova começa sem loop.
    if (!session) return kEngineNoSession;
    const int32_t status = session->start();
    if (status != kLoadOk) {
        LOGE("Falha ao iniciar a sessão: %d", status);
        return status;  // `session` é destruída aqui: fecha as fontes.
    }
    const size_t tracks = session->trackCount();
    const int32_t rate = session->sampleRate();
    const long long frames = static_cast<long long>(session->totalFrames());
    const long long bytes = static_cast<long long>(session->usedBytes());
    mixer_.setSession(std::move(session));
    LOGI("Sessão em streaming: %zu faixas, %d Hz, %lld frames, %lld bytes de buffers", tracks, rate, frames, bytes);
    resumeFreeMetronomeLocked();  // Metrônomo sozinho volta na taxa da música nova.
    return kEngineOk;
}

int32_t AudioEngine::play() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (mixer_.totalFrames() <= 0) return kEngineNoSession;

    if (streamClosedByError_.exchange(false)) {
        // O Oboe já fechou o stream ao reportar o erro; descarta a referência e abre outro.
        stream_.reset();
        streamStarted_ = false;
        mixer_.settleSilent();
    }
    if (!stream_) {
        int32_t status = openStreamLocked();
        if (status != kEngineOk) {
            // Um dispositivo recém-conectado pode ainda estar se configurando: uma nova tentativa.
            LOGE("Abertura do stream falhou (%d); tentando de novo em 300 ms", status);
            std::this_thread::sleep_for(std::chrono::milliseconds(300));
            status = openStreamLocked();
        }
        if (status != kEngineOk) return status;
    }
    if (!streamStarted_ && mixer_.positionFrames() >= mixer_.totalFrames()) {
        mixer_.seek(0);  // Play depois do fim recomeça do início.
    }

    mixer_.play();
    if (!streamStarted_) {
        const oboe::Result result = stream_->requestStart();
        if (result != oboe::Result::OK) {
            LOGE("requestStart falhou: %s", oboe::convertToText(result));
            mixer_.pause();
            mixer_.settleSilent();
            closeStreamLocked();
            return kEngineStartFailed;
        }
        streamStarted_ = true;
    }
    return kEngineOk;
}

int32_t AudioEngine::pause() {
    std::lock_guard<std::mutex> lock(mutex_);
    mixer_.pause();
    quietStreamLocked();
    LOGI("Pausa em %lld frames", static_cast<long long>(mixer_.positionFrames()));
    resumeFreeMetronomeLocked();
    return kEngineOk;
}

int32_t AudioEngine::stop() {
    std::lock_guard<std::mutex> lock(mutex_);
    mixer_.pause();
    quietStreamLocked();
    // Stop nunca avança: uma próxima ainda não iniciada é descartada. Durante a transição, a busca
    // abaixo libera a música que sai e a nova (já a atual) volta ao início.
    if (mixer_.cancelArmedTransition()) LOGI("Próxima armada descartada pelo stop");
    // Stop desliga o loop (a busca abaixo recomeça as passagens).
    mixer_.setLoop(-1, -1, false);
    loopStart_ = loopEnd_ = -1;
    mixer_.seek(0);
    LOGI("Parado, posição %lld", static_cast<long long>(mixer_.positionFrames()));
    resumeFreeMetronomeLocked();
    return kEngineOk;
}

int32_t AudioEngine::setLoop(int64_t startFrame, int64_t endFrame) {
    std::lock_guard<std::mutex> lock(mutex_);
    const int64_t total = mixer_.totalFrames();
    if (total <= 0) return kEngineNoSession;
    const auto transition = mixer_.transition();
    if (transition == MixerCore::Transition::Running || transition == MixerCore::Transition::Finished) return kEngineBusy;
    if (startFrame < 0 || endFrame > total || endFrame - startFrame < mixer_.sampleRate()) return kEngineInvalidRange;
    loopStart_ = startFrame;
    loopEnd_ = endFrame;
    mixer_.setLoop(startFrame, endFrame, true);
    LOGI("Loop ligado: %lld a %lld", static_cast<long long>(startFrame), static_cast<long long>(endFrame));
    return kEngineOk;
}

int32_t AudioEngine::armJump(int64_t fromFrame, int64_t toFrame) {
    std::lock_guard<std::mutex> lock(mutex_);
    const int64_t total = mixer_.totalFrames();
    if (total <= 0) return kEngineNoSession;
    const auto transition = mixer_.transition();
    if (transition == MixerCore::Transition::Running || transition == MixerCore::Transition::Finished) return kEngineBusy;
    if (fromFrame <= 0 || fromFrame > total || toFrame < 0 || toFrame >= total) return kEngineInvalidRange;
    // Mesmo lugar do loop: clearLoop() desarma.
    loopStart_ = toFrame;
    loopEnd_ = fromFrame;
    mixer_.setJump(fromFrame, toFrame);
    LOGI("Salto armado: de %lld para %lld", static_cast<long long>(fromFrame), static_cast<long long>(toFrame));
    return kEngineOk;
}

void AudioEngine::clearLoop() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (loopStart_ < 0) return;
    // Mantém o trecho: a passagem atual termina e, se a volta já estava decidida, ainda volta uma vez.
    mixer_.setLoop(loopStart_, loopEnd_, false);
    LOGI("Loop/salto desligado (%s)", mixer_.loopExiting() || mixer_.jumpPending() ? "volta já decidida" : "segue a música");
}

int32_t AudioEngine::prepareNext(std::unique_ptr<StreamingSession> session, int64_t startFrame,
                                 int64_t lengthFrames) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!session || mixer_.totalFrames() <= 0) return kEngineNoSession;
    if (session->sampleRate() != mixer_.sampleRate()) return kEngineFormatMismatch;
    const auto current = mixer_.transition();
    if (current == MixerCore::Transition::Running || current == MixerCore::Transition::Finished) return kEngineBusy;
    if (mixer_.cancelArmedTransition()) LOGI("Próxima armada substituída");
    // Inicia a leitura da próxima (thread própria, pré-preenchimento) sem tocar no stream.
    const int32_t status = session->start();
    if (status != kLoadOk) {
        LOGE("Falha ao preparar a próxima: %d", status);
        return status;  // `session` é destruída aqui: fecha as fontes.
    }
    const size_t tracks = session->trackCount();
    const long long bytes = static_cast<long long>(session->usedBytes());
    if (!mixer_.armTransition(session, startFrame, lengthFrames)) return kEngineBusy;
    LOGI("Próxima armada: %zu faixas, %lld bytes de buffers, entrada em %lld, transição de %lld frames",
         tracks, bytes, static_cast<long long>(startFrame), static_cast<long long>(lengthFrames));
    return kEngineOk;
}

int32_t AudioEngine::setTrim(int64_t startFrame, int64_t endFrame, int64_t fadeInFrames, int64_t fadeOutFrames) {
    std::lock_guard<std::mutex> lock(mutex_);
    const int64_t total = mixer_.totalFrames();
    if (total <= 0) return kEngineNoSession;
    const SongTrim trim = makeTrim(total, startFrame, endFrame, fadeInFrames, fadeOutFrames);
    mixer_.setTrim(trim);
    // Posição fora do novo trecho: vai para dentro dele (a mesma busca de sempre).
    const int64_t position = mixer_.positionFrames();
    const int64_t end = trim.end >= 0 ? trim.end : total;
    if (position < trim.start || position > end) seekLocked(std::clamp<int64_t>(position, trim.start, end));
    LOGI("Trecho: %lld a %lld, fade in %lld, fade out %lld", static_cast<long long>(trim.start),
         static_cast<long long>(end), static_cast<long long>(trim.fadeIn), static_cast<long long>(trim.fadeOut));
    return kEngineOk;
}

int32_t AudioEngine::setNextTrim(int64_t startFrame, int64_t endFrame, int64_t fadeInFrames, int64_t fadeOutFrames) {
    std::lock_guard<std::mutex> lock(mutex_);
    const int64_t total = mixer_.nextTotalFrames();
    if (total <= 0) return kEngineNoSession;
    return mixer_.setNextTrim(makeTrim(total, startFrame, endFrame, fadeInFrames, fadeOutFrames)) ? kEngineOk : kEngineBusy;
}

SongTrim AudioEngine::makeTrim(int64_t total, int64_t startFrame, int64_t endFrame, int64_t fadeInFrames,
                               int64_t fadeOutFrames) {
    // Limites: começo antes do fim; fades dentro do trecho e sem se cruzar.
    SongTrim trim;
    trim.end = endFrame > 0 && endFrame < total ? endFrame : -1;
    const int64_t end = trim.end >= 0 ? trim.end : total;
    trim.start = std::clamp<int64_t>(startFrame, 0, std::max<int64_t>(0, end - 1));
    const int64_t length = end - trim.start;
    trim.fadeIn = std::clamp<int64_t>(fadeInFrames, 0, length);
    trim.fadeOut = std::clamp<int64_t>(fadeOutFrames, 0, length - trim.fadeIn);
    return trim;
}

int32_t AudioEngine::nextStatus() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (mixer_.transition() != MixerCore::Transition::Armed) return kEngineNoSession;
    const int32_t error = mixer_.nextStreamError();
    if (error != 0) return error;
    return mixer_.nextDataReady() ? kEngineOk : kEngineTimeout;
}

void AudioEngine::cancelNext() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (mixer_.cancelArmedTransition()) LOGI("Próxima armada descartada");
}

bool AudioEngine::retireOutgoing() {
    std::lock_guard<std::mutex> lock(mutex_);
    const bool retired = mixer_.retireOutgoing();
    if (retired) loopStart_ = loopEnd_ = -1;  // O loop era da música que saiu.
    if (retired) LOGI("Transição concluída: música anterior liberada");
    return retired;
}

int32_t AudioEngine::seek(int64_t frame) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (mixer_.totalFrames() <= 0) return kEngineNoSession;
    return seekLocked(frame);
}

int32_t AudioEngine::seekLocked(int64_t frame) {
    const bool wasPlaying = mixer_.isPlaying();
    if (wasPlaying) {
        // Fade-out com o stream ligado; o mixer volta com fade-in quando a nova posição estiver pronta.
        mixer_.pause();
        waitSilentLocked();
    }
    mixer_.seek(frame);
    if (wasPlaying) mixer_.play();
    LOGI("Busca para %lld frames", static_cast<long long>(mixer_.positionFrames()));
    return kEngineOk;
}

int32_t AudioEngine::fadeOut(int32_t ms) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (mixer_.totalFrames() <= 0) return kEngineNoSession;
    if (!stream_ || !streamStarted_ || !mixer_.beginPerformanceFade(ms)) return kEngineNotPlaying;
    LOGI("Fade de performance de %d ms a partir de %lld frames", ms, static_cast<long long>(mixer_.positionFrames()));
    return kEngineOk;
}

int32_t AudioEngine::awaitReady(int32_t timeoutMs) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeoutMs);
    while (true) {
        {
            // O lock impede que a sessão seja trocada enquanto é consultada.
            std::lock_guard<std::mutex> lock(mutex_);
            if (mixer_.totalFrames() <= 0) return kEngineNoSession;
            const int32_t error = mixer_.streamError();
            if (error != 0) return error;
            if (mixer_.dataReady()) return kEngineOk;
        }
        if (std::chrono::steady_clock::now() >= deadline) return kEngineTimeout;
        std::this_thread::sleep_for(std::chrono::milliseconds(2));
    }
}

namespace {
int64_t monotonicNanos() {
    timespec now{};
    clock_gettime(CLOCK_MONOTONIC, &now);
    return static_cast<int64_t>(now.tv_sec) * 1000000000LL + now.tv_nsec;
}
}  // namespace

int64_t AudioEngine::presentedPositionFrames() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!stream_ || !streamStarted_ || streamClosedByError_.load()) return mixer_.positionFrames();
    const int32_t rate = mixer_.sampleRate();
    if (rate <= 0) return mixer_.positionFrames();

    // Fallback documentado: latência mínima conhecida = o buffer do stream.
    int64_t latencyFrames = stream_->getBufferSizeInFrames();
    bool fromTimestamp = false;

    const int64_t delivered = mixer_.deliveredFrames() - deliveredAtOpen_;
    const int64_t written = stream_->getFramesWritten();
    // Domínio dos contadores do stream: a taxa da sessão (razão 1) ou a do dispositivo, quando o
    // Oboe converte a taxa no caminho. Medido em vez de presumido.
    double ratio = (delivered > rate / 2 && written > 0) ? static_cast<double>(written) / delivered : 1.0;
    // Medido no Galaxy Tab A: os contadores ficam na taxa da sessão (razão ~1, com o Oboe segurando
    // ~180 frames internamente). Perto de 1, usa exatamente 1.
    if (ratio > 0.98 && ratio < 1.02) ratio = 1.0;
    const int64_t now = monotonicNanos();
    const auto timestamp = stream_->getTimestamp(CLOCK_MONOTONIC);
    double ageMs = -1;
    if (timestamp && ratio > 0.5 && ratio < 2.0) {
        const auto& value = timestamp.value();
        ageMs = (now - value.timestamp) / 1e6;
        // Frame do stream que está saindo agora, extrapolado a partir do timestamp.
        const double presentedNow = value.position + (now - value.timestamp) * (rate * ratio) / 1e9;
        // A caminho da saída = tudo o que o mixer entregou menos o que já saiu, incluindo o que o
        // Oboe ainda segura internamente (entregue mas não contado em getFramesWritten).
        const double inFlight = delivered - presentedNow / ratio;  // Em frames da sessão.
        // Descarta timestamps obsoletos (> 500 ms) ou incoerentes (latência fora de 0..1 s).
        if (ageMs >= 0 && ageMs < 500 && inFlight >= 0 && inFlight <= rate) {
            latencyFrames = static_cast<int64_t>(inFlight);
            fromTimestamp = true;
        }
    }
    lastLatencyMs_.store(latencyFrames * 1000.0 / rate);
    latencyFromTimestamp_.store(fromTimestamp);

    if (now - lastDiagnosticNs_ > 2000000000LL) {
        lastDiagnosticNs_ = now;
        const auto oboeLatency = stream_->calculateLatencyMillis();
        LOGI("Latência: %.1f ms (%s); entregues %lld, escritos no stream %lld (razão %.4f), "
             "idade do timestamp %.1f ms, calculateLatencyMillis %s%.1f ms",
             latencyFrames * 1000.0 / rate, fromTimestamp ? "timestamp" : "fallback=buffer",
             static_cast<long long>(delivered), static_cast<long long>(written), ratio, ageMs,
             oboeLatency ? "" : "indisponível ", oboeLatency ? oboeLatency.value() : 0.0);
    }
    return mixer_.presentedPositionFrames(latencyFrames);
}

int32_t AudioEngine::streamReadError() {
    std::lock_guard<std::mutex> lock(mutex_);
    return mixer_.streamError();
}

int32_t AudioEngine::streamReadErrorTrack() {
    std::lock_guard<std::mutex> lock(mutex_);
    return mixer_.streamErrorTrack();
}

void AudioEngine::unload() {
    std::lock_guard<std::mutex> lock(mutex_);
    mixer_.pause();
    quietStreamLocked();
    closeStreamLocked();
    mixer_.setSession(nullptr);
    loopStart_ = loopEnd_ = -1;
    resumeFreeMetronomeLocked();
}

void AudioEngine::setFadeDurationMs(int32_t ms) {
    mixer_.setFadeDurationMs(ms);
}

void AudioEngine::waitSilentLocked() {
    if (!stream_ || !streamStarted_ || streamClosedByError_.load()) return;
    // O fade acontece no callback; aqui só se espera ele terminar, com limite de tempo para
    // não travar se o dispositivo parar de chamar o callback.
    const auto deadline = std::chrono::steady_clock::now() +
                          std::chrono::milliseconds(mixer_.fadeDurationMs() * 4 + 200);
    while (!mixer_.isSilent() && std::chrono::steady_clock::now() < deadline) {
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    if (!mixer_.isSilent()) LOGE("Fade não concluiu no tempo esperado; seguindo mesmo assim");
}

void AudioEngine::quietStreamLocked() {
    if (stream_ && streamStarted_ && !streamClosedByError_.load()) {
        waitSilentLocked();
        // stop() é síncrono: ao retornar, nenhum callback está rodando.
        stream_->stop();
        LOGI("Stream parado, xruns: %d", stream_->getXRunCount().value());
    }
    streamStarted_ = false;
    mixer_.settleSilent();
}

int32_t AudioEngine::xRunCount() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!stream_ || streamClosedByError_.load()) return -1;
    const auto result = stream_->getXRunCount();
    return result ? result.value() : -1;
}

oboe::DataCallbackResult AudioEngine::onAudioReady(oboe::AudioStream* /*stream*/, void* audioData,
                                                   int32_t numFrames) {
    mixer_.render(static_cast<float*>(audioData), numFrames);
    return oboe::DataCallbackResult::Continue;
}

void AudioEngine::onErrorAfterClose(oboe::AudioStream* /*stream*/, oboe::Result error) {
    // Chamado numa thread do Oboe depois que o stream foi fechado. Não reabre aqui: a interface
    // é informada e um novo play() abre outro stream.
    LOGE("Stream encerrado por erro: %s", oboe::convertToText(error));
    mixer_.pause();
    streamClosedByError_.store(true);
    streamError_.store(static_cast<int32_t>(error));
}

int32_t AudioEngine::openStreamLocked() {
    // Sem música carregada (metrônomo sozinho), a taxa padrão de saída.
    const int32_t rate = mixer_.sampleRate() > 0 ? mixer_.sampleRate() : kFreeMetronomeRate;
    oboe::AudioStreamBuilder builder;
    builder.setDirection(oboe::Direction::Output)
        ->setDeviceId(preferredDevice_)
        ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
        ->setSharingMode(oboe::SharingMode::Exclusive)
        ->setFormat(oboe::AudioFormat::Float)
        ->setFormatConversionAllowed(true)
        ->setChannelCount(oboe::ChannelCount::Stereo)
        ->setChannelConversionAllowed(true)
        ->setSampleRate(rate)
        ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium)
        ->setUsage(oboe::Usage::Media)
        ->setContentType(oboe::ContentType::Music)
        ->setDataCallback(this)
        ->setErrorCallback(this);

    const oboe::Result result = builder.openStream(stream_);
    if (result != oboe::Result::OK) {
        LOGE("openStream falhou: %s", oboe::convertToText(result));
        stream_.reset();
        return kEngineOpenFailed;
    }
    // O relógio do mixer conta frames na taxa da sessão: o stream precisa aceitar exatamente
    // essa taxa (o Oboe converte para a taxa do dispositivo quando necessário).
    if (stream_->getSampleRate() != rate || stream_->getChannelCount() != 2 ||
        stream_->getFormat() != oboe::AudioFormat::Float) {
        LOGE("Stream aberto com formato inesperado: %d Hz, %d canais", stream_->getSampleRate(),
             stream_->getChannelCount());
        closeStreamLocked();
        return kEngineFormatMismatch;
    }
    stream_->setBufferSizeInFrames(stream_->getFramesPerBurst() * 2);
    deliveredAtOpen_ = mixer_.deliveredFrames();
    mixer_.setOutputRate(rate);
    if (metronomeBankRate_ != rate) rebuildMetronomeBankLocked(rate);
    LOGI("Stream aberto: %d Hz, burst %d, buffer %d, API %s, %s", rate, stream_->getFramesPerBurst(),
         stream_->getBufferSizeInFrames(),
         stream_->getAudioApi() == oboe::AudioApi::AAudio ? "AAudio" : "OpenSL ES",
         stream_->getSharingMode() == oboe::SharingMode::Exclusive ? "exclusivo" : "compartilhado");
    return kEngineOk;
}

void AudioEngine::closeStreamLocked() {
    if (!stream_) return;
    if (!streamClosedByError_.exchange(false)) {
        stream_->stop();
        stream_->close();
    }
    stream_.reset();
    streamStarted_ = false;
}

// ---- Metrônomo (Etapa 4.12) ----

void AudioEngine::setMetronome(bool enabled, double bpm, int32_t beatsPerBar, int32_t subdivisions, double originMs,
                               int32_t mode, float gain) {
    Metronome& metronome = mixer_.metronome();
    metronome.setGrid(bpm, beatsPerBar, originMs, subdivisions);
    metronome.setMode(mode);
    metronome.setGain(gain);
    metronome.setEnabled(enabled);
}

int32_t AudioEngine::setOutputDevice(int32_t deviceId) {
    std::lock_guard<std::mutex> lock(mutex_);
    const int32_t wanted = deviceId > 0 ? deviceId : oboe::kUnspecified;
    if (wanted == preferredDevice_) return kEngineOk;
    preferredDevice_ = wanted;
    if (!stream_ || streamClosedByError_.load()) return kEngineOk;  // A próxima abertura já usa a escolhida.
    const bool wasPlaying = mixer_.isPlaying();
    const bool wasRunning = streamStarted_;
    // O som desce com o fade da pausa, a saída troca e a música volta do mesmo ponto.
    mixer_.pause();
    quietStreamLocked();
    closeStreamLocked();
    LOGI("Saída escolhida: %d (%s)", wanted, wanted == oboe::kUnspecified ? "automático" : "aparelho");
    if (wasPlaying) {
        const int32_t status = openStreamLocked();
        if (status != kEngineOk) return status;
        mixer_.play();
        const oboe::Result result = stream_->requestStart();
        if (result != oboe::Result::OK) {
            LOGE("requestStart (troca de saída) falhou: %s", oboe::convertToText(result));
            mixer_.pause();
            mixer_.settleSilent();
            closeStreamLocked();
            return kEngineStartFailed;
        }
        streamStarted_ = true;
    } else if (wasRunning) {
        resumeFreeMetronomeLocked();  // Metrônomo sozinho continua, na saída nova.
    }
    return kEngineOk;
}

int32_t AudioEngine::outputDeviceId() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!stream_ || streamClosedByError_.load()) return 0;
    return stream_->getDeviceId();
}

int32_t AudioEngine::probeOutput(int32_t deviceId, int32_t channels, int32_t& openedChannels, int32_t& openedRate) {
    oboe::AudioStreamBuilder builder;
    builder.setDirection(oboe::Direction::Output)
        ->setDeviceId(deviceId)
        ->setSharingMode(oboe::SharingMode::Shared)
        ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
        ->setFormat(oboe::AudioFormat::Float)
        ->setFormatConversionAllowed(true)
        ->setChannelCount(channels)
        ->setChannelConversionAllowed(false)  // Queremos saber o que o aparelho abre de verdade.
        ->setUsage(oboe::Usage::Media)
        ->setContentType(oboe::ContentType::Music);
    std::shared_ptr<oboe::AudioStream> probe;
    const oboe::Result result = builder.openStream(probe);
    if (result != oboe::Result::OK || !probe) {
        LOGI("Teste de saída %d com %d canais: %s", deviceId, channels, oboe::convertToText(result));
        return kEngineOpenFailed;
    }
    openedChannels = probe->getChannelCount();
    openedRate = probe->getSampleRate();
    LOGI("Teste de saída %d com %d canais: abriu %d canais a %d Hz (aparelho %d)", deviceId, channels, openedChannels,
         openedRate, probe->getDeviceId());
    probe->close();
    return kEngineOk;
}

int32_t AudioEngine::setNextTranspose(int32_t semitones) {
    std::lock_guard<std::mutex> lock(mutex_);
    return mixer_.setNextTranspose(semitones) ? kEngineOk : kEngineNoSession;
}

void AudioEngine::setMetronomePan(float pan) {
    mixer_.metronome().setPan(pan);
}

void AudioEngine::setMetronomeClickKit(int32_t kit) {
    std::lock_guard<std::mutex> lock(mutex_);
    const int32_t valid = kit >= 0 && kit < kMetronomeClickKits ? kit : 0;
    if (valid == metronomeKit_ && metronomeBankRate_ > 0) return;
    metronomeKit_ = valid;
    if (metronomeBankRate_ > 0) rebuildMetronomeBankLocked(metronomeBankRate_);
}

void AudioEngine::setMetronomeVoice(int32_t number, std::vector<float> samples, int32_t rate) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (number < 1 || number > MetronomeBank::kMaxVoices) return;
    const size_t index = static_cast<size_t>(number - 1);
    metronomeVoices_[index] = std::move(samples);
    metronomeVoiceRates_[index] = rate;
    if (metronomeBankRate_ > 0) rebuildMetronomeBankLocked(metronomeBankRate_);
}

int32_t AudioEngine::setMetronomeFreeRunning(bool on) {
    std::lock_guard<std::mutex> lock(mutex_);
    metronomeFree_ = on;
    mixer_.setMetronomeFreeRunning(on);
    if (on) return resumeFreeMetronomeLocked();
    // Desligado com a música parada: o stream para (como numa pausa).
    if (!mixer_.isPlaying()) quietStreamLocked();
    return kEngineOk;
}

int32_t AudioEngine::resumeFreeMetronomeLocked() {
    if (!metronomeFree_ || streamStarted_) return kEngineOk;
    if (streamClosedByError_.exchange(false)) {
        stream_.reset();
        mixer_.settleSilent();
    }
    if (!stream_) {
        const int32_t status = openStreamLocked();
        if (status != kEngineOk) return status;
    } else if (metronomeBankRate_ <= 0) {
        rebuildMetronomeBankLocked(mixer_.sampleRate() > 0 ? mixer_.sampleRate() : kFreeMetronomeRate);
    }
    const oboe::Result result = stream_->requestStart();
    if (result != oboe::Result::OK) {
        LOGE("requestStart (metrônomo) falhou: %s", oboe::convertToText(result));
        closeStreamLocked();
        return kEngineStartFailed;
    }
    streamStarted_ = true;
    LOGI("Metrônomo sozinho tocando");
    return kEngineOk;
}

void AudioEngine::rebuildMetronomeBankLocked(int32_t rate) {
    auto bank = std::make_unique<MetronomeBank>();
    bank->sampleRate = rate;
    bank->sounds[MetronomeBank::kAccent] = synthesizeMetronomeClick(metronomeKit_, true, rate);
    bank->sounds[MetronomeBank::kBeat] = synthesizeMetronomeClick(metronomeKit_, false, rate);
    // Subdivisão: o click fraco, mais baixo.
    bank->sounds[MetronomeBank::kSub] = bank->sounds[MetronomeBank::kBeat];
    for (float& v : bank->sounds[MetronomeBank::kSub]) v *= 0.5f;
    for (size_t i = 0; i < metronomeVoices_.size(); ++i) {
        bank->sounds[MetronomeBank::kFirstVoice + i] = resampleLinear(metronomeVoices_[i], metronomeVoiceRates_[i], rate);
    }
    mixer_.installMetronomeBank(std::move(bank));
    metronomeBankRate_ = rate;
}

}  // namespace trakvion
