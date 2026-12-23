#include "engine/PeakExtractor.h"

#include <algorithm>
#include <cmath>
#include <new>

namespace trakvion {

namespace {
// Uma hora e meia de áudio = 540 mil blocos; acima de ~10 horas a faixa é recusada.
constexpr int64_t kMaxBuckets = 4'000'000;
}  // namespace

int32_t PeakExtractor::create(ReadAtFn readAt, const PcmSourceFormat& format, std::unique_ptr<PeakExtractor>& out) {
    int64_t sourceFrames = 0;
    int64_t unused = 0;
    const int32_t status = validatePcmFormat(format, format.sampleRate, sourceFrames, unused);
    if (status != kLoadOk) return status;
    const int64_t perSecond = 1000 / kBucketMs;
    int64_t scaled;
    if (__builtin_mul_overflow(sourceFrames, perSecond, &scaled)) return kLoadTooLarge;
    const int64_t buckets = (scaled + format.sampleRate - 1) / format.sampleRate;
    if (buckets <= 0 || buckets > kMaxBuckets) return kLoadTooLarge;
    try {
        std::unique_ptr<PeakExtractor> extractor(new PeakExtractor(std::move(readAt), format, sourceFrames, buckets));
        extractor->peaks_.reserve(static_cast<size_t>(buckets));
        extractor->raw_.resize(static_cast<size_t>(kChunkFrames * extractor->frameBytes_));
        extractor->decoded_.resize(static_cast<size_t>(kChunkFrames * format.channels));
        out = std::move(extractor);
    } catch (const std::bad_alloc&) {
        return kLoadOutOfMemory;
    }
    return kLoadOk;
}

PeakExtractor::PeakExtractor(ReadAtFn readAt, const PcmSourceFormat& format, int64_t sourceFrames, int64_t bucketCount)
    : readAt_(std::move(readAt)),
      format_(format),
      frameBytes_(static_cast<int64_t>(bytesPerSample(format.encoding)) * format.channels),
      sourceFrames_(sourceFrames),
      bucketCount_(bucketCount) {}

int64_t PeakExtractor::bucketStart(int64_t bucket) const {
    // bucket ≤ kMaxBuckets e taxa ≤ kMaxRate: o produto cabe em int64.
    return std::min(sourceFrames_, bucket * format_.sampleRate / (1000 / kBucketMs));
}

bool PeakExtractor::ensureFrame(int64_t frame, int32_t& status) {
    if (frame >= bufStart_ && frame < bufEnd_) return true;
    if (frame >= sourceFrames_) return false;
    const int64_t frames = std::min(kChunkFrames, sourceFrames_ - frame);
    const int64_t wanted = frames * frameBytes_;
    int64_t got = 0;
    while (got < wanted) {
        const int64_t n = readAt_(format_.dataOffset + frame * frameBytes_ + got, raw_.data() + got, wanted - got);
        if (n < 0) {
            status = kLoadReadError;
            return false;
        }
        if (n == 0) break;  // Arquivo menor do que o cabeçalho diz.
        got += n;
    }
    const int64_t complete = got / frameBytes_;
    if (complete <= 0) return false;
    convertToFloat(raw_.data(), format_.encoding, static_cast<size_t>(complete * format_.channels), decoded_.data());
    bufStart_ = frame;
    bufEnd_ = frame + complete;
    return true;
}

int32_t PeakExtractor::step(int64_t maxBuckets) {
    const int64_t end = std::min(bucketCount_, next_ + std::max<int64_t>(0, maxBuckets));
    const int32_t channels = format_.channels;
    while (next_ < end) {
        const int64_t first = bucketStart(next_);
        const int64_t last = bucketStart(next_ + 1);
        float peak = 0.0f;
        for (int64_t frame = first; frame < last; ++frame) {
            int32_t status = kLoadOk;
            if (!ensureFrame(frame, status)) {
                if (status != kLoadOk) return status;
                // Fim antecipado: o bloco atual fecha com o que foi lido e a forma de onda termina.
                if (frame > first) peaks_.push_back(static_cast<uint8_t>(std::lround(std::min(1.0f, peak) * 255.0f)));
                bucketCount_ = static_cast<int64_t>(peaks_.size());
                next_ = bucketCount_;
                return kLoadOk;
            }
            const float* sample = decoded_.data() + (frame - bufStart_) * channels;
            for (int32_t c = 0; c < channels; ++c) peak = std::max(peak, std::fabs(sample[c]));
        }
        peaks_.push_back(static_cast<uint8_t>(std::lround(std::min(1.0f, peak) * 255.0f)));
        ++next_;
    }
    return kLoadOk;
}

}  // namespace trakvion
