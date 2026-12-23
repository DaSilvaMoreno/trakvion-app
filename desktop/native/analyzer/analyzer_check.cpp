// Conferência da análise de estrutura em C++ contra a prova de conceito (tools/allin1-poc), fora do app:
//  1. espectrograma (StructureFeatures) x madmom portado (results/<música>.spec.npy);
//  2. rede (OnnxModel com os membros do modelo, um por vez, média dos logits, como o app) sobre esse espectrograma x
//     saídas do PyTorch (<música>.logits.bin). Mostra também o pico de RAM do processo.
// Os stems são os WAV 16 bits da prova de conceito; o mono segue o madmom (média truncada em int16).
//
//   analyzer_check <pasta das DLLs> <modelo.onnx ou pasta com allin1_dobra*.onnx> <pasta dos stems> <spec.npy> <logits.bin> [cpu]

#include <windows.h>
#include <psapi.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <filesystem>
#include <string>
#include <vector>

#include "analyzer/OnnxModel.h"
#include "analyzer/StructureFeatures.h"

using namespace trakvion::analyzer;

namespace {

bool readInt16Mono(const std::string& path, std::vector<float>& mono) {
    FILE* f = std::fopen(path.c_str(), "rb");
    if (!f) return false;
    char head[12];
    std::fread(head, 1, 12, f);
    uint16_t channels = 0;
    for (;;) {
        char id[4];
        uint32_t size = 0;
        if (std::fread(id, 1, 4, f) != 4 || std::fread(&size, 4, 1, f) != 1) { std::fclose(f); return false; }
        if (std::memcmp(id, "fmt ", 4) == 0) {
            std::vector<uint8_t> fmt(size);
            std::fread(fmt.data(), 1, size, f);
            std::memcpy(&channels, &fmt[2], 2);
        } else if (std::memcmp(id, "data", 4) == 0) {
            std::vector<int16_t> pcm(size / 2);
            std::fread(pcm.data(), 2, pcm.size(), f);
            std::fclose(f);
            const size_t frames = pcm.size() / channels;
            mono.resize(frames);
            for (size_t i = 0; i < frames; ++i) {
                // np.mean(int16, axis=-1).astype(int16): média em float64, truncada.
                const double m = channels == 1 ? pcm[i] : (static_cast<double>(pcm[2 * i]) + pcm[2 * i + 1]) / 2.0;
                mono[i] = static_cast<float>(static_cast<int16_t>(m)) / 32767.0f;
            }
            return true;
        } else {
            std::fseek(f, static_cast<long>(size + (size & 1)), SEEK_CUR);
        }
    }
}

bool readNpy(const std::string& path, std::vector<float>& data) {
    FILE* f = std::fopen(path.c_str(), "rb");
    if (!f) return false;
    char magic[8];
    std::fread(magic, 1, 8, f);
    uint16_t headerLen = 0;
    std::fread(&headerLen, 2, 1, f);
    std::fseek(f, headerLen, SEEK_CUR);
    std::fseek(f, 0, SEEK_END);
    const long end = std::ftell(f);
    std::fseek(f, 10 + headerLen, SEEK_SET);
    data.resize(static_cast<size_t>(end - 10 - headerLen) / 4);
    std::fread(data.data(), 4, data.size(), f);
    std::fclose(f);
    return true;
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 6) {
        std::printf("uso: analyzer_check <pasta DLLs> <modelo.onnx | pasta> <stems> <spec.npy> <logits.bin> [cpu]\n");
        return 2;
    }
    const char* names[kStems] = {"bass", "drums", "other", "vocals"};
    std::vector<float> ref;
    if (!readNpy(argv[4], ref)) { std::printf("spec.npy ilegível\n"); return 1; }
    const int bands = numBands();
    std::vector<float> input;
    int64_t frames = 0;
    double specErr = 0;
    for (int s = 0; s < kStems; ++s) {
        std::vector<float> mono, spec;
        if (!readInt16Mono(std::string(argv[3]) + "/" + names[s] + ".wav", mono)) { std::printf("stem ilegível\n"); return 1; }
        spectrogram(mono.data(), static_cast<int64_t>(mono.size()), spec);
        frames = static_cast<int64_t>(spec.size() / bands);
        const float* r = ref.data() + static_cast<size_t>(s) * spec.size();
        for (size_t i = 0; i < spec.size(); ++i) specErr = std::max(specErr, static_cast<double>(std::fabs(spec[i] - r[i])));
        input.insert(input.end(), spec.begin(), spec.end());
    }
    std::printf("bandas %d, quadros %lld, espectrograma: maior diferença %.3g (de valores até ~3)\n", bands,
                static_cast<long long>(frames), specErr);

