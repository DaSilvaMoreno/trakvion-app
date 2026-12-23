#include "engine/StreamingSession.h"

#include <algorithm>
#include <chrono>
#include <new>
#include <system_error>

namespace trakvion {

namespace {
constexpr int64_t kMaxChannels = 2;
constexpr int64_t kMaxFrameBytes = kMaxChannels * 4;  // estéreo de 32 bits
}

StreamingSession::StreamingSession(int32_t sampleRate, int64_t budgetBytes, const StreamingConfig& config)
    : config_(config), sampleRate_(sampleRate), budgetBytes_(budgetBytes > 0 ? budgetBytes : 0) {
    for (LoopPass& pass : passes_) resetPass(pass);
}

StreamingSession::~StreamingSession() {
    stop_.store(true);
    if (worker_.joinable()) worker_.join();
    for (auto& track : tracks_) {
        if (track->onClose) track->onClose();
    }
}

int64_t StreamingSession::ringFrames(int32_t sessionRate, int64_t trackFrames, const StreamingConfig& config) {
    const int64_t frames = static_cast<int64_t>(sessionRate) * config.ringMs / 1000;
    return std::max<int64_t>(1, std::min(frames, trackFrames));
}

int64_t StreamingSession::scratchBytes(int64_t chunkFrames, int64_t maxWindowFrames) {
    // Bloco produzido (float estéreo) + bytes lidos + janela de origem em float.
    int64_t produced, raw, window, total;
    if (__builtin_mul_overflow(chunkFrames, kMaxChannels * 4, &produced) ||
        __builtin_mul_overflow(maxWindowFrames, kMaxFrameBytes, &raw) ||
        __builtin_mul_overflow(maxWindowFrames, kMaxChannels * 4, &window) ||
        __builtin_add_overflow(produced, raw, &total) || __builtin_add_overflow(total, window, &total)) {
        return -1;
    }
    return total;
}

int32_t StreamingSession::addTrack(ReadAtFn readAt, const PcmSourceFormat& format, std::function<void()> onClose) {
    if (worker_.joinable()) return kLoadInvalid;
    if (static_cast<int32_t>(tracks_.size()) >= config_.maxTracks) return kLoadTooManyTracks;

    std::unique_ptr<TrackStreamReader> reader;
    const int32_t status = TrackStreamReader::create(std::move(readAt), format, sampleRate_, reader);
    if (status != kLoadOk) return status;

    // Orçamento agregado: filas de todas as faixas + memória de trabalho para a maior janela.
    const int64_t ring = ringFrames(sampleRate_, reader->totalFrames(), config_);
    const int64_t window = std::max(maxWindowFrames_, reader->maxSourceWindow(config_.chunkFrames));
    int64_t ringBytes, committed, scratch;
    if (__builtin_mul_overflow(ring, static_cast<int64_t>(format.channels) * 4, &ringBytes) ||
        __builtin_add_overflow(ringBytes, static_cast<int64_t>(config_.trackOverheadBytes), &ringBytes) ||
        __builtin_add_overflow(usedBytes_, ringBytes, &committed)) {
        return kLoadTooLarge;
    }
    scratch = scratchBytes(config_.chunkFrames, window);
    if (scratch < 0 || __builtin_add_overflow(committed, scratch, &scratch)) return kLoadTooLarge;
    if (scratch > budgetBytes_) return kLoadOverBudget;

    auto track = std::unique_ptr<StreamTrack>(new (std::nothrow) StreamTrack());
    if (!track || !track->ring.allocate(static_cast<size_t>(ring * format.channels))) return kLoadOutOfMemory;
    try {
        tracks_.reserve(tracks_.size() + 1);
    } catch (const std::bad_alloc&) {
        return kLoadOutOfMemory;
    }
    track->channels = format.channels;
    track->frames = reader->totalFrames();
    track->reader = std::move(reader);
    track->onClose = std::move(onClose);
    totalFrames_ = std::max(totalFrames_, track->frames);
    maxWindowFrames_ = window;
    usedBytes_ = committed;
    tracks_.push_back(std::move(track));
    return kLoadOk;
}

int32_t StreamingSession::start() {
    if (tracks_.empty()) return kLoadInvalid;
    if (worker_.joinable()) return kLoadOk;
    const int64_t scratch = scratchBytes(config_.chunkFrames, maxWindowFrames_);
    if (scratch < 0 || usedBytes_ + scratch > budgetBytes_) return kLoadOverBudget;
    try {
        produced_.resize(static_cast<size_t>(config_.chunkFrames * kMaxChannels));
        scratch_.raw.resize(static_cast<size_t>(maxWindowFrames_ * kMaxFrameBytes));
        scratch_.window.resize(static_cast<size_t>(maxWindowFrames_ * kMaxChannels));
    } catch (const std::bad_alloc&) {
        return kLoadOutOfMemory;
    }
    usedBytes_ += scratch;

    // Geração 1 = começo da sessão.
    seekTarget_.store(0);
    requestedGeneration_.store(1);
    workGeneration_.store(1);
    try {
        worker_ = std::thread(&StreamingSession::run, this);
    } catch (const std::system_error&) {
        return kLoadOutOfMemory;
    }
    return kLoadOk;
}

bool StreamingSession::dataReady() const {
    return error_.load() == 0 && readyGeneration_.load(std::memory_order_acquire) ==
                                     requestedGeneration_.load(std::memory_order_acquire);
}

uint64_t StreamingSession::beginSeek() {
    return requestedGeneration_.fetch_add(1) + 1;
}

void StreamingSession::commitSeek(uint64_t generation, int64_t frame) {
    const int64_t target = std::clamp<int64_t>(frame, 0, totalFrames_);
    seekTarget_.store(target);
    // A busca recomeça as passagens do loop (a preparação limpa os registros ao ver a geração).
    setConsumer(0, target);
    workGeneration_.store(generation, std::memory_order_release);
}

// ---- Loop de seção (Etapa 4.6) ----

void StreamingSession::storeLoopMode(uint32_t mode) {
    const uint32_t generation = (loopState_.load(std::memory_order_relaxed) >> 2) + 1;
    loopState_.store((generation << 2) | mode, std::memory_order_release);
}

void StreamingSession::setLoop(int64_t start, int64_t end, bool enabled) {
    loopStart_.store(start, std::memory_order_relaxed);
    loopEnd_.store(end, std::memory_order_relaxed);
    storeLoopMode(enabled && start >= 0 && end > start ? kLoopRepeat : kLoopOff);
}

void StreamingSession::setJump(int64_t from, int64_t to) {
    loopStart_.store(to, std::memory_order_relaxed);
    loopEnd_.store(from, std::memory_order_relaxed);
    storeLoopMode(to >= 0 && from > 0 ? kLoopJump : kLoopOff);
}

void StreamingSession::setConsumer(int32_t lap, int64_t position) {
    consumerPosition_.store(position, std::memory_order_relaxed);
    consumerLap_.store(lap, std::memory_order_release);
}

void StreamingSession::resetPass(LoopPass& pass) {
    pass.decision.store(LoopPass::kUndecided, std::memory_order_relaxed);
    pass.start.store(0, std::memory_order_relaxed);
    pass.end.store(0, std::memory_order_relaxed);
    pass.preRoll.store(0, std::memory_order_relaxed);
    pass.jump.store(false, std::memory_order_relaxed);
    for (auto& skip : pass.skip) skip.store(-1, std::memory_order_relaxed);
}

int32_t StreamingSession::loopPreRollFrames(const LoopPass& pass, size_t index) const {
    // Faixas que acabam antes do início do trecho não soam nele: nada de junção.
    return tracks_[index]->frames > pass.start.load(std::memory_order_relaxed)
               ? pass.preRoll.load(std::memory_order_relaxed)
               : 0;
}

void StreamingSession::decideLoopIfDue() {
    const uint32_t state = loopState_.load(std::memory_order_acquire);
    const uint32_t mode = state & 3u;
    const int64_t start = loopStart_.load(std::memory_order_relaxed);
    const int64_t end = loopEnd_.load(std::memory_order_relaxed);
    // Sem trecho. No salto o destino pode vir depois do ponto de saída (salto para frente).
    if (start < 0 || end <= 0 || (mode == kLoopRepeat && end <= start)) return;
    const int32_t lap = consumerLap_.load(std::memory_order_acquire);
    const int64_t position = consumerPosition_.load(std::memory_order_relaxed);
    LoopPass& pass = passes_[slot(lap)];
    if (pass.decision.load(std::memory_order_acquire) != LoopPass::kUndecided) return;
    const bool enabled = mode != kLoopOff;
    // O trecho já passou nesta volta. Exatamente no fim, só decide se o loop está ligado: é o
    // consumidor esperando no fim (loop ligado em cima da hora).
    if (position > end || (position == end && !enabled)) return;
    if (position < end - msToFrames(config_.refillBelowMs)) return;  // Ainda cedo para decidir.
    // A passagem seguinte começa limpa (o consumidor ainda não chegou a ela).
    resetPass(passes_[slot(lap + 1)]);
    pass.start.store(start, std::memory_order_relaxed);
    pass.end.store(end, std::memory_order_relaxed);
    pass.preRoll.store(static_cast<int32_t>(std::min<int64_t>(loopJunctionFrames(), start)), std::memory_order_relaxed);
    for (auto& skip : pass.skip) skip.store(-1, std::memory_order_relaxed);
    pass.jump.store(mode == kLoopJump, std::memory_order_relaxed);
    pass.decision.store(enabled ? LoopPass::kWrap : LoopPass::kContinue, std::memory_order_release);
    if (mode == kLoopJump) {
        // Salto: uma volta só. Desarma o pedido (se ninguém pediu outra coisa nesse meio tempo).
        uint32_t expected = state;
        loopState_.compare_exchange_strong(expected, (((state >> 2) + 1) << 2) | kLoopOff, std::memory_order_acq_rel);
    }
}

int64_t StreamingSession::loopWriteLimit(size_t index) const {
    constexpr int64_t kUnlimited = INT64_MAX;
    const StreamTrack& track = *tracks_[index];
    const LoopPass& pass = passes_[slot(track.lap)];
    const int64_t position = track.reader->position();
    switch (pass.decision.load(std::memory_order_acquire)) {
        case LoopPass::kWrap: {
            // Até o ponto de volta; depois dele só serviceLoop escreve (pulo, junção, início).
            const int64_t wrapPoint = std::min(pass.end.load(std::memory_order_relaxed), track.frames);
            return std::max<int64_t>(0, wrapPoint - position);
        }
        case LoopPass::kContinue:
            return kUnlimited;
        default: {
            if (!loopEnabled()) return kUnlimited;
            const int64_t end = loopEnd_.load(std::memory_order_relaxed);
            // Trecho já passado pelo consumidor nesta volta: não há fim a respeitar.
            if (track.lap == consumerLap_.load(std::memory_order_acquire) &&
                consumerPosition_.load(std::memory_order_relaxed) > end) {
                return kUnlimited;
            }
            // Não escreve além de um fim de trecho ainda não decidido (se já passou, espera).
            return std::max<int64_t>(0, end - position);
        }
    }
}

bool StreamingSession::serviceLoop(size_t index) {
    StreamTrack& track = *tracks_[index];
    LoopPass& pass = passes_[slot(track.lap)];
    const int32_t decision = pass.decision.load(std::memory_order_acquire);
    if (decision == LoopPass::kUndecided) return true;
    const int64_t start = pass.start.load(std::memory_order_relaxed);
    const int64_t end = pass.end.load(std::memory_order_relaxed);
    const int64_t position = track.reader->position();
    const int64_t wrapPoint = std::min(end, track.frames);
    if (position < wrapPoint && !track.reader->atEnd()) return true;  // Ainda não chegou ao fim do trecho.
    if (decision == LoopPass::kContinue) {
        ++track.lap;
        return true;
    }
    // Volta: [pulo][junção][início do trecho…].
    const int32_t preRoll = loopPreRollFrames(pass, index);
    if (static_cast<int64_t>(track.ring.writable()) / track.channels < preRoll) return true;  // Sem espaço ainda.
    const int64_t skip = std::max<int64_t>(0, position - wrapPoint);
    if (preRoll > 0) {
        track.reader->seek(start - preRoll);
        if (!produceInto(index, preRoll)) return false;
    }
    if (track.frames > start) track.reader->seek(start);
    pass.skip[std::min(index, LoopPass::kMaxTracks - 1)].store(skip, std::memory_order_release);
    ++track.lap;
    track.refilling = true;
    return true;
}

size_t StreamingSession::bufferedFrames(size_t index) const {
    const StreamTrack& track = *tracks_[index];
    return (track.ring.capacity() - track.ring.writable()) / static_cast<size_t>(track.channels);
}

bool StreamingSession::produceInto(size_t index, int64_t frames) {
    StreamTrack& track = *tracks_[index];
    const int32_t produced = track.reader->produce(produced_.data(), static_cast<int32_t>(frames), scratch_);
    if (produced < 0) {
        errorTrack_.store(static_cast<int32_t>(index));
        error_.store(produced);
        return false;
    }
    track.ring.write(produced_.data(), static_cast<size_t>(produced) * track.channels);
    return true;
}

void StreamingSession::run() {
    const auto idle = std::chrono::milliseconds(config_.idleSleepMs);
    const int64_t chunk = config_.chunkFrames;
    const int64_t prefill = std::max<int64_t>(1, msToFrames(config_.prefillMs));
    const int64_t refillBelow = msToFrames(config_.refillBelowMs);
    uint64_t working = 0;
    bool prefilled = false;

    while (!stop_.load()) {
        const uint64_t generation = workGeneration_.load(std::memory_order_acquire);
        if (generation != working) {
            // Nenhum callback lê as filas neste momento (garantido antes de commitSeek).
            const int64_t target = seekTarget_.load();
            for (auto& track : tracks_) {
                track->ring.reset();
                track->reader->seek(target);
                track->refilling = true;
                track->lap = 0;
            }
            for (LoopPass& pass : passes_) resetPass(pass);
            working = generation;
            prefilled = false;
        }
        if (error_.load() != 0) {
            std::this_thread::sleep_for(idle);
            continue;
        }
        // Loop: decide a passagem perto do fim do trecho e faz as voltas pendentes das faixas.
        decideLoopIfDue();
        bool loopFailed = false;
        for (size_t i = 0; i < tracks_.size() && !loopFailed; ++i) loopFailed = !serviceLoop(i);
        if (loopFailed) continue;

        if (!prefilled) {
            // Enche cada faixa até o pré-preenchimento (ou até onde ela tiver áudio). O
            // pré-preenchimento (0,5 s) é menor que a antecedência da decisão do loop (1 s), então um
            // fim de trecho ainda não decidido nunca o impede de terminar.
            bool done = true;
            for (size_t i = 0; i < tracks_.size() && !stop_.load(); ++i) {
                StreamTrack& track = *tracks_[i];
                const int64_t capacity = static_cast<int64_t>(track.ring.capacity()) / track.channels;
                const int64_t remaining = track.frames - track.reader->position() + static_cast<int64_t>(bufferedFrames(i));
                const int64_t need = std::min({prefill, capacity, remaining});
                const int64_t have = static_cast<int64_t>(bufferedFrames(i));
                if (have < need) {
                    done = false;
                    const int64_t allowed = std::min(chunk, std::min(need - have, loopWriteLimit(i)));
                    if (allowed > 0 && !produceInto(i, allowed)) break;
                }
                if (workGeneration_.load(std::memory_order_acquire) != working) break;
            }
            if (done && workGeneration_.load(std::memory_order_acquire) == working) {
                readyGeneration_.store(working, std::memory_order_release);
                prefilled = true;
            }
            continue;
        }

        // Regime normal: atende a faixa mais vazia entre as que estão reabastecendo.
        int64_t best = -1;
        int64_t bestFill = 0;
        for (size_t i = 0; i < tracks_.size(); ++i) {
            StreamTrack& track = *tracks_[i];
            if (track.reader->atEnd()) continue;
            const int64_t fill = static_cast<int64_t>(bufferedFrames(i));
            if (fill < refillBelow) track.refilling = true;
            const int64_t room = std::min(static_cast<int64_t>(track.ring.writable()) / track.channels, loopWriteLimit(i));
            if (!track.refilling || room <= 0) continue;
            if (best < 0 || fill < bestFill) {
                best = static_cast<int64_t>(i);
                bestFill = fill;
            }
        }
        if (best < 0) {
            std::this_thread::sleep_for(idle);
            continue;
        }
        StreamTrack& track = *tracks_[static_cast<size_t>(best)];
        const int64_t room = std::min(static_cast<int64_t>(track.ring.writable()) / track.channels,
                                      loopWriteLimit(static_cast<size_t>(best)));
        produceInto(static_cast<size_t>(best), std::min(chunk, room));
        if (static_cast<int64_t>(track.ring.writable()) / track.channels < chunk) track.refilling = false;
    }
}

}  // namespace trakvion
