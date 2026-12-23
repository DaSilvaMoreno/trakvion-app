#include "engine/MixerCore.h"

#include <algorithm>
#include <cmath>
#include <thread>

namespace trakvion {

namespace {
constexpr float kClipThreshold = 0.891251f;  // -1 dBFS
constexpr float kHalfPi = 1.57079632679f;

// Frames que a faixa ainda precisa fornecer a partir de `position` para cobrir `wanted` frames
// (menos quando ela termina antes).
inline int64_t neededFrames(const StreamTrack& track, int64_t position, int64_t wanted) {
    return std::max<int64_t>(0, std::min(wanted, track.frames - position));
}

inline int64_t availableFrames(const StreamTrack& track) {
    return static_cast<int64_t>(track.ring.readable()) / track.channels;
}

// Um passo da rampa de ganho em direção ao alvo, sem passar dele.
inline float stepToward(float current, float target, float step) {
    if (current < target) return std::min(target, current + step);
    if (current > target) return std::max(target, current - step);
    return current;
}

constexpr int32_t state(MixerCore::Transition t) { return static_cast<int32_t>(t); }
}  // namespace

void MixerCore::Deck::resetGains() {
    for (auto& target : trackTarget) target.store(1.0f);
    for (auto& panTarget : trackPanTarget) panTarget.store(0.0f);
    trackGain.fill(1.0f);
    trackPan.fill(0.0f);
    for (auto& p : peak) p.store(0.0f, std::memory_order_relaxed);
}

namespace {
// Guarda o maior valor sem trava: uma leitura que zera ao mesmo tempo só perde um bloco.
void raisePeak(std::atomic<float>& peak, float value) {
    if (value > peak.load(std::memory_order_relaxed)) peak.store(value, std::memory_order_relaxed);
}
}  // namespace

int32_t MixerCore::readMeters(float* out, int32_t capacity) {
    if (capacity <= 0) return 0;
    out[0] = masterPeak_.exchange(0.0f, std::memory_order_relaxed);
    Deck& deck = primaryDeck();
    StreamingSession* session = deck.session.load();
    const int32_t count = session != nullptr ? static_cast<int32_t>(session->trackCount()) : 0;
    const int32_t shown = std::min({count, capacity - 1, static_cast<int32_t>(kMaxMixTracks)});
    for (int32_t i = 0; i < shown; ++i) {
        out[1 + i] = deck.peak[static_cast<size_t>(i)].exchange(0.0f, std::memory_order_relaxed);
    }
    return count;
}

void MixerCore::Deck::snapGains() {
    for (size_t i = 0; i < kMaxMixTracks; ++i) {
        trackGain[i] = trackTarget[i].load(std::memory_order_relaxed);
        trackPan[i] = trackPanTarget[i].load(std::memory_order_relaxed);
    }
}

MixerCore::MixerCore() {
    for (Deck& deck : decks_) deck.resetGains();
}

MixerCore::~MixerCore() {
    setSession(nullptr);
}

void MixerCore::setVolumeFade(float level, int32_t ms) {
    volumeTarget_.store(std::clamp(level, 0.0f, 1.0f), std::memory_order_relaxed);
    volumeFadeMs_.store(ms < 0 ? 0 : ms, std::memory_order_relaxed);
}

void MixerCore::setMasterGain(float gain) {
    masterGain_.store(std::clamp(gain, 0.0f, kMaxGain));
}

void MixerCore::setTrackGain(int32_t index, float gain) {
    if (index < 0 || static_cast<size_t>(index) >= kMaxMixTracks) return;
    primaryDeck().trackTarget[static_cast<size_t>(index)].store(std::clamp(gain, 0.0f, kMaxGain), std::memory_order_relaxed);
}

float MixerCore::trackGainTarget(int32_t index) const {
    if (index < 0 || static_cast<size_t>(index) >= kMaxMixTracks) return 0.0f;
    return primaryDeck().trackTarget[static_cast<size_t>(index)].load(std::memory_order_relaxed);
}

void MixerCore::setNextTrackGain(int32_t index, float gain) {
    if (index < 0 || static_cast<size_t>(index) >= kMaxMixTracks) return;
    if (transition_.load() != state(Transition::Armed)) return;
    Deck& next = decks_[1 - primary_.load(std::memory_order_acquire)];
    next.trackTarget[static_cast<size_t>(index)].store(std::clamp(gain, 0.0f, kMaxGain), std::memory_order_relaxed);
}

void MixerCore::setTrackPan(int32_t index, float pan) {
    if (index < 0 || static_cast<size_t>(index) >= kMaxMixTracks) return;
    primaryDeck().trackPanTarget[static_cast<size_t>(index)].store(std::clamp(pan, -1.0f, 1.0f), std::memory_order_relaxed);
}

float MixerCore::trackPanTarget(int32_t index) const {
    if (index < 0 || static_cast<size_t>(index) >= kMaxMixTracks) return 0.0f;
    return primaryDeck().trackPanTarget[static_cast<size_t>(index)].load(std::memory_order_relaxed);
}

void MixerCore::setNextTrackPan(int32_t index, float pan) {
    if (index < 0 || static_cast<size_t>(index) >= kMaxMixTracks) return;
    if (transition_.load() != state(Transition::Armed)) return;
    Deck& next = decks_[1 - primary_.load(std::memory_order_acquire)];
    next.trackPanTarget[static_cast<size_t>(index)].store(std::clamp(pan, -1.0f, 1.0f), std::memory_order_relaxed);
}

void MixerCore::installMetronomeBank(std::unique_ptr<MetronomeBank> bank) {
    std::unique_ptr<MetronomeBank> previous = metronome_.installBank(std::move(bank));
    // Um render() em andamento pode estar lendo os sons anteriores.
    waitRendersDrained();
}

void MixerCore::waitRendersDrained() {
    while (rendersInFlight_.load() > 0) {
        std::this_thread::yield();
    }
}

void MixerCore::dropOtherDeck() {
    if (transition_.exchange(state(Transition::None)) == state(Transition::None)) return;
    // Depois daqui nenhum render() novo usa o outro deck; espera quem já estava usando. Só então
    // primary_ é estável (o render() troca os papéis apenas ao começar uma transição armada).
    waitRendersDrained();
    Deck& other = decks_[1 - primary_.load(std::memory_order_acquire)];
    delete other.session.exchange(nullptr);
    other.position.store(0);
    transitionRemaining_.store(-1);
    transitionStarted_.store(false);
}

SongTrim MixerCore::Deck::loadTrim() const {
    SongTrim t;
    t.start = trimStart.load(std::memory_order_relaxed);
    t.end = trimEnd.load(std::memory_order_relaxed);
    t.fadeIn = trimFadeIn.load(std::memory_order_relaxed);
    t.fadeOut = trimFadeOut.load(std::memory_order_relaxed);
    return t;
}

void MixerCore::Deck::storeTrim(const SongTrim& trim) {
    trimStart.store(std::max<int64_t>(0, trim.start), std::memory_order_relaxed);
    trimEnd.store(trim.end, std::memory_order_relaxed);
    trimFadeIn.store(std::max<int64_t>(0, trim.fadeIn), std::memory_order_relaxed);
    trimFadeOut.store(std::max<int64_t>(0, trim.fadeOut), std::memory_order_relaxed);
}

int64_t MixerCore::Deck::endFrame(const StreamingSession& session) const {
    const int64_t total = session.totalFrames();
    const int64_t end = trimEnd.load(std::memory_order_relaxed);
    return end >= 0 ? std::min(end, total) : total;
}

float MixerCore::trimGain(const SongTrim& trim, int64_t totalFrames, int64_t frame) {
    const int64_t end = trim.end >= 0 ? std::min(trim.end, totalFrames) : totalFrames;
    float gain = 1.0f;
    if (trim.fadeIn > 0 && frame < trim.start + trim.fadeIn) {
        const float t = std::clamp((static_cast<float>(frame - trim.start) + 0.5f) / static_cast<float>(trim.fadeIn), 0.0f, 1.0f);
        gain *= std::sin(t * kHalfPi);
    }
    if (trim.fadeOut > 0 && frame >= end - trim.fadeOut) {
        // Frames que faltam até o fim, em fração do fade: 1 no começo do fade, 0 no fim.
        const float t = std::clamp((static_cast<float>(end - frame) - 0.5f) / static_cast<float>(trim.fadeOut), 0.0f, 1.0f);
        gain *= std::sin(t * kHalfPi);
    }
    return gain;
}

bool MixerCore::fillTrimEnvelope(const Deck& deck, const StreamingSession& session, int64_t position,
                                 int64_t count, float* out) {
    const SongTrim trim = deck.loadTrim();
    const int64_t end = deck.endFrame(session);
    const bool inFadeIn = trim.fadeIn > 0 && position < trim.start + trim.fadeIn;
    const bool inFadeOut = trim.fadeOut > 0 && position + count > end - trim.fadeOut;
    if (!inFadeIn && !inFadeOut) return false;
    for (int64_t k = 0; k < count; ++k) out[k] = trimGain(trim, session.totalFrames(), position + k);
    return true;
}

void MixerCore::setTrim(const SongTrim& trim) {
    primaryDeck().storeTrim(trim);
}

SongTrim MixerCore::trim() const {
    return primaryDeck().loadTrim();
}

int64_t MixerCore::nextTotalFrames() const {
    if (transition_.load() != state(Transition::Armed)) return 0;
    const StreamingSession* next = decks_[1 - primary_.load(std::memory_order_acquire)].session.load();
    return next != nullptr ? next->totalFrames() : 0;
}

bool MixerCore::setNextTrim(const SongTrim& trim) {
    if (transition_.load() != state(Transition::Armed)) return false;
    Deck& other = decks_[1 - primary_.load(std::memory_order_acquire)];
    StreamingSession* next = other.session.load();
    if (next == nullptr) return false;
    // Para a próxima antes de mexer: sem dados prontos a transição não começa.
    const uint64_t generation = next->beginSeek();
    waitRendersDrained();
    const int64_t start = std::clamp<int64_t>(trim.start, 0, next->totalFrames());
    if (transition_.load() != state(Transition::Armed)) {
        next->commitSeek(generation, other.position.load());  // Já começou: segue de onde estava.
        return false;
    }
    other.storeTrim(trim);
    other.position.store(start);
    next->commitSeek(generation, start);
    return true;
}

void MixerCore::setSplitMode(bool on) {
    splitMode_.store(on, std::memory_order_relaxed);
    for (Deck& deck : decks_) deck.splitMode.store(on, std::memory_order_relaxed);
    metronome_.setForceLeft(on);
}

void MixerCore::setTrackSplitLeft(int32_t index, bool left) {
    if (index < 0 || index >= static_cast<int32_t>(kMaxMixTracks)) return;
    primaryDeck().trackSplitLeft[static_cast<size_t>(index)].store(left, std::memory_order_relaxed);
}

void MixerCore::setNextTrackSplitLeft(int32_t index, bool left) {
    if (index < 0 || index >= static_cast<int32_t>(kMaxMixTracks)) return;
    if (transition_.load() != state(Transition::Armed)) return;
    decks_[1 - primary_.load(std::memory_order_acquire)].trackSplitLeft[static_cast<size_t>(index)].store(
        left, std::memory_order_relaxed);
}

void MixerCore::setTranspose(int32_t semitones) {
    primaryDeck().transposer.setSemitones(semitones);
}

int32_t MixerCore::transpose() const {
    return primaryDeck().transposer.semitones();
}

bool MixerCore::setNextTranspose(int32_t semitones) {
    if (transition_.load() != state(Transition::Armed)) return false;
    decks_[1 - primary_.load(std::memory_order_acquire)].transposer.setSemitones(semitones);
    return true;
}

void MixerCore::setTrackTransposeFixed(int32_t index, bool fixed) {
    if (index < 0 || index >= static_cast<int32_t>(kMaxMixTracks)) return;
    primaryDeck().trackFixed[static_cast<size_t>(index)].store(fixed, std::memory_order_relaxed);
}

void MixerCore::setNextTrackTransposeFixed(int32_t index, bool fixed) {
    if (index < 0 || index >= static_cast<int32_t>(kMaxMixTracks)) return;
    if (transition_.load() != state(Transition::Armed)) return;
    decks_[1 - primary_.load(std::memory_order_acquire)].trackFixed[static_cast<size_t>(index)].store(
        fixed, std::memory_order_relaxed);
}

void MixerCore::enterTranspose(Deck& deck, bool midPlay) {
    deck.wet = true;
    deck.dryFadeLeft = -1;
    deck.tailLeft = -1;
    deck.warmup = 0;
    deck.transposer.reset();
    // Ligado tocando: o metrônomo passa a seguir o som atrasado; os tempos do trecho de atraso já
    // soaram no som direto e não repetem.
    if (midPlay) metronomeHold_ = deck.transposer.latencyFrames();
}

void MixerCore::updateTransposeMode(Deck& deck, int32_t rate, bool silent) {
    const bool desired = deck.transposer.semitones() != 0 && deck.transposer.rate() == rate;
    if (!deck.wet && deck.dryFadeLeft == 0) {
        enterTranspose(deck, true);  // A rampa do som direto acabou no fim do bloco anterior.
        return;
    }
    if (desired && !deck.wet) {
        if (silent) {
            enterTranspose(deck, false);
        } else if (deck.dryFadeLeft < 0) {
            deck.dryFadeLeft = std::max(1, rate * kTransposeSwitchMs / 1000);
        }
    } else if (!desired && deck.wet && silent) {
        // Em 0 e sem som: volta ao som direto (sem atraso).
        deck.wet = false;
        deck.tailLeft = -1;
    }
}

void MixerCore::applyTransposeWarmup(Deck& deck, float* out, int64_t count) {
    // O transposer começa vazio e solta o som de uma vez quando o atraso acaba: até lá fica mudo e
    // depois entra em kTransposeSwitchMs, sem estalo (ao ligar tocando, depois de busca e no começo).
    if (deck.warmup < 0) return;
    const int64_t latency = deck.transposer.latencyFrames();
    const int64_t ramp = std::max(1, deck.transposer.rate() * kTransposeSwitchMs / 1000);
    for (int64_t i = 0; i < count; ++i, ++deck.warmup) {
        if (deck.warmup >= latency + ramp) {
            deck.warmup = -1;
            return;
        }
        const float g = deck.warmup < latency ? 0.0f : static_cast<float>(deck.warmup - latency) / static_cast<float>(ramp);
        out[2 * i] *= g;
        out[2 * i + 1] *= g;
    }
}

void MixerCore::transposeDeckOutput(Deck& deck, float* out, float* fixed, int64_t count, bool allowSwitch) {
    if (deck.wet) {
        deck.transposer.process(out, static_cast<int32_t>(count));
        deck.transposer.delay(fixed, static_cast<int32_t>(count));
        for (int64_t i = 0; i < 2 * count; ++i) out[i] += fixed[i];
        applyTransposeWarmup(deck, out, count);
        return;
    }
    if (!allowSwitch || deck.dryFadeLeft < 0) return;
    // Ligando o transpose tocando: o som direto desce; daí em diante a entrada vai ao transposer
    // (que começa em silêncio e solta o som transposto depois do atraso dele).
    const float ramp = static_cast<float>(std::max(1, deck.transposer.rate() * kTransposeSwitchMs / 1000));
    for (int64_t i = 0; i < count; ++i) {
        if (deck.dryFadeLeft == 0) {
            enterTranspose(deck, true);
            deck.transposer.process(out + 2 * i, static_cast<int32_t>(count - i));
            applyTransposeWarmup(deck, out + 2 * i, count - i);
            return;
        }
        const float g = static_cast<float>(deck.dryFadeLeft) / ramp;
        out[2 * i] *= g;
        out[2 * i + 1] *= g;
        --deck.dryFadeLeft;
    }
}

void MixerCore::setSession(std::unique_ptr<StreamingSession> session) {
    dropOtherDeck();
    playing_.store(false);
    finished_.store(false);
    pendingSeek_.store(0);

    const int64_t total = session ? session->totalFrames() : 0;
    const int32_t rate = session ? session->sampleRate() : 0;
    Deck& deck = primaryDeck();
    StreamingSession* previous = deck.session.exchange(session.release());

    // Um render() que começou antes da troca pode ainda estar lendo `previous`.
    // Quem começar depois da troca já enxerga a sessão nova.
    waitRendersDrained();
    delete previous;  // Encerra a thread de preparação dela e fecha os arquivos.
    // Sessão nova começa sem mixagem nem trecho; quem controla aplica os da música antes do play.
    for (auto& target : deck.trackTarget) target.store(1.0f);
    for (auto& panTarget : deck.trackPanTarget) panTarget.store(0.0f);
    deck.storeTrim(SongTrim{});
    // Sem transpose até quem controla pedir; o transposer fica pronto na taxa da música.
    for (auto& fixed : deck.trackFixed) fixed.store(false, std::memory_order_relaxed);
    for (auto& left : deck.trackSplitLeft) left.store(false, std::memory_order_relaxed);
    deck.transposer.setSemitones(0);
    if (rate > 0) deck.transposer.configure(rate);
    deck.transposeReset.store(true, std::memory_order_release);

    fadeGain_.store(0.0f);
    cancelPerformanceFade();
    stalled_.store(false);
    underruns_.store(0);
    totalFrames_.store(total);
    sampleRate_.store(rate);
}

bool MixerCore::armTransition(std::unique_ptr<StreamingSession>& next, int64_t startFrame, int64_t lengthFrames) {
    if (!next || transition_.load() != state(Transition::None)) return false;
    const StreamingSession* current = primaryDeck().session.load();
    if (current == nullptr || next->sampleRate() != current->sampleRate()) return false;
    // Sem transição o render() não toca no outro deck: pode ser preparado aqui.
    Deck& other = decks_[1 - primary_.load(std::memory_order_acquire)];
    for (auto& target : other.trackTarget) target.store(1.0f);
    for (auto& panTarget : other.trackPanTarget) panTarget.store(0.0f);
    other.storeTrim(SongTrim{});
    for (auto& fixed : other.trackFixed) fixed.store(false, std::memory_order_relaxed);
    for (auto& left : other.trackSplitLeft) left.store(false, std::memory_order_relaxed);
    other.transposer.setSemitones(0);
    other.transposer.configure(next->sampleRate());
    other.transposeReset.store(true, std::memory_order_release);
    other.position.store(0);
    transitionStart_.store(std::clamp<int64_t>(startFrame, 0, current->totalFrames()));
    transitionLength_.store(std::max<int64_t>(0, lengthFrames));
    transitionRemaining_.store(-1);
    transitionStarted_.store(false);
    other.session.store(next.release());
    transition_.store(state(Transition::Armed), std::memory_order_release);  // Por último: publica.
    return true;
}

bool MixerCore::cancelArmedTransition() {
    int32_t expected = state(Transition::Armed);
    if (!transition_.compare_exchange_strong(expected, state(Transition::None))) return false;
    waitRendersDrained();
    Deck& other = decks_[1 - primary_.load(std::memory_order_acquire)];
    delete other.session.exchange(nullptr);
    return true;
}

bool MixerCore::retireOutgoing() {
    int32_t current = transition_.load();
    if (current != state(Transition::Running) && current != state(Transition::Finished)) return false;
    if (!transition_.compare_exchange_strong(current, state(Transition::None))) return false;
    waitRendersDrained();
    Deck& other = decks_[1 - primary_.load(std::memory_order_acquire)];
    delete other.session.exchange(nullptr);  // Encerra a preparação dela e fecha os arquivos.
    other.position.store(0);
    transitionRemaining_.store(-1);
    return true;
}

int64_t MixerCore::outgoingPositionFrames() const {
    const int32_t current = transition_.load();
    if (current != state(Transition::Running) && current != state(Transition::Finished)) return -1;
    return decks_[1 - primary_.load(std::memory_order_acquire)].position.load();
}

bool MixerCore::nextDataReady() const {
    if (transition_.load() != state(Transition::Armed)) return false;
    const StreamingSession* next = decks_[1 - primary_.load(std::memory_order_acquire)].session.load();
    return next != nullptr && next->dataReady();
}

int32_t MixerCore::nextStreamError() const {
    if (transition_.load() != state(Transition::Armed)) return 0;
    const StreamingSession* next = decks_[1 - primary_.load(std::memory_order_acquire)].session.load();
    return next != nullptr ? next->error() : 0;
}

void MixerCore::play() {
    finished_.store(false);
    // Volta depois de pausa, stop ou fim de um fade de performance: volume cheio. Se já está
    // tocando, um fade de performance em andamento continua.
    if (!playing_.load()) cancelPerformanceFade();
    playing_.store(true);
}

bool MixerCore::beginPerformanceFade(int32_t ms) {
    const StreamingSession* session = primaryDeck().session.load();
    if (session == nullptr || !playing_.load() || ms <= 0) return false;
    const int64_t frames = std::max<int64_t>(1, static_cast<int64_t>(session->sampleRate()) * ms / 1000);
    perfCompleted_.store(false);
    perfRequestFrames_.store(frames, std::memory_order_relaxed);
    perfGeneration_.fetch_add(1, std::memory_order_release);
    perfRemaining_.store(frames);
    return true;
}

void MixerCore::cancelPerformanceFade() {
    perfRequestFrames_.store(0, std::memory_order_relaxed);
    perfGeneration_.fetch_add(1, std::memory_order_release);
    perfRemaining_.store(-1);
    perfCompleted_.store(false);
}

void MixerCore::pause() {
    playing_.store(false);
}

void MixerCore::seek(int64_t frame) {
    // Busca durante a transição: a música que sai é encerrada e a busca vale para a principal.
    retireOutgoing();
    StreamingSession* session = primaryDeck().session.load();
    if (session == nullptr) return;
    // Só dentro do trecho tocado: antes do começo vai para o começo; depois do fim, para o fim.
    const Deck& deck = primaryDeck();
    const int64_t end = deck.endFrame(*session);
    const int64_t target = std::clamp<int64_t>(frame, std::min(deck.trimStart.load(), end), end);

    const uint64_t generation = session->beginSeek();  // render() deixa de ler as filas.
    waitRendersDrained();                              // Quem estava lendo terminou.
    session->commitSeek(generation, target);           // A preparação esvazia e reposiciona.
    pendingSeek_.store(target);
    stalled_.store(false);
    finished_.store(false);
    fadeGain_.store(0.0f);
    cancelPerformanceFade();
}

void MixerCore::settleSilent() {
    if (playing_.load()) return;
    fadeGain_.store(0.0f);
}

int64_t MixerCore::presentedPositionFrames(int64_t latencyFrames) const {
    const int64_t pending = pendingSeek_.load();
    if (pending >= 0) return pending;  // Busca ainda não aplicada: mostra o alvo.
    const int64_t logical = primaryDeck().position.load();
    // Com transpose, o som sai mais tarde (o atraso do transposer soma ao da saída).
    const int64_t audible = clock_.deliveredFrames() - std::max<int64_t>(0, latencyFrames) -
                            wetLatency_.load(std::memory_order_relaxed);
    const uint32_t epoch = epoch_.load(std::memory_order_acquire);
    const int64_t presented = clock_.sessionPositionAt(audible, epoch, epochStart_.load());
    // Nunca à frente do que o mixer já processou.
    return std::clamp<int64_t>(presented, 0, logical);
}

int64_t MixerCore::positionFrames() const {
    const int64_t seek = pendingSeek_.load();
    return seek >= 0 ? seek : primaryDeck().position.load();
}

bool MixerCore::dataReady() const {
    const StreamingSession* session = primaryDeck().session.load();
    return session != nullptr && session->dataReady();
}

int32_t MixerCore::streamError() const {
    const StreamingSession* session = primaryDeck().session.load();
    if (session != nullptr && session->error() != 0) return session->error();
    // Erro na música que está saindo também interrompe (mesmo tratamento de hoje).
    const int32_t current = transition_.load();
    if (current == state(Transition::Running)) {
        const StreamingSession* outgoing = decks_[1 - primary_.load(std::memory_order_acquire)].session.load();
        if (outgoing != nullptr) return outgoing->error();
    }
    return 0;
}

int32_t MixerCore::streamErrorTrack() const {
    const StreamingSession* session = primaryDeck().session.load();
    if (session != nullptr && session->error() != 0) return session->errorTrack();
    return -1;  // Sem erro, ou erro na música que sai (a faixa não é da música atual).
}

float MixerCore::softClip(float x) {
    const float magnitude = std::fabs(x);
    if (magnitude <= kClipThreshold) return x;
    const float headroom = 1.0f - kClipThreshold;
    const float shaped = kClipThreshold + headroom * std::tanh((magnitude - kClipThreshold) / headroom);
    return std::copysign(shaped, x);
}

bool MixerCore::hasResumeReserve(StreamingSession& session, int64_t position) {
    const int64_t resume = static_cast<int64_t>(session.sampleRate()) * session.config().resumeAfterUnderrunMs / 1000;
    for (size_t i = 0; i < session.trackCount(); ++i) {
        const StreamTrack& track = session.track(i);
        const int64_t capacity = static_cast<int64_t>(track.ring.capacity()) / track.channels;
        if (availableFrames(track) < neededFrames(track, position, std::min(resume, capacity))) return false;
    }
    return true;
}

int64_t MixerCore::usableFrames(StreamingSession& session, int64_t position, int64_t frames,
                                int64_t reserveFrames, bool& starving) {
    int64_t usable = frames;
    for (size_t i = 0; i < session.trackCount(); ++i) {
        const StreamTrack& track = session.track(i);
        if (track.frames <= position) continue;  // Já terminou: silêncio, não precisa de dados.
        const int64_t have = availableFrames(track);
        // Uma faixa só limita o bloco se tiver menos do que ainda precisa tocar nele.
        if (have < neededFrames(track, position, frames)) usable = std::min(usable, have);
        if (have < neededFrames(track, position, frames + reserveFrames)) starving = true;
    }
    return usable;
}

void MixerCore::mixTracks(Deck& deck, StreamingSession& session, int64_t position, int64_t count,
                          float* out, float gainStep, float* peaks, const float* envelope, float* fixedOut) {
    // Cada faixa entra com o seu ganho; a mesma posição para todas, então o volume nunca mexe na
    // sincronia.
    for (size_t i = 0; i < session.trackCount(); ++i) {
        StreamTrack& track = session.track(i);
        const int64_t frames = std::min(count, std::max<int64_t>(0, track.frames - position));
        if (frames <= 0) continue;
        const float* a;
        const float* b;
        size_t countA, countB;
        track.ring.peek(static_cast<size_t>(frames) * track.channels, a, countA, b, countB);
        const size_t slot = i < kMaxMixTracks ? i : kMaxMixTracks - 1;
        const float target = deck.trackTarget[slot].load(std::memory_order_relaxed);
        const float targetPan = deck.trackPanTarget[slot].load(std::memory_order_relaxed);
        float g = deck.trackGain[slot];
        float p = deck.trackPan[slot];
        const size_t channels = static_cast<size_t>(track.channels);
        // Faixa "Não transpor" com o transpose ligado: vai para o caminho só atrasado.
        float* dest = fixedOut != nullptr && deck.trackFixed[slot].load(std::memory_order_relaxed) ? fixedOut : out;
        // Modo dividido: a faixa vira mono num lado só (L = banda, R = mesa), sem pan.
        const bool split = deck.splitMode.load(std::memory_order_relaxed);
        const size_t side = deck.trackSplitLeft[slot].load(std::memory_order_relaxed) ? 0 : 1;
        const float* segments[2] = {a, b};
        const size_t segmentFrames[2] = {countA / channels, countB / channels};
        size_t frame = 0;
        float peak = 0.0f;
        for (int s = 0; s < 2; ++s) {
            const float* src = segments[s];
            for (size_t k = 0; k < segmentFrames[s]; ++k, ++frame) {
                if (g != target) g = stepToward(g, target, gainStep);
                if (p != targetPan) p = stepToward(p, targetPan, gainStep);
                const float panL = (p <= 0.0f) ? 1.0f : (1.0f - p);
                const float panR = (p >= 0.0f) ? 1.0f : (1.0f + p);
                const float e = envelope != nullptr ? g * envelope[frame] : g;
                if (split) {
                    const float mono = (channels == 1 ? src[k] : 0.5f * (src[2 * k] + src[2 * k + 1])) * e;
                    dest[2 * frame + side] += mono;
                    if (peaks != nullptr) peak = std::max(peak, std::fabs(mono));
                } else if (channels == 1) {
                    const float v = src[k] * e;
                    dest[2 * frame] += v * panL;
                    dest[2 * frame + 1] += v * panR;
                    if (peaks != nullptr) peak = std::max(peak, std::fabs(v));
                } else {
                    const float l = src[2 * k] * e * panL;
                    const float r = src[2 * k + 1] * e * panR;
                    dest[2 * frame] += l;
                    dest[2 * frame + 1] += r;
                    if (peaks != nullptr) peak = std::max(peak, std::max(std::fabs(l), std::fabs(r)));
                }
            }
        }
        deck.trackGain[slot] = g;
        deck.trackPan[slot] = p;
        if (peaks != nullptr) peaks[slot] = std::max(peaks[slot], peak);
    }
}

void MixerCore::consumeTracks(StreamingSession& session, int64_t position, int64_t count) {
    for (size_t i = 0; i < session.trackCount(); ++i) {
        StreamTrack& track = session.track(i);
        const int64_t frames = std::min(count, std::max<int64_t>(0, track.frames - position));
        if (frames > 0) track.ring.consume(static_cast<size_t>(frames) * track.channels);
    }
}

void MixerCore::render(float* out, int32_t numFrames) {
    rendersInFlight_.fetch_add(1);
    // Trechos de até kMaxBlockFrames; um ponto do loop (junção, fim do trecho) também divide.
    int32_t done = 0;
    while (done < numFrames) {
        done += renderBlock(out + 2 * static_cast<size_t>(done), std::min(kMaxBlockFrames, numFrames - done));
    }
    rendersInFlight_.fetch_sub(1);
}

void MixerCore::setLoop(int64_t start, int64_t end, bool enabled) {
    StreamingSession* session = primaryDeck().session.load();
    if (session != nullptr) session->setLoop(start, end, enabled);
}

void MixerCore::setJump(int64_t from, int64_t to) {
    StreamingSession* session = primaryDeck().session.load();
    if (session != nullptr) session->setJump(from, to);
}

bool MixerCore::jumpPending() const {
    const Deck& deck = primaryDeck();
    const StreamingSession* session = deck.session.load();
    if (session == nullptr) return false;
    if (session->loopMode() == StreamingSession::kLoopJump) return true;
    const LoopPass& pass = session->loopPass(deck.sharedLap.load(std::memory_order_relaxed));
    return pass.decision.load(std::memory_order_acquire) == LoopPass::kWrap && pass.jump.load(std::memory_order_relaxed);
}

bool MixerCore::loopEnabled() const {
    const StreamingSession* session = primaryDeck().session.load();
    return session != nullptr && session->loopMode() == StreamingSession::kLoopRepeat;
}

bool MixerCore::loopExiting() const {
    const Deck& deck = primaryDeck();
    const StreamingSession* session = deck.session.load();
    if (session == nullptr || session->loopEnabled()) return false;
    const LoopPass& pass = session->loopPass(deck.sharedLap.load(std::memory_order_relaxed));
    return pass.decision.load(std::memory_order_acquire) == LoopPass::kWrap && !pass.jump.load(std::memory_order_relaxed);
}

bool MixerCore::mixLoopJunction(Deck& deck, StreamingSession& session, const LoopPass& pass,
                                int64_t position, int64_t count, float* out, float* fixedOut) {
    const int64_t end = pass.end.load(std::memory_order_relaxed);
    const int64_t junctionStart = end - pass.preRoll.load(std::memory_order_relaxed);
    // Primeiro confere tudo (nada é misturado pela metade).
    for (size_t i = 0; i < session.trackCount(); ++i) {
        const StreamTrack& track = session.track(i);
        const int32_t preRoll = session.loopPreRollFrames(pass, i);
        if (preRoll <= 0) continue;
        const int64_t skip = pass.skip[std::min(i, LoopPass::kMaxTracks - 1)].load(std::memory_order_acquire);
        if (skip < 0) return false;
        const int64_t linear = std::max<int64_t>(0, std::min(end, track.frames) - position);
        if (availableFrames(track) < linear + skip + preRoll) return false;
    }
    for (size_t i = 0; i < session.trackCount(); ++i) {
        StreamTrack& track = session.track(i);
        const int32_t preRoll = session.loopPreRollFrames(pass, i);
        if (preRoll <= 0) continue;
        const int64_t skip = pass.skip[std::min(i, LoopPass::kMaxTracks - 1)].load(std::memory_order_relaxed);
        const int64_t linear = std::max<int64_t>(0, std::min(end, track.frames) - position);
        // A junção do frame `position` é a amostra (position - junctionStart) depois do fim + pulo.
        const int64_t first = linear + skip + (position - junctionStart);
        const size_t channels = static_cast<size_t>(track.channels);
        const float* a;
        const float* b;
        size_t countA, countB;
        track.ring.peek(static_cast<size_t>(first + count) * channels, a, countA, b, countB);
        const size_t slot = i < kMaxMixTracks ? i : kMaxMixTracks - 1;
        const float g = deck.trackGain[slot];
        float* dest = fixedOut != nullptr && deck.trackFixed[slot].load(std::memory_order_relaxed) ? fixedOut : out;
        const bool split = deck.splitMode.load(std::memory_order_relaxed);
        const size_t side = deck.trackSplitLeft[slot].load(std::memory_order_relaxed) ? 0 : 1;
        for (int64_t k = 0; k < count; ++k) {
            const size_t sample = static_cast<size_t>(first + k) * channels;
            const float* src = sample < countA ? a + sample : b + (sample - countA);
            if (split) {
                dest[2 * k + side] += (channels == 1 ? src[0] : 0.5f * (src[0] + src[1])) * g;
            } else if (channels == 1) {
                const float v = src[0] * g;
                dest[2 * k] += v;
                dest[2 * k + 1] += v;
            } else {
                dest[2 * k] += src[0] * g;
                dest[2 * k + 1] += src[1] * g;
            }
        }
    }
    return true;
}

bool MixerCore::tryLoopWrap(Deck& deck, StreamingSession& session, int64_t& position) {
    const LoopPass& pass = session.loopPass(deck.lap);
    for (size_t i = 0; i < session.trackCount(); ++i) {
        const int64_t skip = pass.skip[std::min(i, LoopPass::kMaxTracks - 1)].load(std::memory_order_acquire);
        if (skip < 0 || availableFrames(session.track(i)) < skip + session.loopPreRollFrames(pass, i)) return false;
    }
    for (size_t i = 0; i < session.trackCount(); ++i) {
        StreamTrack& track = session.track(i);
        const int64_t drop = pass.skip[std::min(i, LoopPass::kMaxTracks - 1)].load(std::memory_order_relaxed) +
                             session.loopPreRollFrames(pass, i);
        if (drop > 0) track.ring.consume(static_cast<size_t>(drop) * track.channels);
    }
    position = pass.start.load(std::memory_order_relaxed);
    ++deck.lap;
    // Nova época: o relógio de apresentação não traduz frames de antes da volta para depois dela.
    epochStart_.store(position, std::memory_order_relaxed);
    epoch_.fetch_add(1, std::memory_order_release);
    loopWraps_.fetch_add(1, std::memory_order_relaxed);
    return true;
}

int32_t MixerCore::renderBlock(float* out, int32_t numFrames) {
    std::fill(out, out + static_cast<size_t>(numFrames) * 2, 0.0f);

    int32_t primary = primary_.load(std::memory_order_acquire);
    Deck* deck = &decks_[static_cast<size_t>(primary)];
    StreamingSession* session = deck->session.load();
    const int64_t seek = pendingSeek_.exchange(-1);
    int64_t position = seek >= 0 ? seek : deck->position.load(std::memory_order_relaxed);
    if (seek >= 0) {
        // Nova época: frames entregues antes daqui nunca são traduzidos para a nova posição.
        epochStart_.store(seek, std::memory_order_relaxed);
        epoch_.fetch_add(1, std::memory_order_release);
        deck->lap = 0;  // A busca recomeça as passagens do loop (a preparação também).
    }
    const bool wantSound = playing_.load();
    float fade = session != nullptr ? fadeGain_.load(std::memory_order_relaxed) : 0.0f;
    bool waiting = false;
    // Transpose: música nova ou busca esquecem o que estava no transposer.
    if (deck->transposeReset.exchange(false, std::memory_order_acq_rel) || seek >= 0) {
        deck->transposer.reset();
        deck->wet = false;
        deck->dryFadeLeft = -1;
        deck->tailLeft = -1;
        metronomeHold_ = 0;
    }

    // Começo da transição: a principal (tocando) chegou ao frame de entrada da próxima armada.
    int32_t transition = transition_.load(std::memory_order_acquire);
    if (transition == state(Transition::Armed) && wantSound && session != nullptr) {
        Deck* next = &decks_[static_cast<size_t>(1 - primary)];
        StreamingSession* nextSession = next->session.load();
        const bool reached = position >= transitionStart_.load(std::memory_order_relaxed) ||
                             position >= deck->endFrame(*session);
        // Loop ligado (ou volta já decidida): a transição espera; a música não chega ao fim.
        const bool looping = session->loopEnabled() ||
                             session->loopPass(deck->lap).decision.load(std::memory_order_acquire) == LoopPass::kWrap;
        int32_t expected = state(Transition::Armed);
        if (reached && !looping && nextSession != nullptr && nextSession->dataReady() &&
            transition_.compare_exchange_strong(expected, state(Transition::Running))) {
            transitionTotal_ = std::max<int64_t>(
                0, std::min(transitionLength_.load(std::memory_order_relaxed), deck->endFrame(*session) - position));
            transitionDone_ = 0;
            deck->position.store(position);  // A anterior continua daqui, como música que sai.
            session->setLoop(-1, -1, false);  // A que sai não volta mais (a preparação dela não espera).
            next->lap = 0;
            // A próxima vira a principal: posição, duração e relógio exibidos passam a ser dela.
            primary = 1 - primary;
            primary_.store(primary, std::memory_order_release);
            deck = next;
            session = nextSession;
            position = deck->position.load(std::memory_order_relaxed);
            deck->snapGains();
            epochStart_.store(position, std::memory_order_relaxed);
            epoch_.fetch_add(1, std::memory_order_release);
            totalFrames_.store(session->totalFrames());
            finished_.store(false);
            transitionStarted_.store(true);
            transition = state(Transition::Running);
        }
    }
    if (session != nullptr) {
        if (deck->transposeReset.exchange(false, std::memory_order_acq_rel)) {
            deck->transposer.reset();
            deck->wet = false;
            deck->dryFadeLeft = -1;
            deck->tailLeft = -1;
        }
        updateTransposeMode(*deck, session->sampleRate(), fade <= 0.0f);
    }
    // Música que sai: só enquanto a transição anda.
    Deck* outgoing = nullptr;
    StreamingSession* outgoingSession = nullptr;
    int64_t outgoingPosition = 0;
    int64_t outgoingLeft = 0;  // Frames da transição que faltam (a anterior ainda soa neles).
    if (transition == state(Transition::Running)) {
        outgoing = &decks_[static_cast<size_t>(1 - primary)];
        outgoingSession = outgoing->session.load();
        if (outgoingSession != nullptr) {
            outgoingPosition = outgoing->position.load(std::memory_order_relaxed);
            outgoingLeft = std::max<int64_t>(0, transitionTotal_ - transitionDone_);
        } else {
            outgoing = nullptr;
        }
    }

    // Loop de seção (só sem transição em andamento): no fim do trecho faz a volta (ou segue, conforme
    // a decisão da passagem); antes dele, o trecho de saída para na junção e no fim.
    int32_t span = numFrames;
    const LoopPass* junctionPass = nullptr;
    bool loopHold = false;  // No fim de um trecho sem decisão ou com a volta ainda sem dados: espera.
    if (session != nullptr && outgoing == nullptr) {
        for (int attempt = 0; attempt < 3; ++attempt) {
            const LoopPass& pass = session->loopPass(deck->lap);
            const int32_t decision = pass.decision.load(std::memory_order_acquire);
            const int64_t end = decision != LoopPass::kUndecided ? pass.end.load(std::memory_order_relaxed)
                                : session->loopEnabled() ? session->loopEnd()
                                                         : -1;
            if (end < 0 || position > end) break;
            if (position == end) {
                if (decision == LoopPass::kWrap) {
                    if (tryLoopWrap(*deck, *session, position)) continue;
                    loopHold = true;
                } else if (decision == LoopPass::kContinue) {
                    ++deck->lap;
                    continue;
                } else {
                    loopHold = true;  // Loop ligado em cima da hora: a decisão chega em instantes.
                }
                break;
            }
            const int64_t junctionStart =
                decision == LoopPass::kWrap ? end - pass.preRoll.load(std::memory_order_relaxed) : end;
            if (position < junctionStart) {
                span = static_cast<int32_t>(std::min<int64_t>(span, junctionStart - position));
            } else {
                span = static_cast<int32_t>(std::min<int64_t>(span, end - position));
                junctionPass = &pass;
            }
            break;
        }
    }

    const int64_t blockStart = position;
    // Pedido novo (ou cancelamento) de fade de performance: recomeça a rampa.
    const uint32_t perfGeneration = perfGeneration_.load(std::memory_order_acquire);
    if (perfGeneration != perfSeenGeneration_) {
        perfSeenGeneration_ = perfGeneration;
        perfTotal_ = perfRequestFrames_.load(std::memory_order_relaxed);
        perfDone_ = 0;
    }
    bool perfFinished = false;
    // Som zerado: os ganhos do mixer saltam direto para o alvo (nada soando, nada a suavizar). Assim a
    // mixagem aplicada antes do play já vale no primeiro frame, sem rampa audível.
    if (fade <= 0.0f) {
        deck->snapGains();
        if (outgoing != nullptr) outgoing->snapGains();
        masterCurrent_ = masterGain_.load(std::memory_order_relaxed);
        volumeCurrent_ = volumeTarget_.load(std::memory_order_relaxed);  // Sem som, o fade de volume vale na hora.
    }

    const bool outgoingReady = outgoingSession == nullptr || outgoingSession->dataReady();
    if (session != nullptr && (!session->dataReady() || !outgoingReady || loopHold)) {
        // Preparando após carga ou busca (ou erro de leitura, ou volta do loop ainda sem dados):
        // nada é lido das filas.
        waiting = true;
        fade = 0.0f;
    } else if (session != nullptr) {
        const int32_t fadeMs = fadeMs_.load(std::memory_order_relaxed);
        const int64_t fadeFrames = std::max<int64_t>(1, static_cast<int64_t>(session->sampleRate()) * fadeMs / 1000);
        // A música termina no fim do trecho tocado (Etapa 4.13).
        const int64_t remaining = deck->endFrame(*session) - position;
        const int64_t frames = std::max<int64_t>(0, std::min<int64_t>(span, remaining));
        const bool crossfading = outgoing != nullptr && outgoingLeft > 0;

        // Saída de um underrun: só quando todas as faixas ativas (das duas músicas) têm a reserva.
        bool stalled = stalled_.load(std::memory_order_relaxed);
        if (stalled && wantSound && hasResumeReserve(*session, position) &&
            (!crossfading || hasResumeReserve(*outgoingSession, outgoingPosition))) {
            stalled = false;
        }
        bool sound = wantSound && !stalled;

        if (fadeMs == 0) fade = sound ? 1.0f : 0.0f;
        // Começo da sessão: nada soando antes, então não há clique a evitar com fade-in.
        if (sound && fade <= 0.0f && (position == 0 || position == deck->trimStart.load(std::memory_order_relaxed))) {
            fade = 1.0f;  // Também no começo do trecho: o fade in do trecho (se houver) suaviza.
        }
        // Fim da música com transpose: o que ficou dentro do transposer ainda sai antes de terminar.
        const bool draining = frames == 0 && sound && deck->wet && deck->tailLeft > 0;
        if (draining) {
            const int32_t n = static_cast<int32_t>(std::min<int64_t>(span, deck->tailLeft));
            std::fill(out, out + 2 * static_cast<size_t>(n), 0.0f);
            std::fill(fixedMix_.begin(), fixedMix_.begin() + 2 * n, 0.0f);
            transposeDeckOutput(*deck, out, fixedMix_.data(), n, false);
            const float volume = volumeCurrent_;
            const float gain = masterCurrent_ * fade * volume * volume;
            float outPeak = 0.0f;
            for (int32_t i = 0; i < 2 * n; ++i) {
                out[i] = softClip(out[i] * gain);
                outPeak = std::max(outPeak, std::fabs(out[i]));
            }
            raisePeak(masterPeak_, outPeak);
            deck->tailLeft -= n;
            if (deck->tailLeft <= 0) {
                deck->tailLeft = -1;
                playing_.store(false);
                finished_.store(true);
                fade = 0.0f;
            }
        } else if (frames == 0) {
            fade = 0.0f;
        }

        if ((sound || fade > 0.0f) && frames > 0) {
            // Quanto todas as faixas podem fornecer agora, e se há folga para o bloco + a rampa. Na
            // transição, as duas músicas andam juntas: falta numa congela as duas.
            const int64_t reserve = sound ? fadeFrames : 0;
            bool starving = false;
            int64_t usable = usableFrames(*session, position, frames, reserve, starving);
            const int64_t outgoingWanted = crossfading ? std::min(frames, outgoingLeft) : 0;
            if (crossfading) {
                const int64_t outgoingUsable =
                    usableFrames(*outgoingSession, outgoingPosition, outgoingWanted, reserve, starving);
                if (outgoingUsable < outgoingWanted) usable = std::min(usable, outgoingUsable);
            }
            // Junção do loop: o áudio de antes do início do trecho, já na fila depois do fim.
            bool junctionMixed = false;
            if (junctionPass != nullptr) {
                std::fill(outgoingMix_.begin(), outgoingMix_.begin() + 2 * usable, 0.0f);
                std::fill(junctionFixed_.begin(), junctionFixed_.begin() + 2 * usable, 0.0f);
                junctionMixed = mixLoopJunction(*deck, *session, *junctionPass, position, usable, outgoingMix_.data(),
                                                deck->wet ? junctionFixed_.data() : nullptr);
                if (!junctionMixed) starving = true;  // Dados da volta atrasados: congela como num underrun.
            }
            const int64_t junctionStart =
                junctionPass != nullptr ? junctionPass->end.load(std::memory_order_relaxed) -
                                              junctionPass->preRoll.load(std::memory_order_relaxed)
                                        : 0;
            const float junctionStep =
                junctionPass != nullptr ? 1.0f / static_cast<float>(std::max(1, junctionPass->preRoll.load(std::memory_order_relaxed)))
                                        : 0.0f;
            if (starving && sound) {
                // Underrun: desce o volume com os dados que existem e congela todas as faixas juntas.
                sound = false;
                stalled = true;
                underruns_.fetch_add(1, std::memory_order_relaxed);
            }

            // Rampa do mixer: uma unidade de ganho a cada kGainRampMs (ganho por faixa e Master).
            const float gainStep = 1000.0f / (static_cast<float>(session->sampleRate()) * kGainRampMs);

            // Mistura sem consumir: só o que realmente tocar sai das filas.
            const size_t meterCount = std::min(session->trackCount(), kMaxMixTracks);
            std::fill(blockPeaks_.begin(), blockPeaks_.begin() + meterCount, 0.0f);
            // Fades do trecho de cada música (a que sai também termina com o fade out dela).
            const bool deckEnvelope = fillTrimEnvelope(*deck, *session, position, usable, envelope_.data());
            // Com o transpose, as faixas "Não transpor" vão para um caminho só atrasado.
            float* fixed = deck->wet ? fixedMix_.data() : nullptr;
            if (fixed != nullptr) std::fill(fixedMix_.begin(), fixedMix_.begin() + 2 * usable, 0.0f);
            mixTracks(*deck, *session, position, usable, out, gainStep, blockPeaks_.data(),
                      deckEnvelope ? envelope_.data() : nullptr, fixed);
            if (junctionMixed) {
                // Junção do loop antes do transposer (o tom muda nas duas partes por igual): o fim
                // do trecho vai dando lugar ao áudio de antes do início.
                for (int64_t i = 0; i < usable; ++i) {
                    const float t = (static_cast<float>(position + i - junctionStart) + 0.5f) * junctionStep;
                    out[2 * i] = out[2 * i] * (1.0f - t) + outgoingMix_[2 * i] * t;
                    out[2 * i + 1] = out[2 * i + 1] * (1.0f - t) + outgoingMix_[2 * i + 1] * t;
                    if (fixed != nullptr) {
                        fixed[2 * i] = fixed[2 * i] * (1.0f - t) + junctionFixed_[2 * i] * t;
                        fixed[2 * i + 1] = fixed[2 * i + 1] * (1.0f - t) + junctionFixed_[2 * i + 1] * t;
                    }
                }
            }
            transposeDeckOutput(*deck, out, fixedMix_.data(), usable, true);
            const int64_t outgoingMixed = std::min(usable, outgoingWanted);
            if (crossfading) {
                std::fill(outgoingMix_.begin(), outgoingMix_.begin() + 2 * usable, 0.0f);
                const bool outgoingEnvelope =
                    fillTrimEnvelope(*outgoing, *outgoingSession, outgoingPosition, outgoingMixed, envelope_.data());
                float* outgoingFixed = outgoing->wet ? fixedMix_.data() : nullptr;
                if (outgoingFixed != nullptr) std::fill(fixedMix_.begin(), fixedMix_.begin() + 2 * usable, 0.0f);
                mixTracks(*outgoing, *outgoingSession, outgoingPosition, outgoingMixed, outgoingMix_.data(), gainStep,
                          nullptr, outgoingEnvelope ? envelope_.data() : nullptr, outgoingFixed);
                // A que sai mantém o modo dela (o tom dela) até zerar.
                transposeDeckOutput(*outgoing, outgoingMix_.data(), fixedMix_.data(), outgoingMixed, false);
            }
            // Metrônomo no frame da música que se ouve agora (com o transpose, atrasado como ela):
            // entra no fade, no fade de performance e no Master.
            {
                const int64_t lag = deck->wet ? deck->transposer.latencyFrames() : 0;
                int64_t skip = std::min<int64_t>(metronomeHold_, usable);
                metronomeHold_ -= skip;
                // Antes do começo da música não há tempo para tocar (silêncio do atraso).
                if (position - lag + skip < 0) skip = std::min<int64_t>(usable, lag - position);
                if (skip < usable) {
                    metronome_.mixSong(position - lag + skip, static_cast<int32_t>(usable - skip),
                                       session->sampleRate(), out + 2 * skip);
                }
            }

            const float step = 1.0f / static_cast<float>(fadeFrames);
            const float masterTarget = masterGain_.load(std::memory_order_relaxed);
            float master = masterCurrent_;
            // Fade de volume: um percurso inteiro (0 a 1) em volumeFadeMs_; 0 ms = na hora.
            const float volumeTarget = volumeTarget_.load(std::memory_order_relaxed);
            const int32_t volumeMs = volumeFadeMs_.load(std::memory_order_relaxed);
            const float volumeStep = volumeMs > 0
                ? 1000.0f / (static_cast<float>(session->sampleRate()) * static_cast<float>(volumeMs))
                : 2.0f;
            float volume = volumeCurrent_;
            const float perfStep = perfTotal_ > 0 ? 1.0f / static_cast<float>(perfTotal_) : 0.0f;
            const float transitionStep = transitionTotal_ > 0 ? 1.0f / static_cast<float>(transitionTotal_) : 0.0f;
            int64_t advanced = usable;
            float levelScale = 0.0f;  // Maior fade × fade de performance do bloco (medidores das faixas).
            float outPeak = 0.0f;
            for (int64_t i = 0; i < usable; ++i) {
                if (crossfading) {
                    // Potência constante: sai = cos, entra = sin, com t no frame tocado da transição.
                    float in = 1.0f;
                    float leaving = 0.0f;
                    const int64_t k = transitionDone_ + i;
                    if (k < transitionTotal_) {
                        const float angle = static_cast<float>(k) * transitionStep * kHalfPi;
                        in = std::sin(angle);
                        leaving = std::cos(angle);
                    }
                    out[2 * i] = out[2 * i] * in + outgoingMix_[2 * i] * leaving;
                    out[2 * i + 1] = out[2 * i + 1] * in + outgoingMix_[2 * i + 1] * leaving;
                }
                fade = sound ? fade + step : fade - step;
                // Encaixa nas pontas para que a soma de degraus em float termine exatamente em 0 ou 1.
                if (fade > 1.0f - 0.5f * step) fade = 1.0f;
                if (fade < 0.5f * step) fade = 0.0f;
                float perf = 1.0f;
                if (perfTotal_ > 0) {
                    if (sound && perfDone_ < perfTotal_) ++perfDone_;
                    const float left = std::max(0.0f, 1.0f - static_cast<float>(perfDone_) * perfStep);
                    perf = left * left;
                }
                if (master != masterTarget) master = stepToward(master, masterTarget, gainStep);
                if (volume != volumeTarget) volume = stepToward(volume, volumeTarget, volumeStep);
                const float gain = master * fade * perf * volume * volume;
                out[2 * i] = softClip(out[2 * i] * gain);
                out[2 * i + 1] = softClip(out[2 * i + 1] * gain);
                levelScale = std::max(levelScale, fade * perf);
                outPeak = std::max(outPeak, std::max(std::fabs(out[2 * i]), std::fabs(out[2 * i + 1])));
                if (!sound && fade <= 0.0f) {
                    // Fade-out concluído: este frame saiu com ganho zero e não conta como tocado;
                    // a retomada começa exatamente nele.
                    advanced = i;
                    break;
                }
                if (sound && perfTotal_ > 0 && perfDone_ >= perfTotal_) {
                    // Fade de performance concluído: mesmo critério, o frame de ganho zero não conta.
                    advanced = i;
                    sound = false;
                    fade = 0.0f;
                    perfFinished = true;
                    break;
                }
            }
            masterCurrent_ = master;
            volumeCurrent_ = volume;
            raisePeak(masterPeak_, outPeak);
            for (size_t t = 0; t < meterCount; ++t) raisePeak(deck->peak[t], blockPeaks_[t] * levelScale);
            std::fill(out + 2 * advanced, out + 2 * static_cast<int64_t>(span), 0.0f);
            // Faltaram dados antes de a rampa terminar: corta (caso raro, só se a fila esvaziar de repente).
            if (!sound && advanced == usable) fade = 0.0f;

            consumeTracks(*session, position, advanced);
            if (crossfading) {
                // A anterior anda o mesmo que a principal (as duas no mesmo relógio da transição).
                const int64_t outgoingAdvanced = std::min(advanced, outgoingMixed);
                consumeTracks(*outgoingSession, outgoingPosition, outgoingAdvanced);
                outgoingPosition += outgoingAdvanced;
                transitionDone_ += outgoingAdvanced;
                outgoing->position.store(outgoingPosition);
            }

            position += advanced;
            if (perfFinished) {
                playing_.store(false);
                perfCompleted_.store(true);
            }
            // Fim do trecho em loop no fim da música: volta (no trecho seguinte), não termina.
            const LoopPass& loopNow = session->loopPass(deck->lap);
            const bool loopAtEnd =
                outgoing == nullptr &&
                ((loopNow.decision.load(std::memory_order_acquire) == LoopPass::kWrap &&
                  loopNow.end.load(std::memory_order_relaxed) == position) ||
                 (session->loopEnabled() && session->loopEnd() == position));
            if (position >= deck->endFrame(*session) && !loopAtEnd) {
                if (transition == state(Transition::Armed) && nextDataReady()) {
                    // Transição sem sobreposição (ou ponto de entrada no fim): a próxima entra no
                    // bloco seguinte, sem parar a reprodução.
                } else if (deck->wet && deck->tailLeft < 0 && sound) {
                    // Com transpose: ainda falta sair o atraso; termina depois (blocos seguintes).
                    deck->tailLeft = deck->transposer.latencyFrames();
                } else {
                    playing_.store(false);
                    finished_.store(true);
                    fade = 0.0f;
                }
            }
        }
        stalled_.store(stalled, std::memory_order_relaxed);
        waiting = stalled && wantSound;
    }

    if (outgoing != nullptr) {
        if (transitionDone_ >= transitionTotal_) {
            // A anterior chegou a zero: a thread de controle a libera (retireOutgoing).
            int32_t expected = state(Transition::Running);
            transition_.compare_exchange_strong(expected, state(Transition::Finished));
            transitionRemaining_.store(0, std::memory_order_relaxed);
        } else {
            transitionRemaining_.store(transitionTotal_ - transitionDone_, std::memory_order_relaxed);
        }
    }

    // Música em silêncio (parada, pausada ou sem música): o metrônomo sozinho, no relógio próprio,
    // começando num 1º tempo; desligado, só termina o som que já começou.
    if (!wantSound && fade <= 0.0f) {
        const int32_t rate = session != nullptr ? session->sampleRate() : outputRate_.load(std::memory_order_relaxed);
        if (metronomeFree_.load(std::memory_order_relaxed)) {
            if (!metronomeWasFree_) metronome_.resetFree();
            metronomeWasFree_ = true;
            metronome_.mixFree(span, rate, out, masterGain_.load(std::memory_order_relaxed));
        } else {
            metronomeWasFree_ = false;
            metronome_.tail(span, out, masterGain_.load(std::memory_order_relaxed));
        }
        // Mesmo limitador da música: o metrônomo sozinho nunca passa de ±1.
        for (int32_t i = 0; i < 2 * span; ++i) out[i] = softClip(out[i]);
    } else {
        metronomeWasFree_ = false;
    }

    fadeGain_.store(fade, std::memory_order_relaxed);
    volumeLevel_.store(volumeCurrent_, std::memory_order_relaxed);
    wetLatency_.store(deck->wet ? deck->transposer.latencyFrames() : 0, std::memory_order_relaxed);
    buffering_.store(waiting, std::memory_order_relaxed);
    perfRemaining_.store(perfTotal_ > 0 ? perfTotal_ - perfDone_ : -1, std::memory_order_relaxed);
    clock_.record(blockStart, span, static_cast<int32_t>(position - blockStart),
                  epoch_.load(std::memory_order_relaxed));
    deck->position.store(position);
    // A preparação decide o loop pela volta e posição do consumidor.
    if (session != nullptr && outgoing == nullptr) session->setConsumer(deck->lap, position);
    deck->sharedLap.store(deck->lap, std::memory_order_relaxed);
    return span;
}

}  // namespace trakvion