    std::vector<std::string> models;
    if (std::filesystem::is_directory(argv[2])) {
        for (auto& e : std::filesystem::directory_iterator(argv[2])) {
            const std::string name = e.path().filename().string();
            if (name.rfind("allin1_dobra", 0) == 0 && e.path().extension() == ".onnx") models.push_back(e.path().string());
        }
        std::sort(models.begin(), models.end());
    } else {
        models.push_back(argv[2]);
    }
    if (models.empty()) { std::printf("nenhum modelo em %s\n", argv[2]); return 1; }

    std::string error;
    const bool gpu = !(argc > 6 && std::strcmp(argv[6], "cpu") == 0);
    using sec = std::chrono::duration<double>;
    double opened = 0, ran = 0;
    bool usedGpu = true;
    Tensor in{{1, kStems, frames, bands}, input};
    std::vector<Tensor> outs;  // soma dos membros, dividida no fim (mesma conta de analyzer_jni.cpp)
    for (size_t m = 0; m < models.size(); ++m) {
        auto t0 = std::chrono::steady_clock::now();
        auto model = OnnxModel::open(std::string(argv[1]) + "\\onnxruntime.dll", models[m], nullptr, 0, gpu, error);
        if (!model) { std::printf("modelo %s: %s\n", models[m].c_str(), error.c_str()); return 1; }
        auto t1 = std::chrono::steady_clock::now();
        std::vector<Tensor> member;
        if (!model->run("spec", in, {"beat", "downbeat", "section", "function"}, member, error)) {
            std::printf("rodar %s: %s\n", models[m].c_str(), error.c_str());
            return 1;
        }
        auto t2 = std::chrono::steady_clock::now();
        usedGpu = usedGpu && model->usingGpu();
        model.reset();
        opened += sec(t1 - t0).count();
        ran += sec(t2 - t1).count();
        if (m == 0) { outs = std::move(member); continue; }
        for (size_t k = 0; k < outs.size(); ++k) {
            for (size_t i = 0; i < outs[k].data.size(); ++i) outs[k].data[i] += member[k].data[i];
        }
    }
    for (auto& o : outs) {
        for (float& v : o.data) v /= static_cast<float>(models.size());
    }
    PROCESS_MEMORY_COUNTERS counters{};
    GetProcessMemoryInfo(GetCurrentProcess(), &counters, sizeof(counters));
    FILE* f = std::fopen(argv[5], "rb");
    int32_t t = 0;
    std::fread(&t, 4, 1, f);
    std::vector<float> logits(static_cast<size_t>(t) * 13);
    std::fread(logits.data(), 4, logits.size(), f);
    std::fclose(f);
    double err = 0;
    size_t off = 0;
    for (auto& o : outs) {
        for (size_t i = 0; i < o.data.size(); ++i) err = std::max(err, static_cast<double>(std::fabs(o.data[i] - logits[off + i])));
        off += o.data.size();
    }
    std::printf("%s, %zu arquivo(s): abrir %.1f s, rodar %.1f s, pico de RAM %.0f MB; saídas (T=%d): maior diferença x PyTorch %.3g\n",
                usedGpu ? "GPU (DirectML)" : "CPU", models.size(), opened, ran,
                static_cast<double>(counters.PeakWorkingSetSize) / 1048576.0, t, err);
    return 0;
}
