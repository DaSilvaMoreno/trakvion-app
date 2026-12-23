// Versão de PC do AudioEngine: a lógica de controle é a mesma do app Android
// (app/src/main/cpp/AudioEngine.cpp); só a saída troca do Oboe para o miniaudio (WASAPI ou CoreAudio).

#include "AudioEngine.h"

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <thread>

#define MA_NO_DECODING
#define MA_NO_ENCODING
#define MA_NO_GENERATION
#define MA_NO_RESOURCE_MANAGER
#define MA_NO_NODE_GRAPH
#define MA_NO_ENGINE
#define MINIAUDIO_IMPLEMENTATION
#include "third_party/miniaudio/miniaudio.h"

#include "asio/asio_host.h"

#define LOGI(...) (std::fprintf(stderr, "[TrakvionEngine] " __VA_ARGS__), std::fputc('\n', stderr))
#define LOGE(...) LOGI(__VA_ARGS__)

namespace trakvion {

namespace {
// Taxa do stream quando o metrônomo toca sozinho sem música carregada.
constexpr int32_t kFreeMetronomeRate = 48000;

void dataCallback(ma_device* device, void* output, const void* /*input*/, ma_uint32 frames) {
    static_cast<AudioEngine*>(device->pUserData)->render(static_cast<float*>(output), frames);
}

void notificationCallback(const ma_device_notification* notification) {
    if (notification->type != ma_device_notification_type_stopped) return;
    auto* engine = static_cast<AudioEngine*>(notification->pDevice->pUserData);
    if (!engine->stoppingOnPurpose()) engine->onDeviceLost();
}

// Driver ASIO: mesmo render; o pedido de reabrir do driver é tratado como saída perdida.
void asioRender(void* user, float* stereo, int32_t frames) {
    static_cast<AudioEngine*>(user)->render(stereo, static_cast<uint32_t>(frames));
}

void asioReset(void* user) {
    static_cast<AudioEngine*>(user)->onDeviceLost();
}

// Lista as saídas do Windows. Falso se o contexto não abrir.
bool listOutputs(ma_context& context, ma_device_info*& infos, ma_uint32& count) {
    return ma_context_get_devices(&context, &infos, &count, nullptr, nullptr) == MA_SUCCESS;
}

// Id da saída escolhida (1 + índice) para o id do miniaudio; nulo = saída padrão.
bool resolveDevice(int32_t deviceId, ma_context& context, ma_device_id& out) {
    if (deviceId <= 0) return false;
    ma_device_info* infos = nullptr;
    ma_uint32 count = 0;
    if (!listOutputs(context, infos, count) || static_cast<ma_uint32>(deviceId) > count) return false;
    out = infos[deviceId - 1].id;
    return true;
}

// Contexto compartilhado (WASAPI no Windows, CoreAudio no Mac), criado na primeira saída aberta e
// mantido até o fim do processo.
ma_context* sharedContext() {
    static ma_context* context = [] {
        auto* created = new ma_context();
#ifdef __APPLE__
        const ma_backend backends[] = {ma_backend_coreaudio};
#else
        const ma_backend backends[] = {ma_backend_wasapi};
#endif
        if (ma_context_init(backends, 1, nullptr, created) != MA_SUCCESS) {
            delete created;
            return static_cast<ma_context*>(nullptr);
        }
        return created;
    }();
    return context;
}
}  // namespace

std::vector<std::string> desktopOutputNames() {
    std::vector<std::string> names;
    ma_context* context = sharedContext();
    ma_device_info* infos = nullptr;
    ma_uint32 count = 0;
    if (context == nullptr || !listOutputs(*context, infos, count)) return names;
    for (ma_uint32 i = 0; i < count; ++i) names.emplace_back(infos[i].name);
    return names;
}

// Só libera a memória: quem fecha o dispositivo (ma_device_uninit) é closeStreamLocked.
void AudioEngine::DeviceDeleter::operator()(ma_device* device) const {
    delete device;
}

AudioEngine::~AudioEngine() {
    unload();
    std::lock_guard<std::mutex> lock(mutex_);
    closeStreamLocked();
}

void AudioEngine::onDeviceLost() {
    LOGE("Saída de áudio parou sem pedido (aparelho desconectado?)");
    mixer_.pause();
    streamClosedByError_.store(true);
    streamError_.store(kEngineOpenFailed);
}

int32_t AudioEngine::commitSession(std::unique_ptr<StreamingSession> session) {
    std::lock_guard<std::mutex> lock(mutex_);
    mixer_.pause();
    quietStreamLocked();
    closeStreamLocked();
    mixer_.setSession(nullptr);
    loopStart_ = loopEnd_ = -1;
    if (!session) return kEngineNoSession;
    const int32_t status = session->start();
    if (status != kLoadOk) {
        LOGE("Falha ao iniciar a sessão: %d", status);
        return status;
    }
    LOGI("Sessão em streaming: %zu faixas, %d Hz", session->trackCount(), session->sampleRate());
    mixer_.setSession(std::move(session));
    resumeFreeMetronomeLocked();
    return kEngineOk;
}

int32_t AudioEngine::play() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (mixer_.totalFrames() <= 0) return kEngineNoSession;

