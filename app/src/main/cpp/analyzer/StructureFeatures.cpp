#include "analyzer/StructureFeatures.h"

#include <algorithm>
#include <cmath>
#include <complex>

#include "third_party/signalsmith/signalsmith-linear/fft.h"

namespace trakvion {
namespace analyzer {

namespace {

constexpr int kBins = kFrameSize / 2;  // 1024 (sem Nyquist)

// madmom.audio.filters: log_frequencies + frequencies2bins(unique) + TriangularFilter(norm) + Filterbank.
struct Filterbank {
    int bands = 0;
    // Por banda: primeiro bin e os pesos (float32, como o madmom).
    std::vector<int> start;
    std::vector<std::vector<float>> weights;

    Filterbank() {
        const double fmin = 30.0, fmax = 17000.0, fref = 440.0;
        const int perOctave = 12;
        const double left = std::floor(std::log2(fmin / fref) * perOctave);
        const double right = std::ceil(std::log2(fmax / fref) * perOctave);
        std::vector<double> freqs;
        for (double i = left; i < right; i += 1.0) {
            const double f = fref * std::pow(2.0, i / perOctave);
            if (f >= fmin && f <= fmax) freqs.push_back(f);  // searchsorted(fmin) e searchsorted(fmax, 'right')
        }
        // Frequência de cada bin: np.fft.fftfreq(2048, 1 / 44100)[:1024] = k * 44100 / 2048.
        std::vector<double> binFreq(kBins);
        for (int k = 0; k < kBins; ++k) binFreq[static_cast<size_t>(k)] = k * (static_cast<double>(kSampleRate) / kFrameSize);
        std::vector<int> bins;
        for (double f : freqs) {
            int idx = static_cast<int>(std::lower_bound(binFreq.begin(), binFreq.end(), f) - binFreq.begin());
            idx = std::min(std::max(idx, 1), kBins - 1);
            const double l = binFreq[static_cast<size_t>(idx - 1)], r = binFreq[static_cast<size_t>(idx)];
            if (f - l < r - f) --idx;
            if (bins.empty() || bins.back() != idx) bins.push_back(idx);  // np.unique (já em ordem)
        }
        bands = static_cast<int>(bins.size()) - 2;
        // Pesos densos por banda, com o máximo onde filtros se sobrepõem no mesmo bin (_put_filter).
        std::vector<std::vector<float>> dense(static_cast<size_t>(bands), std::vector<float>(kBins, 0.0f));
        for (int b = 0; b < bands; ++b) {
            int s = bins[static_cast<size_t>(b)], c = bins[static_cast<size_t>(b) + 1], e = bins[static_cast<size_t>(b) + 2];
            if (e - s < 2) { c = s; e = s + 1; }
            const int cc = c - s, len = e - s;
            std::vector<float> data(static_cast<size_t>(len));
            // np.linspace(0, 1, cc, endpoint=False) e np.linspace(1, 0, len - cc, endpoint=False), em float64.
            for (int i = 0; i < cc; ++i) data[static_cast<size_t>(i)] = static_cast<float>(i * (1.0 / cc));
            const int down = len - cc;
            for (int i = 0; i < down; ++i) data[static_cast<size_t>(cc + i)] = static_cast<float>(1.0 + i * (-1.0 / down));
            float sum = 0.0f;
            for (float v : data) sum += v;
            for (float& v : data) v /= sum;
            for (int i = 0; i < len && s + i < kBins; ++i) {
                float& slot = dense[static_cast<size_t>(b)][static_cast<size_t>(s + i)];
                slot = std::max(slot, data[static_cast<size_t>(i)]);
            }
        }
        for (int b = 0; b < bands; ++b) {
            const auto& d = dense[static_cast<size_t>(b)];
            int first = 0;
            while (first < kBins && d[static_cast<size_t>(first)] == 0.0f) ++first;
            int last = kBins - 1;
            while (last >= first && d[static_cast<size_t>(last)] == 0.0f) --last;
            start.push_back(first);
            weights.emplace_back(d.begin() + first, d.begin() + std::max(first, last + 1));
        }
    }
};

const Filterbank& filterbank() {
    static const Filterbank fb;
    return fb;
}

const std::vector<double>& window() {
    // np.hanning(2048): simétrica.
    static const std::vector<double> w = [] {
        std::vector<double> v(kFrameSize);
        for (int n = 0; n < kFrameSize; ++n) v[static_cast<size_t>(n)] = 0.5 - 0.5 * std::cos(2.0 * M_PI * n / (kFrameSize - 1));
        return v;
    }();
    return w;
}

}  // namespace

int numBands() { return filterbank().bands; }

int64_t numFrames(int64_t samples) { return (samples + kHopSize - 1) / kHopSize; }

void spectrogram(const float* mono, int64_t samples, std::vector<float>& out) {
    const Filterbank& fb = filterbank();
    const auto& w = window();
    const int64_t frames = numFrames(samples);
    out.assign(static_cast<size_t>(frames) * fb.bands, 0.0f);
    signalsmith::linear::Pow2FFT<double> fft(kFrameSize);
    std::vector<std::complex<double>> time(kFrameSize), freq(kFrameSize);
    std::vector<float> magA(kBins), magB(kBins);
    auto sample = [&](int64_t i) { return (i >= 0 && i < samples) ? static_cast<double>(mono[i]) : 0.0; };
    // Dois quadros por FFT complexa (A na parte real, B na imaginária).
    for (int64_t f = 0; f < frames; f += 2) {
        const bool hasB = f + 1 < frames;
        const int64_t a0 = f * kHopSize - kFrameSize / 2;  // ref_sample - frame_size // 2 (origin 0)
        const int64_t b0 = (f + 1) * kHopSize - kFrameSize / 2;
        for (int n = 0; n < kFrameSize; ++n) {
            const double wn = w[static_cast<size_t>(n)];
            time[static_cast<size_t>(n)] = {sample(a0 + n) * wn, hasB ? sample(b0 + n) * wn : 0.0};
        }
        fft.fft(time.data(), freq.data());
        for (int k = 0; k < kBins; ++k) {
            const auto x = freq[static_cast<size_t>(k)];
            const auto y = std::conj(freq[static_cast<size_t>((kFrameSize - k) % kFrameSize)]);
            // STFT em complex64 no madmom: módulo em float.
            magA[static_cast<size_t>(k)] = static_cast<float>(std::abs((x + y) * 0.5));
            magB[static_cast<size_t>(k)] = static_cast<float>(std::abs((x - y) * std::complex<double>(0.0, -0.5)));
        }
        for (int q = 0; q < (hasB ? 2 : 1); ++q) {
            const auto& mag = q == 0 ? magA : magB;
            float* row = out.data() + static_cast<size_t>(f + q) * fb.bands;
            for (int b = 0; b < fb.bands; ++b) {
                const auto& wts = fb.weights[static_cast<size_t>(b)];
                const int s = fb.start[static_cast<size_t>(b)];
                float acc = 0.0f;
                for (size_t i = 0; i < wts.size(); ++i) acc += mag[static_cast<size_t>(s) + i] * wts[i];
                row[b] = std::log10(acc + 1.0f);
            }
        }
    }
}

}  // namespace analyzer
}  // namespace trakvion
