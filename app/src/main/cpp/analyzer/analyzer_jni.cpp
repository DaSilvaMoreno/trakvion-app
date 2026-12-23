// Ponte JNI da análise de estrutura (com.matheus.trakvion.analysis.NativeStructureBridge): lê os 4 stems (WAV),
// calcula o espectrograma de cada um (StructureFeatures) e roda o modelo ONNX (OnnxModel). Devolve as saídas da
// rede; o pós-processamento (batidas, seções) é em Kotlin (analysis/StructurePostprocessor.kt).
//
// O modelo pode vir em vários arquivos (os membros de um ensemble, ex.: os 8 do All-In-One): cada um é aberto,
// rodado e fechado, um por vez, e a saída é a média dos logits, a mesma conta do ensemble num arquivo só. Um
// por vez porque abrir o ensemble inteiro num grafo só levava ~9 min (planejador de memória do ONNX Runtime) e
// manter os 8 abertos esgota a memória da placa de vídeo. Nada fica em cache entre análises.

#include <jni.h>

#ifdef _WIN32
#include <windows.h>
#else
#include <sys/mman.h>
#include <unistd.h>
#endif

#include <cstdio>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "analyzer/OnnxModel.h"
#include "analyzer/StructureFeatures.h"

using namespace trakvion::analyzer;

namespace {

std::string utf8(JNIEnv* env, jstring s) {
    const char* chars = env->GetStringUTFChars(s, nullptr);
    std::string out(chars);
    env->ReleaseStringUTFChars(s, chars);
    return out;
}

FILE* openForRead(const std::string& path) {
#ifdef _WIN32
    const int n = MultiByteToWideChar(CP_UTF8, 0, path.data(), static_cast<int>(path.size()), nullptr, 0);
    std::wstring w(static_cast<size_t>(n), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, path.data(), static_cast<int>(path.size()), &w[0], n);
    return _wfopen(w.c_str(), L"rb");
#else
    return std::fopen(path.c_str(), "rb");
#endif
}

// WAV PCM (16, 24 ou 32 bits inteiros, ou float 32) a 44,1 kHz, mono ou estéreo -> mono em [-1, 1].
bool readWavMono(const std::string& path, std::vector<float>& mono, std::string& error) {
    std::unique_ptr<FILE, int (*)(FILE*)> f(openForRead(path), &std::fclose);
    if (!f) { error = "stem não encontrado"; return false; }
    char riff[12];
    if (std::fread(riff, 1, 12, f.get()) != 12 || std::memcmp(riff, "RIFF", 4) != 0 || std::memcmp(riff + 8, "WAVE", 4) != 0) {
        error = "stem não é WAV"; return false;
    }
    uint16_t format = 0, channels = 0, bits = 0;
    uint32_t rate = 0;
    for (;;) {
        char id[4];
        uint32_t size = 0;
        if (std::fread(id, 1, 4, f.get()) != 4 || std::fread(&size, 4, 1, f.get()) != 1) { error = "WAV sem dados"; return false; }
        if (std::memcmp(id, "fmt ", 4) == 0) {
            std::vector<uint8_t> fmt(size);
            if (std::fread(fmt.data(), 1, size, f.get()) != size || size < 16) { error = "WAV inválido"; return false; }
            std::memcpy(&format, &fmt[0], 2); std::memcpy(&channels, &fmt[2], 2);
            std::memcpy(&rate, &fmt[4], 4); std::memcpy(&bits, &fmt[14], 2);
            if (format == 0xFFFE && size >= 26) std::memcpy(&format, &fmt[24], 2);  // WAVE_FORMAT_EXTENSIBLE
        } else if (std::memcmp(id, "data", 4) == 0) {
            if (rate != static_cast<uint32_t>(kSampleRate) || channels < 1 || channels > 2 ||
                !((format == 1 && (bits == 16 || bits == 24 || bits == 32)) || (format == 3 && bits == 32))) {
                error = "stem em formato não suportado"; return false;
            }
            const size_t bytesPer = bits / 8, frame = bytesPer * channels;
            const size_t frames = size / frame;
            std::vector<uint8_t> raw(frames * frame);
            if (std::fread(raw.data(), 1, raw.size(), f.get()) != raw.size()) { error = "stem incompleto"; return false; }
            mono.resize(frames);
            auto sample = [&](const uint8_t* p) -> float {
                if (format == 3) { float v; std::memcpy(&v, p, 4); return v; }
                if (bits == 16) { int16_t v; std::memcpy(&v, p, 2); return v / 32768.0f; }
                if (bits == 24) {
                    const uint32_t u = (static_cast<uint32_t>(p[0]) << 8) | (static_cast<uint32_t>(p[1]) << 16) |
                                       (static_cast<uint32_t>(p[2]) << 24);
                    return static_cast<float>(static_cast<int32_t>(u) >> 8) / 8388608.0f;
                }
                int32_t v; std::memcpy(&v, p, 4); return static_cast<float>(v / 2147483648.0);
            };
            for (size_t i = 0; i < frames; ++i) {
                const uint8_t* p = raw.data() + i * frame;
                mono[i] = channels == 1 ? sample(p) : 0.5f * (sample(p) + sample(p + bytesPer));
            }
            return true;
        } else {
            std::fseek(f.get(), static_cast<long>(size + (size & 1)), SEEK_CUR);
        }
    }
}

std::mutex modelLock;  // um modelo aberto por vez no processo

std::unique_ptr<OnnxModel> openModel(const std::string& library, const std::string& modelPath, int modelFd,
                                     int64_t offset, int64_t length, bool useGpu, std::string& error) {
    const void* data = nullptr;
    size_t size = 0;
#ifndef _WIN32
    void* mapped = nullptr;
    size_t mappedSize = 0;
    if (modelFd >= 0) {
        const int64_t page = sysconf(_SC_PAGESIZE);
        const int64_t start = offset / page * page;
        mappedSize = static_cast<size_t>(offset - start + length);
        mapped = mmap(nullptr, mappedSize, PROT_READ, MAP_PRIVATE, modelFd, static_cast<off_t>(start));
        if (mapped == MAP_FAILED) { error = "não deu para ler o modelo"; return nullptr; }
        data = static_cast<const uint8_t*>(mapped) + (offset - start);
        size = static_cast<size_t>(length);
    }
#else
    (void)modelFd; (void)offset; (void)length;
#endif
    auto model = OnnxModel::open(library, modelPath, data, size, useGpu, error);
#ifndef _WIN32
    if (mapped != nullptr) munmap(mapped, mappedSize);
#endif
    return model;
}

}  // namespace

