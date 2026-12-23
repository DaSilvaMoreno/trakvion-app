#include "engine/TrackStreamReader.h"

#include <algorithm>

#include "engine/Resampler.h"

namespace trakvion {

namespace {

int64_t readFully(const ReadAtFn& readAt, int64_t offset, uint8_t* buffer, int64_t length) {
    int64_t total = 0;
    while (total < length) {
        const int64_t got = readAt(offset + total, buffer + total, length - total);
        if (got <= 0) break;
        total += got;
    }
    return total;
}

}  // namespace

int32_t TrackStreamReader::create(ReadAtFn readAt, const PcmSourceFormat& format, int32_t sessionRate,
                                  std::unique_ptr<TrackStreamReader>& out) {
    int64_t sourceFrames = 0;
    int64_t outFrames = 0;
    const int32_t valid = validatePcmFormat(format, sessionRate, sourceFrames, outFrames);
    if (valid != kLoadOk) return valid;

    out.reset(new (std::nothrow) TrackStreamReader(std::move(readAt), format, sessionRate, sourceFrames, outFrames));
    return out ? kLoadOk : kLoadOutOfMemory;
}

TrackStreamReader::TrackStreamReader(ReadAtFn readAt, const PcmSourceFormat& format, int32_t sessionRate,
                                     int64_t sourceFrames, int64_t outFrames)
    : readAt_(std::move(readAt)),
      format_(format),
      sessionRate_(sessionRate),
      frameBytes_(static_cast<int64_t>(bytesPerSample(format.encoding)) * format.channels),
      sourceFrames_(sourceFrames),
      outFrames_(outFrames) {}

void TrackStreamReader::seek(int64_t frame) {
    next_ = std::clamp<int64_t>(frame, 0, outFrames_);
}

int64_t TrackStreamReader::maxSourceWindow(int32_t outFrames) const {
    // Índices de origem de um bloco: de floor(primeiro × razão) - 1 até floor(último × razão) + 2.
    return static_cast<int64_t>(outFrames) * format_.sampleRate / sessionRate_ + 5;
}

bool TrackStreamReader::readSource(int64_t firstFrame, int64_t count, ReaderScratch& scratch, float* dst) {
    const int64_t bytes = count * frameBytes_;
    if (bytes > static_cast<int64_t>(scratch.raw.size())) return false;
    if (readFully(readAt_, format_.dataOffset + firstFrame * frameBytes_, scratch.raw.data(), bytes) != bytes) {
        return false;
    }
    convertToFloat(scratch.raw.data(), format_.encoding, static_cast<size_t>(count * format_.channels), dst);
    return true;
}

int32_t TrackStreamReader::produce(float* out, int32_t maxFrames, ReaderScratch& scratch) {
    const int64_t count = std::min<int64_t>(maxFrames, outFrames_ - next_);
    if (count <= 0) return 0;
    const int32_t channels = format_.channels;

    if (format_.sampleRate == sessionRate_) {
        if (!readSource(next_, count, scratch, out)) return kLoadReadError;
        next_ += count;
        return static_cast<int32_t>(count);
    }

    const int64_t inRate = format_.sampleRate;
    const int64_t outRate = sessionRate_;
    const int64_t first = next_;
    const int64_t last = next_ + count - 1;
    const int64_t lastSource = sourceFrames_ - 1;
    const int64_t low = std::max<int64_t>(0, first * inRate / outRate - 1);
    const int64_t high = std::min<int64_t>(lastSource, last * inRate / outRate + 2);
    const int64_t window = high - low + 1;
    if (window * channels > static_cast<int64_t>(scratch.window.size())) return kLoadReadError;
    if (!readSource(low, window, scratch, scratch.window.data())) return kLoadReadError;

    const float* src = scratch.window.data();
    auto sample = [&](int64_t frame, int32_t channel) {
        // Mesma regra de borda do conversor completo: frames fora do arquivo repetem a ponta.
        const int64_t clamped = std::clamp<int64_t>(frame, 0, lastSource);
        return src[(clamped - low) * channels + channel];
    };
    for (int64_t i = first; i <= last; ++i) {
        const int64_t numerator = i * inRate;
        const int64_t index = numerator / outRate;
        const float t = static_cast<float>(numerator % outRate) / static_cast<float>(outRate);
        for (int32_t c = 0; c < channels; ++c) {
            out[(i - first) * channels + c] =
                hermite(sample(index - 1, c), sample(index, c), sample(index + 1, c), sample(index + 2, c), t);
        }
    }
    next_ += count;
    return static_cast<int32_t>(count);
}

}  // namespace trakvion
