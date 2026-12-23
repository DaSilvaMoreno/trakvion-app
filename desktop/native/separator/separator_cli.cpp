// Teste do separador sem o app: separa um WAV estéreo de 44,1 kHz (16 bits ou float) em 4 WAVs float.
//   separator_cli.exe <pasta das DLLs> <modelo.onnx> <entrada.wav> <saída (prefixo)> [cpu]
// Compare com o Demucs oficial em separator/tools/check_onnx.py --save.

#include <windows.h>

#include <chrono>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include "separator/OrtBackend.h"

using namespace trakvion::separator;

namespace {

bool readWav(const char* path, std::vector<float>& stereo) {
    FILE* f = std::fopen(path, "rb");
    if (f == nullptr) return false;
    std::vector<uint8_t> data;
    uint8_t buf[1 << 16];
    size_t n;
    while ((n = std::fread(buf, 1, sizeof(buf), f)) > 0) data.insert(data.end(), buf, buf + n);
    std::fclose(f);
    if (data.size() < 12 || std::memcmp(data.data(), "RIFF", 4) != 0) return false;
    int format = 0, channels = 0, bits = 0;
    size_t pos = 12;
    while (pos + 8 <= data.size()) {
        uint32_t size;
        std::memcpy(&size, data.data() + pos + 4, 4);
        if (std::memcmp(data.data() + pos, "fmt ", 4) == 0) {
            format = data[pos + 8] | (data[pos + 9] << 8);
            channels = data[pos + 10] | (data[pos + 11] << 8);
            bits = data[pos + 22] | (data[pos + 23] << 8);
        } else if (std::memcmp(data.data() + pos, "data", 4) == 0) {
            const uint8_t* p = data.data() + pos + 8;
            const size_t frames = size / static_cast<size_t>(channels * bits / 8);
            stereo.resize(2 * frames);
            for (size_t i = 0; i < frames; ++i) {
                for (int c = 0; c < 2; ++c) {
                    const int src = channels == 1 ? 0 : c;
                    const uint8_t* s = p + (i * static_cast<size_t>(channels) + static_cast<size_t>(src)) * static_cast<size_t>(bits / 8);
                    float v;
                    if (format == 3 && bits == 32) {
                        std::memcpy(&v, s, 4);
                    } else {
                        int16_t x;
                        std::memcpy(&x, s, 2);
                        v = x / 32768.0f;
                    }
                    stereo[2 * i + static_cast<size_t>(c)] = v;
                }
            }
            return true;
        }
        pos += 8 + size + (size & 1);
    }
    return false;
}

void writeWav(const std::string& path, const std::vector<float>& stereo) {
    FILE* f = std::fopen(path.c_str(), "wb");
    const uint32_t bytes = static_cast<uint32_t>(stereo.size() * 4);
    auto u32 = [&](uint32_t v) { std::fwrite(&v, 4, 1, f); };
    auto u16 = [&](uint16_t v) { std::fwrite(&v, 2, 1, f); };
    std::fwrite("RIFF", 1, 4, f); u32(36 + bytes); std::fwrite("WAVEfmt ", 1, 8, f);
    u32(16); u16(3); u16(2); u32(kSampleRate); u32(kSampleRate * 8); u16(8); u16(32);
    std::fwrite("data", 1, 4, f); u32(bytes);
    std::fwrite(stereo.data(), 4, stereo.size(), f);
    std::fclose(f);
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 5) {
        std::printf("uso: separator_cli <pasta DLLs> <modelo.onnx> <entrada.wav> <saída> [cpu]\n");
        return 2;
    }
    std::vector<float> input;
    if (!readWav(argv[3], input)) {
        std::printf("WAV ilegível\n");
        return 1;
    }
    const int64_t frames = static_cast<int64_t>(input.size() / 2);
    std::string error;
    const bool gpu = !(argc > 5 && std::strcmp(argv[5], "cpu") == 0);
    ModelSource model;
    model.path = argv[2];
    auto backend = OrtBackend::open(std::string(argv[1]) + "\\onnxruntime.dll", model, gpu, error);
    if (!backend) {
        std::printf("ONNX Runtime: %s\n", error.c_str());
        return 1;
    }
    std::printf("Backend: %s\n", backend->usingGpu() ? "GPU (DirectML)" : "CPU");
    std::vector<std::vector<float>> out(kSources);
    const auto start = std::chrono::steady_clock::now();
    const Result r = separate(
            *backend, frames,
            [&](int64_t frame, int32_t count, float* dst) {
                std::memcpy(dst, input.data() + 2 * frame, 2 * static_cast<size_t>(count) * sizeof(float));
                return true;
            },
            [&](int source, const float* stereo, int32_t count) {
                out[static_cast<size_t>(source)].insert(out[static_cast<size_t>(source)].end(), stereo, stereo + 2 * count);
                return true;
            },
            [](double p) { std::printf("\r%3.0f%%", p * 100); std::fflush(stdout); return true; }, error);
    const double secs = std::chrono::duration<double>(std::chrono::steady_clock::now() - start).count();
    std::printf("\nresultado %d (%s), %.1f s para %.1f s de áudio\n", static_cast<int>(r), error.c_str(), secs,
                static_cast<double>(frames) / kSampleRate);
    if (r != Result::Ok) return 1;
    const char* names[kSources] = {"drums", "bass", "other", "vocals"};
    for (int s = 0; s < kSources; ++s) writeWav(std::string(argv[4]) + "_" + names[s] + ".wav", out[static_cast<size_t>(s)]);
    return 0;
}
