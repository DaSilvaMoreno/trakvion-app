#include "engine/TrackLoader.h"

#include <algorithm>
#include <new>
#include <stdexcept>
#include <vector>

#include "engine/Resampler.h"

namespace trakvion {

namespace {

constexpr int64_t kChunkFrames = 16384;
constexpr int32_t kMinRate = 1000;
constexpr int32_t kMaxRate = 768000;

int64_t readFully(const ReadAtFn& readAt, int64_t offset, uint8_t* buffer, int64_t length) {
    int64_t total = 0;
    while (total < length) {
        const int64_t got = readAt(offset + total, buffer + total, length - total);
        if (got <= 0) break;
        total += got;
    }
    return total;
}

// Tamanhos derivados do formato, todos verificados contra estouro.
struct LoadPlan {
    int64_t frameBytes = 0;
    int64_t frames = 0;
    int64_t sourceSamples = 0;
    int64_t outFrames = 0;
    int64_t outSamples = 0;
    int64_t chunkBytes = 0;
    int64_t peakBytes = 0;
};

bool fitsInBuffer(int64_t samples) {
    // O vector<float> precisa caber no espaço de endereçamento do processo (32 bits no Tab A).
    return samples >= 0 && static_cast<uint64_t>(samples) <= std::vector<float>().max_size();
}

int32_t plan(const PcmSourceFormat& format, int32_t targetRate, LoadPlan& p) {
    const int32_t valid = validatePcmFormat(format, targetRate, p.frames, p.outFrames);
    if (valid != kLoadOk) return valid;
    p.frameBytes = static_cast<int64_t>(bytesPerSample(format.encoding)) * format.channels;

    if (__builtin_mul_overflow(p.frames, static_cast<int64_t>(format.channels), &p.sourceSamples)) return kLoadTooLarge;
    if (__builtin_mul_overflow(p.outFrames, static_cast<int64_t>(format.channels), &p.outSamples)) return kLoadTooLarge;
    if (!fitsInBuffer(p.sourceSamples) || !fitsInBuffer(p.outSamples)) return kLoadTooLarge;

    p.chunkBytes = std::min(p.frames, kChunkFrames) * p.frameBytes;
    int64_t sourceBytes;
    int64_t outBytes = 0;
    if (__builtin_mul_overflow(p.sourceSamples, static_cast<int64_t>(sizeof(float)), &sourceBytes)) return kLoadTooLarge;
    if (format.sampleRate != targetRate &&
        __builtin_mul_overflow(p.outSamples, static_cast<int64_t>(sizeof(float)), &outBytes)) {
        return kLoadTooLarge;
    }
    if (__builtin_add_overflow(sourceBytes, outBytes, &p.peakBytes) ||
        __builtin_add_overflow(p.peakBytes, p.chunkBytes, &p.peakBytes)) {
        return kLoadTooLarge;
    }
    return kLoadOk;
}

}  // namespace

int32_t validatePcmFormat(const PcmSourceFormat& format, int32_t targetRate, int64_t& sourceFrames,
                          int64_t& targetFrames) {
    if (format.channels < 1 || format.channels > 2) return kLoadUnsupported;
    if (!isValidEncoding(static_cast<int32_t>(format.encoding))) return kLoadUnsupported;
    if (format.sampleRate < kMinRate || format.sampleRate > kMaxRate) return kLoadInvalid;
    if (targetRate < kMinRate || targetRate > kMaxRate) return kLoadInvalid;
    if (format.dataOffset < 0 || format.dataBytes <= 0) return kLoadInvalid;
    int64_t dataEnd;
    if (__builtin_add_overflow(format.dataOffset, format.dataBytes, &dataEnd)) return kLoadInvalid;

    const int64_t frameBytes = static_cast<int64_t>(bytesPerSample(format.encoding)) * format.channels;
    sourceFrames = format.dataBytes / frameBytes;
    if (sourceFrames <= 0) return kLoadInvalid;
    targetFrames = resampledFrameCount(sourceFrames, format.sampleRate, targetRate);
    // Garante que posição × taxa (usado pelo conversor) não estoura para nenhum frame da faixa.
    int64_t scaled;
    if (targetFrames <= 0 ||
        __builtin_mul_overflow(targetFrames, static_cast<int64_t>(format.sampleRate), &scaled)) {
        return kLoadTooLarge;
    }
    return kLoadOk;
}

int64_t estimateLoadPeakBytes(const PcmSourceFormat& format, int32_t targetRate) {
    LoadPlan p;
    const int32_t status = plan(format, targetRate, p);
    return status == kLoadOk ? p.peakBytes : status;
}

int32_t loadPcmTrack(const ReadAtFn& readAt, const PcmSourceFormat& format, int32_t targetRate,
                     int64_t maxBytes, TrackData& out) {
    LoadPlan p;
    const int32_t status = plan(format, targetRate, p);
    if (status != kLoadOk) return status;
    if (p.peakBytes > maxBytes) return kLoadOverBudget;

    // Vetores locais: em qualquer retorno antecipado a memória é liberada automaticamente.
    std::vector<float> samples;
    std::vector<uint8_t> chunk;
    try {
        samples.resize(static_cast<size_t>(p.sourceSamples));
        chunk.resize(static_cast<size_t>(p.chunkBytes));
    } catch (const std::bad_alloc&) {
        return kLoadOutOfMemory;
    } catch (const std::length_error&) {
        return kLoadTooLarge;
    }

    for (int64_t done = 0; done < p.frames;) {
        const int64_t count = std::min(kChunkFrames, p.frames - done);
        const int64_t bytes = count * p.frameBytes;
        if (readFully(readAt, format.dataOffset + done * p.frameBytes, chunk.data(), bytes) != bytes) {
            return kLoadReadError;
        }
        convertToFloat(chunk.data(), format.encoding, static_cast<size_t>(count * format.channels),
                       samples.data() + done * format.channels);
        done += count;
    }
    std::vector<uint8_t>().swap(chunk);  // Libera o bloco de leitura antes da conversão de taxa.

    if (format.sampleRate != targetRate) {
        std::vector<float> converted;
        try {
            converted.resize(static_cast<size_t>(p.outSamples));
        } catch (const std::bad_alloc&) {
            return kLoadOutOfMemory;
        } catch (const std::length_error&) {
            return kLoadTooLarge;
        }
        resampleHermite(samples.data(), p.frames, format.channels, format.sampleRate, targetRate,
                        converted.data(), p.outFrames);
        samples.swap(converted);
    }

    out.samples = std::move(samples);
    out.channels = format.channels;
    out.frames = p.outFrames;
    return kLoadOk;
}

}  // namespace trakvion
