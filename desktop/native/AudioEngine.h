#pragma once

// Versão Windows do AudioEngine (app/src/main/cpp/AudioEngine.h): mesma interface pública, usada
// pelo mesmo jni_bridge.cpp, com a saída de áudio feita pelo miniaudio (WASAPI) em vez do Oboe.

#include <array>
#include <atomic>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "engine/MixerCore.h"
#include "engine/StreamingSession.h"

struct ma_device;
struct ma_context;

namespace trakvion {

// Códigos de retorno compartilhados com Kotlin (NativeStatus).
enum EngineStatus : int32_t {
    kEngineOk = 0,
    kEngineNoSession = -10,
    kEngineOpenFailed = -11,
    kEngineFormatMismatch = -12,
    kEngineStartFailed = -13,
    kEngineNotPlaying = -14,
    kEngineBusy = -15,
    kEngineInvalidRange = -16,
    kEngineTimeout = -20,
};

// Saída da sessão: um único dispositivo miniaudio estéreo em float cujo callback chama o mixer.
// Métodos de controle são serializados por um mutex; o callback nunca toma esse mutex.
class AudioEngine {
public:
    AudioEngine() = default;
    ~AudioEngine();

    int32_t commitSession(std::unique_ptr<StreamingSession> session);
    int32_t play();
    int32_t pause();
    int32_t stop();

    int32_t setLoop(int64_t startFrame, int64_t endFrame);
    void clearLoop();
    int32_t armJump(int64_t fromFrame, int64_t toFrame);
    bool jumpPending() const { return mixer_.jumpPending(); }
    bool loopEnabled() const { return mixer_.loopEnabled(); }
    bool loopExiting() const { return mixer_.loopExiting(); }
    int32_t loopWraps() const { return mixer_.loopWraps(); }

    int32_t readMeters(float* out, int32_t capacity) { return mixer_.readMeters(out, capacity); }

    int32_t prepareNext(std::unique_ptr<StreamingSession> session, int64_t startFrame, int64_t lengthFrames);
    int32_t setTrim(int64_t startFrame, int64_t endFrame, int64_t fadeInFrames, int64_t fadeOutFrames);
    int32_t setNextTrim(int64_t startFrame, int64_t endFrame, int64_t fadeInFrames, int64_t fadeOutFrames);
    // Saída escolhida: 1 + índice na lista de saídas do Windows (ver desktopOutputNames); 0 = padrão;
    // asiohost::kFirstId + índice = driver ASIO.
    int32_t setOutputDevice(int32_t deviceId);
    int32_t outputDeviceId();
    static int32_t probeOutput(int32_t deviceId, int32_t channels, int32_t& openedChannels, int32_t& openedRate);
    static SongTrim makeTrim(int64_t total, int64_t startFrame, int64_t endFrame, int64_t fadeInFrames,
                             int64_t fadeOutFrames);
    int32_t nextStatus();
    void cancelNext();
    bool retireOutgoing();
    int32_t transitionState() const { return static_cast<int32_t>(mixer_.transition()); }
    int64_t transitionRemainingFrames() const { return mixer_.transitionRemainingFrames(); }
    bool consumeTransitionStarted() { return mixer_.consumeTransitionStarted(); }
    void setNextTrackGain(int32_t index, float gain) { mixer_.setNextTrackGain(index, gain); }
    void setNextTrackPan(int32_t index, float pan) { mixer_.setNextTrackPan(index, pan); }
    int32_t seek(int64_t frame);
    int32_t fadeOut(int32_t ms);
    int32_t awaitReady(int32_t timeoutMs);
    void unload();
    void setFadeDurationMs(int32_t ms);
    void setTrackGain(int32_t index, float gain) { mixer_.setTrackGain(index, gain); }
    void setTrackPan(int32_t index, float pan) { mixer_.setTrackPan(index, pan); }
    void setMasterGain(float gain) { mixer_.setMasterGain(gain); }

    void setVolumeFade(float level, int32_t ms) { mixer_.setVolumeFade(level, ms); }
    float volumeFadeLevel() const { return mixer_.volumeFadeLevel(); }