    if (streamClosedByError_.exchange(false)) {
        closeStreamLocked();
        mixer_.settleSilent();
    }
    if (!hasStream()) {
        int32_t status = openStreamLocked();
        if (status != kEngineOk) {
            LOGE("Abertura da saída falhou (%d); tentando de novo em 300 ms", status);
            std::this_thread::sleep_for(std::chrono::milliseconds(300));
            status = openStreamLocked();
        }
        if (status != kEngineOk) return status;
    }
    if (!streamStarted_ && mixer_.positionFrames() >= mixer_.totalFrames()) {
        mixer_.seek(0);
    }

    mixer_.play();
    if (!streamStarted_) {
        const int32_t status = startStreamLocked();
        if (status != kEngineOk) {
            mixer_.pause();
            mixer_.settleSilent();
            closeStreamLocked();
            return status;
        }
    }
    return kEngineOk;
}

int32_t AudioEngine::pause() {
    std::lock_guard<std::mutex> lock(mutex_);
    mixer_.pause();
    quietStreamLocked();
    resumeFreeMetronomeLocked();
    return kEngineOk;
}

int32_t AudioEngine::stop() {
    std::lock_guard<std::mutex> lock(mutex_);
    mixer_.pause();
    quietStreamLocked();
    mixer_.cancelArmedTransition();
    mixer_.setLoop(-1, -1, false);
    loopStart_ = loopEnd_ = -1;
    mixer_.seek(0);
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
    return kEngineOk;
}

int32_t AudioEngine::armJump(int64_t fromFrame, int64_t toFrame) {
    std::lock_guard<std::mutex> lock(mutex_);
    const int64_t total = mixer_.totalFrames();
    if (total <= 0) return kEngineNoSession;
    const auto transition = mixer_.transition();
    if (transition == MixerCore::Transition::Running || transition == MixerCore::Transition::Finished) return kEngineBusy;
    if (fromFrame <= 0 || fromFrame > total || toFrame < 0 || toFrame >= total) return kEngineInvalidRange;
    loopStart_ = toFrame;
    loopEnd_ = fromFrame;
    mixer_.setJump(fromFrame, toFrame);
    return kEngineOk;
}

void AudioEngine::clearLoop() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (loopStart_ < 0) return;
    mixer_.setLoop(loopStart_, loopEnd_, false);
}

