#include "separator/StemSeparator.h"

#include <algorithm>
#include <cmath>
#include <complex>
#include <cstring>

#include "third_party/signalsmith/signalsmith-linear/fft.h"

namespace trakvion {
namespace separator {

namespace {

using Complex = std::complex<double>;

constexpr int kCenterPad = kNfft / 2;              // center=True do torch.stft/istft
constexpr int kEdgePad = kHop / 2 * 3;              // HTDemucs._spec / _ispec
constexpr int kSpecPadRight = kEdgePad + kFrames * kHop - kSegment;
constexpr int kStftFrames = kFrames + 4;            // _spec descarta 2 quadros de cada lado
constexpr int kOlaLength = kNfft + kHop * (kStftFrames - 1);

const std::vector<double>& hann() {
    static const std::vector<double> window = [] {
        std::vector<double> w(kNfft);
        for (int i = 0; i < kNfft; ++i) w[static_cast<size_t>(i)] = 0.5 - 0.5 * std::cos(2.0 * M_PI * i / kNfft);  // periódica
        return w;
    }();
    return window;
}

// Índice com o espelhamento do pad "reflect" do numpy/torch (a borda não se repete).
int64_t reflect(int64_t i, int64_t n) {
    if (n == 1) return 0;
    const int64_t period = 2 * (n - 1);
    i %= period;
    if (i < 0) i += period;
    return i < n ? i : period - i;
}

struct Fft {
    signalsmith::linear::Pow2FFT<double> fft{kNfft};
    std::vector<Complex> time = std::vector<Complex>(kNfft);
    std::vector<Complex> freq = std::vector<Complex>(kNfft);
};

Fft& threadFft() {
    thread_local Fft f;
    return f;
}

}  // namespace

void stftSegment(const float* mix, float* spec) {
    // Dois "reflect" seguidos, como no Demucs: o de HTDemucs._spec e o do center=True do torch.stft.
    const int64_t first = static_cast<int64_t>(kSegment) + kEdgePad + kSpecPadRight;
    const int64_t total = first + 2 * kCenterPad;
    std::vector<double> padded(2 * static_cast<size_t>(total));
    for (int c = 0; c < 2; ++c) {
        const float* x = mix + static_cast<size_t>(c) * kSegment;
        double* out = padded.data() + static_cast<size_t>(c) * total;
        for (int64_t i = 0; i < total; ++i) {
            const int64_t inFirst = reflect(i - kCenterPad, first);
            out[i] = x[reflect(inFirst - kEdgePad, kSegment)];
        }
    }
    Fft& f = threadFft();
    const auto& w = hann();
    const double norm = 1.0 / std::sqrt(static_cast<double>(kNfft));
    for (int t = 0; t < kFrames; ++t) {
        const int64_t start = static_cast<int64_t>(t + 2) * kHop;
        const double* l = padded.data() + start;
        const double* r = padded.data() + total + start;
        // Os dois canais numa FFT complexa só: L na parte real, R na imaginária.
        for (int n = 0; n < kNfft; ++n) f.time[static_cast<size_t>(n)] = {l[n] * w[static_cast<size_t>(n)], r[n] * w[static_cast<size_t>(n)]};
        f.fft.fft(f.time.data(), f.freq.data());
        for (int k = 0; k < kBins; ++k) {
            const Complex a = f.freq[static_cast<size_t>(k)];
            const Complex b = std::conj(f.freq[static_cast<size_t>((kNfft - k) % kNfft)]);
            const Complex left = (a + b) * 0.5 * norm;
            const Complex right = (a - b) * Complex(0.0, -0.5) * norm;
            const size_t at = static_cast<size_t>(k) * kFrames + static_cast<size_t>(t);
            spec[0 * kBins * kFrames + at] = static_cast<float>(left.real());
            spec[1 * kBins * kFrames + at] = static_cast<float>(left.imag());
            spec[2 * kBins * kFrames + at] = static_cast<float>(right.real());
            spec[3 * kBins * kFrames + at] = static_cast<float>(right.imag());
        }
    }
}

void istftSegment(const float* spec, float* out) {
    Fft& f = threadFft();
    const auto& w = hann();
    std::vector<double> y(2 * static_cast<size_t>(kOlaLength), 0.0);
    std::vector<double> envelope(kOlaLength, 0.0);
    const double norm = 1.0 / std::sqrt(static_cast<double>(kNfft));  // irfft (1/N) × sqrt(N) do "normalized"
    for (int t = 0; t < kStftFrames; ++t) {
        const int64_t start = static_cast<int64_t>(t) * kHop;
        for (int n = 0; n < kNfft; ++n) envelope[static_cast<size_t>(start + n)] += w[static_cast<size_t>(n)] * w[static_cast<size_t>(n)];
        const int frame = t - 2;  // _ispec acrescenta 2 quadros vazios de cada lado
        if (frame < 0 || frame >= kFrames) continue;
        // Espectros hermitianos dos dois canais numa FFT inversa complexa: L + iR.
        auto bin = [&](int channel, int k) {
            if (k >= kBins) return Complex(0.0, 0.0);  // A última faixa (Nyquist) volta como zero.
            const size_t at = static_cast<size_t>(k) * kFrames + static_cast<size_t>(frame);
            const float re = spec[static_cast<size_t>(2 * channel) * kBins * kFrames + at];
            const float im = k == 0 ? 0.0f : spec[static_cast<size_t>(2 * channel + 1) * kBins * kFrames + at];  // irfft ignora a parte imaginária do DC
            return Complex(re, im);
        };
        for (int k = 0; k <= kNfft / 2; ++k) {
            const Complex a = bin(0, k);
            const Complex b = bin(1, k);
            f.freq[static_cast<size_t>(k)] = a + Complex(0.0, 1.0) * b;
            if (k > 0 && k < kNfft / 2) f.freq[static_cast<size_t>(kNfft - k)] = std::conj(a) + Complex(0.0, 1.0) * std::conj(b);
        }
        f.fft.ifft(f.freq.data(), f.time.data());
        for (int n = 0; n < kNfft; ++n) {
            const Complex v = f.time[static_cast<size_t>(n)] * norm;
            y[static_cast<size_t>(start + n)] += v.real() * w[static_cast<size_t>(n)];
            y[static_cast<size_t>(kOlaLength + start + n)] += v.imag() * w[static_cast<size_t>(n)];
        }
    }
    const int64_t skip = kCenterPad + kEdgePad;
    for (int c = 0; c < 2; ++c) {
        for (int i = 0; i < kSegment; ++i) {
            const size_t at = static_cast<size_t>(skip + i);
            const double e = envelope[at];
            out[static_cast<size_t>(c) * kSegment + static_cast<size_t>(i)] =
                    static_cast<float>(e > 1e-11 ? y[static_cast<size_t>(c) * kOlaLength + at] / e : 0.0);
        }
    }
}

Result separate(Backend& backend, int64_t totalFrames, const ReadFn& read, const WriteFn& write,
                const ProgressFn& progress, std::string& error) {
    if (totalFrames <= 0) return Result::Empty;
    constexpr int32_t kBlock = 1 << 16;
    std::vector<float> block(2 * static_cast<size_t>(kBlock));

    // Normalização do separate.py do Demucs: média e desvio da média dos dois canais, na música toda.
    double sum = 0.0, sumSq = 0.0;
    for (int64_t pos = 0; pos < totalFrames; pos += kBlock) {
        const int32_t count = static_cast<int32_t>(std::min<int64_t>(kBlock, totalFrames - pos));
        if (!read(pos, count, block.data())) return Result::ReadFailed;
        for (int32_t i = 0; i < count; ++i) {
            const double m = 0.5 * (static_cast<double>(block[2 * static_cast<size_t>(i)]) + block[2 * static_cast<size_t>(i) + 1]);
            sum += m;
            sumSq += m * m;
        }
    }
    const double n = static_cast<double>(totalFrames);
    const double mean = sum / n;
    double std = totalFrames > 1 ? std::sqrt(std::max(0.0, (sumSq - n * mean * mean) / (n - 1))) : 0.0;
    if (std < 1e-8) std = 1.0;  // Silêncio: nada a normalizar.

    const int64_t stride = static_cast<int64_t>((1.0 - kOverlap) * kSegment);
    const int64_t chunks = (totalFrames + stride - 1) / stride;
    std::vector<float> weight(kSegment);
    for (int i = 0; i < kSegment; ++i) {
        const int value = i < kSegment / 2 ? i + 1 : kSegment - i;
        weight[static_cast<size_t>(i)] = static_cast<float>(value) / static_cast<float>(kSegment / 2);
    }

    std::vector<float> interleaved(2 * static_cast<size_t>(kSegment));
    std::vector<float> mix(2 * static_cast<size_t>(kSegment));
    std::vector<float> spec(4 * static_cast<size_t>(kBins) * kFrames);
    std::vector<float> specOut(static_cast<size_t>(kSources) * spec.size());
    std::vector<float> waveOut(static_cast<size_t>(kSources) * mix.size());
    std::vector<float> wave(mix.size());
    // Acumuladores a partir de `base` (o começo do trecho atual): kSources × 2 canais × kSegment.
    std::vector<double> acc(static_cast<size_t>(kSources) * 2 * kSegment, 0.0);
    std::vector<double> sumWeight(kSegment, 0.0);
    std::vector<float> outBlock(2 * static_cast<size_t>(stride));

    for (int64_t index = 0; index < chunks; ++index) {
        const int64_t offset = index * stride;
        const int64_t chunkLength = std::min<int64_t>(kSegment, totalFrames - offset);
        const int64_t delta = kSegment - chunkLength;
        const int64_t start = offset - delta / 2;  // O último trecho pega áudio de antes, como o TensorChunk.padded.
        std::fill(interleaved.begin(), interleaved.end(), 0.0f);
        const int64_t from = std::max<int64_t>(0, start);
        const int64_t to = std::min<int64_t>(totalFrames, start + kSegment);
        if (to > from && !read(from, static_cast<int32_t>(to - from), interleaved.data() + 2 * static_cast<size_t>(from - start))) {
            return Result::ReadFailed;
        }
        for (int i = 0; i < kSegment; ++i) {
            const bool inside = start + i >= 0 && start + i < totalFrames;
            for (int c = 0; c < 2; ++c) {
                // Fora da música é zero depois da normalização (o pad do Demucs é feito na música já normalizada).
                const float v = interleaved[2 * static_cast<size_t>(i) + static_cast<size_t>(c)];
                mix[static_cast<size_t>(c) * kSegment + static_cast<size_t>(i)] =
                        inside ? static_cast<float>((v - mean) / std) : 0.0f;
            }
        }
        stftSegment(mix.data(), spec.data());
        if (!backend.run(mix.data(), spec.data(), specOut.data(), waveOut.data(), error)) return Result::BackendFailed;

        const int64_t trim = delta / 2;
        for (int s = 0; s < kSources; ++s) {
            istftSegment(specOut.data() + static_cast<size_t>(s) * spec.size(), wave.data());
            const float* time = waveOut.data() + static_cast<size_t>(s) * mix.size();
            for (int c = 0; c < 2; ++c) {
                double* target = acc.data() + (static_cast<size_t>(s) * 2 + static_cast<size_t>(c)) * kSegment;
                const float* f = wave.data() + static_cast<size_t>(c) * kSegment;
                const float* t = time + static_cast<size_t>(c) * kSegment;
                for (int64_t j = 0; j < chunkLength; ++j) {
                    const size_t k = static_cast<size_t>(trim + j);
                    target[j] += static_cast<double>(weight[static_cast<size_t>(j)]) * (f[k] + t[k]);
                }
            }
        }
        for (int64_t j = 0; j < chunkLength; ++j) sumWeight[static_cast<size_t>(j)] += weight[static_cast<size_t>(j)];

        // O próximo trecho começa em offset + stride: até lá, a soma está completa.
        const int64_t ready = index + 1 < chunks ? stride : totalFrames - offset;
        for (int s = 0; s < kSources; ++s) {
            for (int64_t j = 0; j < ready; ++j) {
                const double wsum = sumWeight[static_cast<size_t>(j)];
                for (int c = 0; c < 2; ++c) {
                    const double v = acc[(static_cast<size_t>(s) * 2 + static_cast<size_t>(c)) * kSegment + static_cast<size_t>(j)];
                    outBlock[2 * static_cast<size_t>(j) + static_cast<size_t>(c)] = static_cast<float>(v / wsum * std + mean);
                }
            }
            if (!write(s, outBlock.data(), static_cast<int32_t>(ready))) return Result::WriteFailed;
        }
        if (index + 1 < chunks) {
            const size_t keep = static_cast<size_t>(kSegment - stride);
            for (size_t row = 0; row < static_cast<size_t>(kSources) * 2; ++row) {
                double* r = acc.data() + row * kSegment;
                std::memmove(r, r + stride, keep * sizeof(double));
                std::fill(r + keep, r + kSegment, 0.0);
            }
            std::memmove(sumWeight.data(), sumWeight.data() + stride, keep * sizeof(double));
            std::fill(sumWeight.begin() + static_cast<std::ptrdiff_t>(keep), sumWeight.end(), 0.0);
        }
        if (progress && !progress(static_cast<double>(index + 1) / static_cast<double>(chunks))) return Result::Cancelled;
    }
    return Result::Ok;
}

}  // namespace separator
}  // namespace trakvion
