#include "engine/Metronome.h"

#include <algorithm>
#include <cmath>

namespace trakvion {

namespace {
constexpr double kTwoPi = 6.283185307179586;

int64_t floorMod(int64_t a, int64_t b) {
    const int64_t m = a % b;
    return m < 0 ? m + b : m;
}

int64_t floorDiv(int64_t a, int64_t b) { return (a - floorMod(a, b)) / b; }
}  // namespace

void Metronome::setGrid(double bpm, int32_t beatsPerBar, double originMs, int32_t subdivisions) {
    subdivisions_.store(subdivisions >= 1 && subdivisions <= 4 ? subdivisions : 1, std::memory_order_relaxed);
    bpmMilli_.store(bpm > 0.0 ? static_cast<int64_t>(std::llround(bpm * 1000.0)) : 0, std::memory_order_relaxed);
    beatsPerBar_.store(beatsPerBar > 0 ? beatsPerBar : 1, std::memory_order_relaxed);
    originMicros_.store(static_cast<int64_t>(std::llround(std::max(0.0, originMs) * 1000.0)), std::memory_order_relaxed);
}

std::unique_ptr<MetronomeBank> Metronome::installBank(std::unique_ptr<MetronomeBank> bank) {
    return std::unique_ptr<MetronomeBank>(bank_.exchange(bank.release(), std::memory_order_acq_rel));
}

int64_t Metronome::gridFrame(int64_t beat, double framesPerBeat, double origin) const {
    return static_cast<int64_t>(std::ceil(origin + static_cast<double>(beat) * framesPerBeat - 1e-6));
}

int64_t Metronome::beatFrame(int64_t beat, int32_t rate) const {
    const double bpm = static_cast<double>(bpmMilli_.load(std::memory_order_relaxed)) / 1000.0;
    if (bpm <= 0.0 || rate <= 0) return INT64_MAX;
    const double origin = static_cast<double>(originMicros_.load(std::memory_order_relaxed)) * rate / 1e6;
    return gridFrame(beat, rate * 60.0 / bpm, origin);
}

void Metronome::mixSong(int64_t firstFrame, int32_t count, int32_t rate, float* out) {
    mixWithClock(firstFrame, count, rate, out, 1.0f, true);
}

void Metronome::mixFree(int32_t count, int32_t rate, float* out, float extraGain) {
    // Relógio próprio começa num 1º tempo: a origem da música não vale aqui.
    mixWithClock(freeFrame_, count, rate, out, extraGain, false);
    freeFrame_ += count;
}

void Metronome::tail(int32_t count, float* out, float extraGain) {
    renderVoices(out, 0, count, gain_.load(std::memory_order_relaxed) * extraGain);
}

void Metronome::mixWithClock(int64_t firstFrame, int32_t count, int32_t rate, float* out, float extraGain,
                             bool songOrigin) {
    const float gain = gain_.load(std::memory_order_relaxed) * extraGain;
    const double bpm = static_cast<double>(bpmMilli_.load(std::memory_order_relaxed)) / 1000.0;
    const MetronomeBank* bank = bank_.load(std::memory_order_acquire);
    if (!enabled_.load(std::memory_order_relaxed) || bpm <= 0.0 || rate <= 0 || bank == nullptr ||
        bank->sampleRate != rate) {
        renderVoices(out, 0, count, gain);  // Desligado: o som que já começou termina.
        return;
    }
    // A grade anda em subdivisões (sem subdivisão, uma por tempo).
    const int32_t subdivisions = subdivisions_.load(std::memory_order_relaxed);
    const double framesPerTick = rate * 60.0 / bpm / subdivisions;
    const double origin =
        songOrigin ? static_cast<double>(originMicros_.load(std::memory_order_relaxed)) * rate / 1e6 : 0.0;
    int64_t tick = static_cast<int64_t>(std::floor((static_cast<double>(firstFrame) - origin) / framesPerTick));
    while (gridFrame(tick, framesPerTick, origin) < firstFrame) ++tick;
    const int64_t end = firstFrame + count;
    int32_t cursor = 0;
    for (int64_t frame = gridFrame(tick, framesPerTick, origin); frame < end;
         frame = gridFrame(++tick, framesPerTick, origin)) {
        const int32_t offset = static_cast<int32_t>(frame - firstFrame);
        renderVoices(out, cursor, offset, gain);
        trigger(tick, subdivisions);
        cursor = offset;
    }
    renderVoices(out, cursor, count, gain);
}

void Metronome::trigger(int64_t tick, int32_t subdivisions) {
    const MetronomeBank* bank = bank_.load(std::memory_order_acquire);
    if (bank == nullptr) return;
    const int64_t beat = floorDiv(tick, subdivisions);
    const int64_t part = floorMod(tick, subdivisions);
    const bool count = mode_.load(std::memory_order_relaxed) == kCount;
    // Voz n (1 a 12) se o banco tem; senão, -1 (fica o click).
    auto voiceSlot = [bank](int64_t n) {
        if (n < 1 || n > MetronomeBank::kMaxVoices) return -1;
        const int32_t slot = MetronomeBank::kFirstVoice + static_cast<int32_t>(n) - 1;
        return bank->sounds[static_cast<size_t>(slot)].empty() ? -1 : slot;
    };
    const int64_t inBar = floorMod(beat, beatsPerBar_.load(std::memory_order_relaxed));
    // Click igual em todos os tempos e colcheias, como o click de uma gravação (sem o 1 agudo).
    int32_t slot = MetronomeBank::kBeat;
    // Contagem: o número da colcheia (ou do tempo, sem subdivisão) no compasso.
    const int32_t voice = count ? voiceSlot(inBar * subdivisions + part + 1) : -1;
    if (voice >= 0) slot = voice;
    // O som anterior sai com um fade curto; o novo começa do início.
    if (voices_[0].slot >= 0 && voices_[0].fade != 0) {
        voices_[1] = voices_[0];
        voices_[1].fade = kCutFadeFrames;
    }
    voices_[0] = Voice{slot, 0, -1};
}

void Metronome::renderVoices(float* out, int32_t from, int32_t to, float gain) {
    if (to <= from) return;
    const MetronomeBank* bank = bank_.load(std::memory_order_acquire);
    const float pan = forceLeft_.load(std::memory_order_relaxed) ? -1.0f : pan_.load(std::memory_order_relaxed);
    const float panL = pan <= 0.0f ? 1.0f : 1.0f - pan;
    const float panR = pan >= 0.0f ? 1.0f : 1.0f + pan;
    for (Voice& voice : voices_) {
        if (voice.slot < 0 || voice.fade == 0) continue;
        if (bank == nullptr || voice.slot >= MetronomeBank::kSlots) {
            voice.slot = -1;
            continue;
        }
        const std::vector<float>& sound = bank->sounds[static_cast<size_t>(voice.slot)];
        for (int32_t i = from; i < to; ++i) {
            if (voice.position >= static_cast<int32_t>(sound.size()) || voice.fade == 0) {
                voice.slot = -1;
                break;
            }
            float v = sound[static_cast<size_t>(voice.position++)] * gain;
            if (voice.fade > 0) {
                v *= static_cast<float>(voice.fade) / kCutFadeFrames;
                --voice.fade;
            }
            out[2 * i] += v * panL;
            out[2 * i + 1] += v * panR;
        }
    }
}

std::vector<float> synthesizeMetronomeClick(int32_t kit, bool accent, int32_t sampleRate) {
    if (sampleRate <= 0) return {};
    double lengthSec = 0.03;
    if (kit == 1) lengthSec = 0.05;
    if (kit == 3) lengthSec = 0.15;
    const size_t frames = static_cast<size_t>(lengthSec * sampleRate);
    std::vector<float> sound(frames, 0.0f);
    uint32_t noise = 0x12345678u;  // Ruído determinístico (mesmo som sempre).
    float previousNoise = 0.0f;
    for (size_t i = 0; i < frames; ++i) {
        const double t = static_cast<double>(i) / sampleRate;
        double v = 0.0;
        switch (kit) {
            case 1: {  // Madeira: dois parciais inarmônicos, decaimento curto.
                const double f = accent ? 1250.0 : 900.0;
                v = (0.7 * std::sin(kTwoPi * f * t) + 0.3 * std::sin(kTwoPi * f * 2.7 * t)) * std::exp(-t / 0.010);
                break;
            }
            case 2: {  // Baqueta: estalo de ruído agudo com um tom brilhante.
                noise = noise * 1664525u + 1013904223u;
                const float white = static_cast<float>(noise >> 8) / 8388608.0f - 1.0f;
                const float bright = white - previousNoise;  // Passa-altas simples.
                previousNoise = white;
                const double f = accent ? 3200.0 : 2600.0;
                v = (0.6 * bright + 0.4 * std::sin(kTwoPi * f * t)) * std::exp(-t / 0.004);
                break;
            }
            case 3: {  // Cowbell: dois tons quase quadrados, decaimento mais longo.
                const double f = accent ? 680.0 : 540.0;
                const auto square = [&](double hz) {
                    return std::sin(kTwoPi * hz * t) + std::sin(3.0 * kTwoPi * hz * t) / 3.0;
                };
                v = 0.5 * (square(f) + square(f * 1.48)) * std::exp(-t / 0.045);
                break;
            }
            default: {  // Clássico: tom limpo, agudo no 1º tempo.
                const double f = accent ? 1600.0 : 1000.0;
                v = std::sin(kTwoPi * f * t) * std::exp(-t / 0.007);
                break;
            }
        }
        // Ataque de 0,3 ms para não estalar.
        const double attack = std::min(1.0, t / 0.0003);
        sound[i] = static_cast<float>(v * attack);
    }
    float peak = 0.0f;
    for (float s : sound) peak = std::max(peak, std::fabs(s));
    const float target = accent ? 0.9f : 0.6f;
    if (peak > 0.0f) {
        for (float& s : sound) s *= target / peak;
    }
    return sound;
}

std::vector<float> resampleLinear(const std::vector<float>& input, int32_t fromRate, int32_t toRate) {
    if (input.empty() || fromRate <= 0 || toRate <= 0) return {};
    if (fromRate == toRate) return input;
    const double step = static_cast<double>(fromRate) / toRate;
    const size_t frames = static_cast<size_t>(std::floor((input.size() - 1) / step)) + 1;
    std::vector<float> output(frames);
    for (size_t i = 0; i < frames; ++i) {
        const double position = i * step;
        const size_t index = static_cast<size_t>(position);
        const double frac = position - static_cast<double>(index);
        const float next = index + 1 < input.size() ? input[index + 1] : input[index];
        output[i] = static_cast<float>(input[index] * (1.0 - frac) + next * frac);
    }
    return output;
}

}  // namespace trakvion