int32_t AudioEngine::prepareNext(std::unique_ptr<StreamingSession> session, int64_t startFrame,
                                 int64_t lengthFrames) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!session || mixer_.totalFrames() <= 0) return kEngineNoSession;
    if (session->sampleRate() != mixer_.sampleRate()) return kEngineFormatMismatch;
    const auto current = mixer_.transition();
    if (current == MixerCore::Transition::Running || current == MixerCore::Transition::Finished) return kEngineBusy;
    mixer_.cancelArmedTransition();
    const int32_t status = session->start();
    if (status != kLoadOk) {
        LOGE("Falha ao preparar a próxima: %d", status);
        return status;
    }
    if (!mixer_.armTransition(session, startFrame, lengthFrames)) return kEngineBusy;
    return kEngineOk;
}

int32_t AudioEngine::setTrim(int64_t startFrame, int64_t endFrame, int64_t fadeInFrames, int64_t fadeOutFrames) {
    std::lock_guard<std::mutex> lock(mutex_);
    const int64_t total = mixer_.totalFrames();
    if (total <= 0) return kEngineNoSession;
    const SongTrim trim = makeTrim(total, startFrame, endFrame, fadeInFrames, fadeOutFrames);
    mixer_.setTrim(trim);
    const int64_t position = mixer_.positionFrames();
    const int64_t end = trim.end >= 0 ? trim.end : total;
    if (position < trim.start || position > end) seekLocked(std::clamp<int64_t>(position, trim.start, end));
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
    mixer_.cancelArmedTransition();
}

bool AudioEngine::retireOutgoing() {
    std::lock_guard<std::mutex> lock(mutex_);
    const bool retired = mixer_.retireOutgoing();
    if (retired) loopStart_ = loopEnd_ = -1;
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
        mixer_.pause();
        waitSilentLocked();
    }
    mixer_.seek(frame);
    if (wasPlaying) mixer_.play();
    return kEngineOk;
}

int32_t AudioEngine::fadeOut(int32_t ms) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (mixer_.totalFrames() <= 0) return kEngineNoSession;
    if (!hasStream() || !streamStarted_ || !mixer_.beginPerformanceFade(ms)) return kEngineNotPlaying;
    return kEngineOk;
}

