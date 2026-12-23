#include "guide/GuideAudio.h"

#ifdef _WIN32
#include <windows.h>
#else
#include <unistd.h>
#endif

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>

#define MINIMP3_IMPLEMENTATION
#define MINIMP3_FLOAT_OUTPUT
#include "third_party/minimp3/minimp3_ex.h"

namespace trakvion {
namespace guide {

namespace {

constexpr double kPi = 3.14159265358979323846;

uint16_t u16(const uint8_t* p) { return static_cast<uint16_t>(p[0] | (p[1] << 8)); }
uint32_t u32(const uint8_t* p) { return static_cast<uint32_t>(p[0] | (p[1] << 8) | (p[2] << 16)) | (static_cast<uint32_t>(p[3]) << 24); }

bool decodeWav(const std::vector<uint8_t>& b, std::vector<float>& mono, int& rate, std::string& error) {
    uint16_t format = 0, channels = 0, bits = 0;
    uint32_t sampleRate = 0;
    size_t pos = 12;
    while (pos + 8 <= b.size()) {
        const uint8_t* id = &b[pos];
        const uint32_t size = u32(&b[pos + 4]);
        const size_t body = pos + 8;
        if (std::memcmp(id, "fmt ", 4) == 0 && size >= 16 && body + size <= b.size()) {
            format = u16(&b[body]);
            channels = u16(&b[body + 2]);
            sampleRate = u32(&b[body + 4]);
            bits = u16(&b[body + 14]);
            if (format == 0xFFFE && size >= 26) format = u16(&b[body + 24]);  // WAVE_FORMAT_EXTENSIBLE
        } else if (std::memcmp(id, "data", 4) == 0) {
            if (channels == 0 || sampleRate == 0) { error = "WAV sem formato"; return false; }
            if (!((format == 1 && (bits == 16 || bits == 24 || bits == 32)) || (format == 3 && bits == 32))) {
                error = "WAV em formato não suportado"; return false;
            }
            const size_t bytesPer = bits / 8, frameBytes = bytesPer * channels;
            const size_t dataBytes = std::min<size_t>(size, b.size() - body);
            const size_t frames = dataBytes / frameBytes;
            mono.resize(frames);
            for (size_t i = 0; i < frames; ++i) {
                double sum = 0;
                for (uint16_t c = 0; c < channels; ++c) {
                    const uint8_t* p = &b[body + i * frameBytes + c * bytesPer];
                    float v;
                    if (format == 3) std::memcpy(&v, p, 4);
                    else if (bits == 16) v = static_cast<int16_t>(u16(p)) / 32768.0f;
                    else if (bits == 24) v = static_cast<float>(static_cast<int32_t>((p[0] << 8) | (p[1] << 16) | (p[2] << 24)) >> 8) / 8388608.0f;
                    else v = static_cast<float>(static_cast<int32_t>(u32(p)) / 2147483648.0);
                    sum += v;
                }
                mono[i] = static_cast<float>(sum / channels);
            }
            rate = static_cast<int>(sampleRate);
            return true;
        }
        pos = body + size + (size & 1);
    }
    error = "WAV sem dados";
    return false;
}

bool decodeMp3(const std::vector<uint8_t>& b, std::vector<float>& mono, int& rate, std::string& error) {
    mp3dec_t dec;
    mp3dec_file_info_t info{};
    if (mp3dec_load_buf(&dec, b.data(), b.size(), &info, nullptr, nullptr) != 0 || info.samples == 0 || info.channels <= 0) {
        free(info.buffer);
        error = "não deu para ler o MP3";
        return false;
    }
    const size_t frames = info.samples / static_cast<size_t>(info.channels);
    mono.resize(frames);
    for (size_t i = 0; i < frames; ++i) {
        float sum = 0;
        for (int c = 0; c < info.channels; ++c) sum += info.buffer[i * info.channels + c];
        mono[i] = sum / static_cast<float>(info.channels);
    }
    rate = info.hz;
    free(info.buffer);
    return true;
}

}  // namespace

bool readFileBytes(const std::string& path, int fd, int64_t offset, int64_t length, std::vector<uint8_t>& out, std::string& error) {
    if (fd >= 0) {
#ifdef _WIN32
        error = "fd não suportado no Windows";
        return false;
#else
        out.resize(static_cast<size_t>(length));
        int64_t done = 0;
        while (done < length) {
            const ssize_t n = pread(fd, out.data() + done, static_cast<size_t>(length - done), static_cast<off_t>(offset + done));
            if (n <= 0) { error = "erro ao ler o arquivo"; return false; }
            done += n;
        }
        return true;
#endif
    }
#ifdef _WIN32
    const int n = MultiByteToWideChar(CP_UTF8, 0, path.c_str(), -1, nullptr, 0);
    std::wstring wpath(static_cast<size_t>(n), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, path.c_str(), -1, &wpath[0], n);
    FILE* f = _wfopen(wpath.c_str(), L"rb");
#else
    FILE* f = std::fopen(path.c_str(), "rb");
#endif
    if (!f) { error = "não deu para abrir o arquivo"; return false; }
    std::fseek(f, 0, SEEK_END);
    const long size = std::ftell(f);
    std::fseek(f, 0, SEEK_SET);
    out.resize(size > 0 ? static_cast<size_t>(size) : 0);
    const size_t read = out.empty() ? 0 : std::fread(out.data(), 1, out.size(), f);
    std::fclose(f);
    if (read != out.size() || out.empty()) { error = "erro ao ler o arquivo"; return false; }
    return true;
}

std::vector<float> resample(const std::vector<float>& in, int fromRate, int toRate) {
    if (fromRate == toRate) return in;
    const double ratio = static_cast<double>(fromRate) / toRate;
    const double cutoff = std::min(1.0, 1.0 / ratio) * 0.95;  // fração de Nyquist da entrada
    constexpr int kHalf = 16;                                  // taps de cada lado (na taxa de saída)
    const int half = static_cast<int>(std::ceil(kHalf / cutoff));
    // Filtro tabelado em kPhases posições fracionárias (sem seno/cosseno por amostra), normalizado por fase.
    constexpr int kPhases = 512;
    const int taps = 2 * half;
    std::vector<float> table(static_cast<size_t>(kPhases) * taps);
    for (int ph = 0; ph < kPhases; ++ph) {
        const double frac = static_cast<double>(ph) / kPhases;
        double norm = 0;
        for (int j = 0; j < taps; ++j) {
            const double x = frac + half - 1 - j;  // distância de t à amostra center - half + 1 + j
            const double s = x == 0 ? 1.0 : std::sin(kPi * cutoff * x) / (kPi * cutoff * x);
            const double w = 0.5 * (1 + std::cos(kPi * x / half));  // Hann
            table[static_cast<size_t>(ph) * taps + j] = static_cast<float>(s * w);
            norm += s * w;
        }
        for (int j = 0; j < taps; ++j) table[static_cast<size_t>(ph) * taps + j] /= static_cast<float>(norm);
    }
    const size_t outFrames = static_cast<size_t>(std::floor(in.size() / ratio));
    const long size = static_cast<long>(in.size());
    std::vector<float> out(outFrames);
    for (size_t n = 0; n < outFrames; ++n) {
        const double t = n * ratio;
        const long center = static_cast<long>(std::floor(t));
        const int ph = std::min(kPhases - 1, static_cast<int>((t - center) * kPhases));
        const float* h = &table[static_cast<size_t>(ph) * taps];
        const long first = center - half + 1;
        float sum = 0;
        if (first >= 0 && first + taps <= size) {
            const float* x = &in[static_cast<size_t>(first)];
            for (int j = 0; j < taps; ++j) sum += x[j] * h[j];
        } else {
            for (int j = 0; j < taps; ++j) {
                const long k = first + j;
                if (k >= 0 && k < size) sum += in[static_cast<size_t>(k)] * h[j];
            }
        }
        out[n] = sum;
    }
    return out;
}

bool decodeToMono16k(const std::vector<uint8_t>& bytes, std::vector<float>& out, int64_t& durationMs, std::string& error) {
    std::vector<float> mono;
    int rate = 0;
    const bool wav = bytes.size() >= 12 && std::memcmp(bytes.data(), "RIFF", 4) == 0 && std::memcmp(bytes.data() + 8, "WAVE", 4) == 0;
    if (!(wav ? decodeWav(bytes, mono, rate, error) : decodeMp3(bytes, mono, rate, error))) return false;
    if (rate <= 0) { error = "taxa de amostragem inválida"; return false; }
    durationMs = static_cast<int64_t>(mono.size()) * 1000 / rate;
    out = resample(mono, rate, kSampleRate);
    return true;
}

}  // namespace guide
}  // namespace trakvion