extern "C" {

// `modelPaths`/`modelFds`/`modelOffsets`/`modelLengths`: um item por membro do modelo (fd < 0: usa o caminho).
// `stemPaths`: baixo, bateria, outros, vocais (WAV 44,1 kHz). Devolve [T, beat[T], downbeat[T], section[T],
// function[labels][T]] (média dos membros) ou nulo (motivo em info[0]); `info[0]` recebe "gpu" ou "cpu".
JNIEXPORT jfloatArray JNICALL
Java_com_matheus_trakvion_analysis_NativeStructureBridge_analyze(
        JNIEnv* env, jclass, jstring library, jobjectArray modelPaths, jintArray modelFds, jlongArray modelOffsets,
        jlongArray modelLengths, jboolean useGpu, jobjectArray stemPaths, jobjectArray info) {
    auto fail = [&](const std::string& message) -> jfloatArray {
        env->SetObjectArrayElement(info, 0, env->NewStringUTF(message.c_str()));
        return nullptr;
    };
    if (env->GetArrayLength(stemPaths) != kStems) return fail("são 4 stems");
    const jsize members = env->GetArrayLength(modelPaths);
    if (members < 1 || env->GetArrayLength(modelFds) != members || env->GetArrayLength(modelOffsets) != members ||
        env->GetArrayLength(modelLengths) != members) {
        return fail("lista de modelos inválida");
    }
    std::vector<jint> fds(static_cast<size_t>(members));
    std::vector<jlong> offsets(static_cast<size_t>(members)), lengths(static_cast<size_t>(members));
    env->GetIntArrayRegion(modelFds, 0, members, fds.data());
    env->GetLongArrayRegion(modelOffsets, 0, members, offsets.data());
    env->GetLongArrayRegion(modelLengths, 0, members, lengths.data());
    const int bands = numBands();
    std::vector<std::vector<float>> specs(kStems);
    int64_t frames = -1;
    for (int s = 0; s < kStems; ++s) {
        auto path = static_cast<jstring>(env->GetObjectArrayElement(stemPaths, s));
        std::vector<float> mono;
        std::string error;
        const bool read = readWavMono(utf8(env, path), mono, error);
        env->DeleteLocalRef(path);
        if (!read) return fail(error);
        spectrogram(mono.data(), static_cast<int64_t>(mono.size()), specs[static_cast<size_t>(s)]);
        const int64_t f = static_cast<int64_t>(specs[static_cast<size_t>(s)].size() / bands);
        frames = frames < 0 ? f : std::min(frames, f);  // stems da mesma separação: mesmo tamanho
    }
    if (frames <= 0) return fail("faixa vazia");
    Tensor input;
    input.shape = {1, kStems, frames, bands};
    input.data.resize(static_cast<size_t>(kStems * frames * bands));
    for (int s = 0; s < kStems; ++s) {
        std::copy(specs[static_cast<size_t>(s)].begin(), specs[static_cast<size_t>(s)].begin() + frames * bands,
                  input.data.begin() + static_cast<size_t>(s) * frames * bands);
        std::vector<float>().swap(specs[static_cast<size_t>(s)]);
    }

    const std::string runtime = utf8(env, library);
    const size_t t = static_cast<size_t>(frames);
    std::vector<float> packed;  // [T, soma de beat, downbeat, section, function], dividida por membros no fim
    bool gpu = true;
    std::lock_guard<std::mutex> lock(modelLock);
    for (jsize m = 0; m < members; ++m) {
        auto path = static_cast<jstring>(env->GetObjectArrayElement(modelPaths, m));
        const std::string modelPath = utf8(env, path);
        env->DeleteLocalRef(path);
        std::string error;
        const size_t i = static_cast<size_t>(m);
        auto model = openModel(runtime, modelPath, fds[i], lengths[i] > 0 ? offsets[i] : 0, lengths[i], useGpu, error);
        if (!model) return fail("modelo: " + error);
        std::vector<Tensor> outs;
        if (!model->run("spec", input, {"beat", "downbeat", "section", "function"}, outs, error)) {
            return fail("modelo: " + error);
        }
        gpu = gpu && model->usingGpu();
        model.reset();  // libera a sessão (e a memória da placa) antes do próximo membro
        if (outs[0].data.size() != t || outs[1].data.size() != t || outs[2].data.size() != t ||
            outs[3].data.size() % t != 0) {
            return fail("saída do modelo com tamanho inesperado");
        }
        if (m == 0) {
            packed.reserve(1 + 3 * t + outs[3].data.size());
            packed.push_back(static_cast<float>(frames));
            for (auto& o : outs) packed.insert(packed.end(), o.data.begin(), o.data.end());
            continue;
        }
        if (packed.size() != 1 + 3 * t + outs[3].data.size()) return fail("membros do modelo com saídas diferentes");
        size_t at = 1;
        for (auto& o : outs) {
            for (float v : o.data) packed[at++] += v;
        }
    }
    for (size_t i = 1; i < packed.size(); ++i) packed[i] /= static_cast<float>(members);
    env->SetObjectArrayElement(info, 0, env->NewStringUTF(gpu ? "gpu" : "cpu"));
    jfloatArray result = env->NewFloatArray(static_cast<jsize>(packed.size()));
    if (result != nullptr) env->SetFloatArrayRegion(result, 0, static_cast<jsize>(packed.size()), packed.data());
    return result;
}

}  // extern "C"