    void setMetronome(bool enabled, double bpm, int32_t beatsPerBar, int32_t subdivisions, double originMs, int32_t mode,
                      float gain);
    void setMetronomeClickKit(int32_t kit);
    void setMetronomePan(float pan);
    void setTranspose(int32_t semitones) { mixer_.setTranspose(semitones); }
    int32_t setNextTranspose(int32_t semitones);
    void setTrackTransposeFixed(int32_t index, bool fixed) { mixer_.setTrackTransposeFixed(index, fixed); }
    void setNextTrackTransposeFixed(int32_t index, bool fixed) { mixer_.setNextTrackTransposeFixed(index, fixed); }
    void setSplitMode(bool on) { mixer_.setSplitMode(on); }
    void setTrackSplitLeft(int32_t index, bool left) { mixer_.setTrackSplitLeft(index, left); }
    void setNextTrackSplitLeft(int32_t index, bool left) { mixer_.setNextTrackSplitLeft(index, left); }
    void setMetronomeVoice(int32_t number, std::vector<float> samples, int32_t rate);
    int32_t setMetronomeFreeRunning(bool on);

    int64_t positionFrames() const { return mixer_.positionFrames(); }
    int64_t presentedPositionFrames();
    double outputLatencyMs() const { return lastLatencyMs_.load(); }
    bool latencyFromTimestamp() const { return false; }
    int64_t totalFrames() const { return mixer_.totalFrames(); }
    int32_t sampleRate() const { return mixer_.sampleRate(); }
    bool consumeFinished() { return mixer_.consumeFinished(); }
    int64_t fadeRemainingFrames() const { return mixer_.performanceFadeRemainingFrames(); }
    bool consumeFadeCompleted() { return mixer_.consumePerformanceFadeCompleted(); }
    bool isBuffering() const { return mixer_.isBuffering(); }
    int32_t underrunCount() const { return mixer_.underrunCount(); }
    int32_t streamReadError();
    int32_t streamReadErrorTrack();
    int32_t consumeStreamError() { return streamError_.exchange(0); }
    int32_t xRunCount();

    // Chamados pelas callbacks do miniaudio (AudioEngine.cpp).
    void render(float* output, uint32_t frames) { mixer_.render(output, static_cast<int32_t>(frames)); }
    // O dispositivo parou sem pedido (ex.: fone ou placa desconectada).
    void onDeviceLost();
    bool stoppingOnPurpose() const { return stoppingOnPurpose_.load(); }

private:
    int32_t openStreamLocked();
    int32_t startStreamLocked();
    int32_t resumeFreeMetronomeLocked();
    void rebuildMetronomeBankLocked(int32_t rate);
    void closeStreamLocked();
    void quietStreamLocked();
    void waitSilentLocked();
    int32_t seekLocked(int64_t frame);

    std::mutex mutex_;
    struct DeviceDeleter {
        void operator()(ma_device* device) const;
    };
    std::unique_ptr<ma_device, DeviceDeleter> stream_;
    // Saída aberta por um driver ASIO (asio/asio_host) no lugar do miniaudio.
    bool asioOpen_ = false;
    bool hasStream() const { return stream_ != nullptr || asioOpen_; }
    bool streamStarted_ = false;
    // Verdadeiro enquanto o próprio motor para o dispositivo (a parada não é um erro).
    std::atomic<bool> stoppingOnPurpose_{false};
    int64_t deliveredAtOpen_ = 0;
    int32_t openedDevice_ = 0;
    std::atomic<double> lastLatencyMs_{0.0};
    int64_t latencyFrames_ = 0;
    MixerCore mixer_;
    std::atomic<int32_t> streamError_{0};
    std::atomic<bool> streamClosedByError_{false};
    int32_t preferredDevice_ = 0;
    int64_t loopStart_ = -1;
    int64_t loopEnd_ = -1;
    int32_t metronomeKit_ = 0;
    std::array<std::vector<float>, MetronomeBank::kMaxVoices> metronomeVoices_{};
    std::array<int32_t, MetronomeBank::kMaxVoices> metronomeVoiceRates_{};
    int32_t metronomeBankRate_ = 0;
    bool metronomeFree_ = false;
};

// Nomes das saídas de áudio do Windows, na ordem dos ids (id = 1 + índice). Vazio se falhar.
std::vector<std::string> desktopOutputNames();

}  // namespace trakvion