int32_t AudioEngine::awaitReady(int32_t timeoutMs) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeoutMs);
    while (true) {
        {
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

int64_t AudioEngine::presentedPositionFrames() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!hasStream() || !streamStarted_ || streamClosedByError_.load()) return mixer_.positionFrames();
    // O WASAPI não dá timestamp por aqui: a latência estimada é o buffer do dispositivo.
    return mixer_.presentedPositionFrames(latencyFrames_);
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
    if (!hasStream() || !streamStarted_ || streamClosedByError_.load()) return;
    const auto deadline = std::chrono::steady_clock::now() +
                          std::chrono::milliseconds(mixer_.fadeDurationMs() * 4 + 200);
    while (!mixer_.isSilent() && std::chrono::steady_clock::now() < deadline) {
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
}

void AudioEngine::quietStreamLocked() {
    if (hasStream() && streamStarted_ && !streamClosedByError_.load()) {
        waitSilentLocked();
        // ma_device_stop e asiohost::stop são síncronos: ao retornar, nenhum callback está rodando.
        stoppingOnPurpose_.store(true);
        if (asioOpen_) {
            asiohost::stop();
        } else {
            ma_device_stop(stream_.get());
        }
        stoppingOnPurpose_.store(false);
    }
    streamStarted_ = false;
    mixer_.settleSilent();
}

int32_t AudioEngine::xRunCount() {
    return -1;  // O WASAPI não informa.
}

int32_t AudioEngine::openStreamLocked() {
    const int32_t rate = mixer_.sampleRate() > 0 ? mixer_.sampleRate() : kFreeMetronomeRate;
    if (asiohost::isAsioId(preferredDevice_)) {
        // Driver ASIO na taxa da sessão (convertida no asio_host se o driver não aceitar).
        asiohost::Format format;
        if (asiohost::open(preferredDevice_ - asiohost::kFirstId, rate, true, 0, asioRender, asioReset, this, format)) {
            asioOpen_ = true;
            openedDevice_ = preferredDevice_;
            latencyFrames_ = format.latencyFrames;
            lastLatencyMs_.store(latencyFrames_ * 1000.0 / rate);
            deliveredAtOpen_ = mixer_.deliveredFrames();
            mixer_.setOutputRate(rate);
            if (metronomeBankRate_ != rate) rebuildMetronomeBankLocked(rate);
            LOGI("Saída ASIO aberta: %s, sessão %d Hz, bloco %d", format.name.c_str(), rate, format.bufferFrames);
            return kEngineOk;
        }
        // Driver ausente ou ocupado por outro programa: toca na saída padrão do Windows.
        LOGE("Driver ASIO %d não abriu; usando a saída padrão", preferredDevice_);
    }
    ma_context* context = sharedContext();
    if (context == nullptr) return kEngineOpenFailed;

    ma_device_id deviceId{};
    const bool chosen = resolveDevice(preferredDevice_, *context, deviceId);
    ma_device_config config = ma_device_config_init(ma_device_type_playback);
    config.playback.pDeviceID = chosen ? &deviceId : nullptr;
    config.playback.format = ma_format_f32;
    config.playback.channels = 2;
    // O relógio do mixer conta frames na taxa da sessão: o miniaudio converte para a taxa do aparelho.
    config.sampleRate = static_cast<ma_uint32>(rate);
    config.periodSizeInMilliseconds = 10;
    config.periods = 3;
    config.performanceProfile = ma_performance_profile_low_latency;
    config.dataCallback = dataCallback;
    config.notificationCallback = notificationCallback;
    config.pUserData = this;
    config.wasapi.noAutoConvertSRC = MA_TRUE;  // Conversão de taxa do miniaudio (qualidade estável).

    std::unique_ptr<ma_device, DeviceDeleter> device(new ma_device());
    if (ma_device_init(context, &config, device.get()) != MA_SUCCESS) {
        LOGE("Não foi possível abrir a saída de áudio %d", preferredDevice_);
        return kEngineOpenFailed;
    }
    stream_ = std::move(device);
    openedDevice_ = chosen ? preferredDevice_ : 0;
    const ma_uint32 internalRate = stream_->playback.internalSampleRate;
    const ma_uint32 buffered = stream_->playback.internalPeriodSizeInFrames * stream_->playback.internalPeriods;
    latencyFrames_ = internalRate > 0 ? static_cast<int64_t>(buffered) * rate / internalRate : 0;
    lastLatencyMs_.store(latencyFrames_ * 1000.0 / rate);
    deliveredAtOpen_ = mixer_.deliveredFrames();
    mixer_.setOutputRate(rate);
    if (metronomeBankRate_ != rate) rebuildMetronomeBankLocked(rate);
    LOGI("Saída aberta: %s, sessão %d Hz, aparelho %u Hz, buffer %u frames", stream_->playback.name, rate,
         internalRate, buffered);
    return kEngineOk;
}

int32_t AudioEngine::startStreamLocked() {
    if (asioOpen_) {
        if (!asiohost::start()) {
            LOGE("start do driver ASIO falhou");
            return kEngineStartFailed;
        }
        streamStarted_ = true;
        return kEngineOk;
    }
    if (ma_device_start(stream_.get()) != MA_SUCCESS) {
        LOGE("ma_device_start falhou");
        return kEngineStartFailed;
    }
    streamStarted_ = true;
    return kEngineOk;
}

void AudioEngine::closeStreamLocked() {
    if (!hasStream()) return;
    stoppingOnPurpose_.store(true);
    if (asioOpen_) {
        asiohost::close();
        asioOpen_ = false;
    } else {
        ma_device_uninit(stream_.get());
        stream_.reset();
    }
    stoppingOnPurpose_.store(false);
    streamClosedByError_.store(false);
    streamStarted_ = false;
}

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
    const int32_t wanted = deviceId > 0 ? deviceId : 0;
    if (wanted == preferredDevice_) return kEngineOk;
    preferredDevice_ = wanted;
    if (!hasStream() || streamClosedByError_.load()) return kEngineOk;
    const bool wasPlaying = mixer_.isPlaying();
    const bool wasRunning = streamStarted_;
    mixer_.pause();
    quietStreamLocked();
    closeStreamLocked();
    if (wasPlaying) {
        const int32_t status = openStreamLocked();
        if (status != kEngineOk) return status;
        mixer_.play();
        const int32_t started = startStreamLocked();
        if (started != kEngineOk) {
            mixer_.pause();
            mixer_.settleSilent();
            closeStreamLocked();
            return started;
        }
    } else if (wasRunning) {
        resumeFreeMetronomeLocked();
    }
    return kEngineOk;
}

int32_t AudioEngine::outputDeviceId() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!hasStream() || streamClosedByError_.load()) return 0;
    return openedDevice_;
}

int32_t AudioEngine::probeOutput(int32_t deviceId, int32_t channels, int32_t& openedChannels, int32_t& openedRate) {
    if (asiohost::isAsioId(deviceId)) {
        return asiohost::probe(deviceId - asiohost::kFirstId, openedChannels, openedRate) ? kEngineOk : kEngineOpenFailed;
    }
    ma_context* context = sharedContext();
    if (context == nullptr) return kEngineOpenFailed;
    ma_device_id id{};
    const bool chosen = resolveDevice(deviceId, *context, id);
    ma_device_config config = ma_device_config_init(ma_device_type_playback);
    config.playback.pDeviceID = chosen ? &id : nullptr;
    config.playback.format = ma_format_f32;
    config.playback.channels = static_cast<ma_uint32>(channels);
    config.dataCallback = dataCallback;
    ma_device probe;
    if (ma_device_init(context, &config, &probe) != MA_SUCCESS) return kEngineOpenFailed;
    openedChannels = static_cast<int32_t>(probe.playback.internalChannels);
    openedRate = static_cast<int32_t>(probe.playback.internalSampleRate);
    ma_device_uninit(&probe);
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
    if (!mixer_.isPlaying()) quietStreamLocked();
    return kEngineOk;
}

int32_t AudioEngine::resumeFreeMetronomeLocked() {
    if (!metronomeFree_ || streamStarted_) return kEngineOk;
    if (streamClosedByError_.exchange(false)) {
        closeStreamLocked();
        mixer_.settleSilent();
    }
    if (!hasStream()) {
        const int32_t status = openStreamLocked();
        if (status != kEngineOk) return status;
    } else if (metronomeBankRate_ <= 0) {
        rebuildMetronomeBankLocked(mixer_.sampleRate() > 0 ? mixer_.sampleRate() : kFreeMetronomeRate);
    }
    const int32_t status = startStreamLocked();
    if (status != kEngineOk) closeStreamLocked();
    return status;
}

void AudioEngine::rebuildMetronomeBankLocked(int32_t rate) {
    auto bank = std::make_unique<MetronomeBank>();
    bank->sampleRate = rate;
    bank->sounds[MetronomeBank::kAccent] = synthesizeMetronomeClick(metronomeKit_, true, rate);
    bank->sounds[MetronomeBank::kBeat] = synthesizeMetronomeClick(metronomeKit_, false, rate);
    bank->sounds[MetronomeBank::kSub] = bank->sounds[MetronomeBank::kBeat];
    for (float& v : bank->sounds[MetronomeBank::kSub]) v *= 0.5f;
    for (size_t i = 0; i < metronomeVoices_.size(); ++i) {
        bank->sounds[MetronomeBank::kFirstVoice + i] = resampleLinear(metronomeVoices_[i], metronomeVoiceRates_[i], rate);
    }
    mixer_.installMetronomeBank(std::move(bank));
    metronomeBankRate_ = rate;
}

}  // namespace trakvion
