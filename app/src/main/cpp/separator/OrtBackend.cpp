#include "separator/OrtBackend.h"

#ifdef _WIN32
#include <windows.h>
#else
#include <dlfcn.h>
#endif

#include <algorithm>
#include <thread>

#include "third_party/onnxruntime/onnxruntime_c_api.h"

// Versão da API pedida à biblioteca: a dos cabeçalhos (24), menos no Mac Intel, onde a última biblioteca publicada é a
// 1.23 (API 23; desktop/native/CMakeLists.txt). As funções usadas aqui já existem na 23, na mesma posição.
#ifndef TRAKVION_ORT_API_VERSION
#define TRAKVION_ORT_API_VERSION ORT_API_VERSION
#endif

namespace trakvion {
namespace separator {

namespace {
using GetApiBaseFn = const OrtApiBase*(ORT_API_CALL*)();

#ifdef _WIN32
// Começo do OrtDmlApi de dml_provider_factory.h (que puxa os cabeçalhos do Direct3D 12). Só a 1ª função é
// usada; a ordem dos campos é fixa na ABI do ONNX Runtime.
struct OrtDmlApi {
    OrtStatus*(ORT_API_CALL* SessionOptionsAppendExecutionProvider_DML)(OrtSessionOptions* options, int device_id);
};

std::wstring wide(const std::string& utf8) {
    const int n = MultiByteToWideChar(CP_UTF8, 0, utf8.data(), static_cast<int>(utf8.size()), nullptr, 0);
    std::wstring out(static_cast<size_t>(n), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, utf8.data(), static_cast<int>(utf8.size()), &out[0], n);
    return out;
}

void* loadLibrary(const std::string& path) {
    // LOAD_WITH_ALTERED_SEARCH_PATH: o DirectML.dll ao lado do onnxruntime.dll é achado primeiro (o do
    // Windows em System32 pode ser de outra versão).
    return LoadLibraryExW(wide(path).c_str(), nullptr, LOAD_WITH_ALTERED_SEARCH_PATH);
}

void* symbol(void* library, const char* name) {
    return reinterpret_cast<void*>(GetProcAddress(static_cast<HMODULE>(library), name));
}
#else
void* loadLibrary(const std::string& path) { return dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL); }

void* symbol(void* library, const char* name) { return dlsym(library, name); }
#endif
}  // namespace

struct OrtBackend::Impl {
    const OrtApi* api = nullptr;
    OrtEnv* env = nullptr;
    OrtSession* session = nullptr;
    OrtMemoryInfo* cpuMemory = nullptr;

    ~Impl() {
        if (api != nullptr) {
            if (session != nullptr) api->ReleaseSession(session);
            if (cpuMemory != nullptr) api->ReleaseMemoryInfo(cpuMemory);
            if (env != nullptr) api->ReleaseEnv(env);
        }
        // A biblioteca fica carregada: liberar o ONNX Runtime no meio do processo não é seguro (threads internas).
    }

    // Devolve verdadeiro se `status` é nulo (sucesso); senão guarda a mensagem e libera o status.
    bool ok(OrtStatus* status, std::string& error) {
        if (status == nullptr) return true;
        error = api->GetErrorMessage(status);
        api->ReleaseStatus(status);
        return false;
    }

    bool createSession(const ModelSource& model, bool gpu, std::string& error) {
        OrtSessionOptions* options = nullptr;
        if (!ok(api->CreateSessionOptions(&options), error)) return false;
        bool good = ok(api->SetSessionGraphOptimizationLevel(options, ORT_ENABLE_ALL), error);
#ifdef _WIN32
        if (good && gpu) {
            // O DirectML pede memória sem "padrão" e execução sequencial. A fusão de grafo dele calcula o
            // HT-Demucs errado (visto numa RTX 5060 com o ORT 1.24): desligada, o resultado é igual ao da CPU.
            good = ok(api->DisableMemPattern(options), error) &&
                   ok(api->SetSessionExecutionMode(options, ORT_SEQUENTIAL), error) &&
                   ok(api->AddSessionConfigEntry(options, "ep.dml.disable_graph_fusion", "1"), error);
            const OrtDmlApi* dml = nullptr;
            if (good) {
                good = ok(api->GetExecutionProviderApi("DML", ORT_API_VERSION, reinterpret_cast<const void**>(&dml)), error) &&
                       dml != nullptr && ok(dml->SessionOptionsAppendExecutionProvider_DML(options, 0), error);
            }
        } else
#endif
        if (good) {
            (void)gpu;
            // Deixa um núcleo livre para a interface e o áudio.
            const int threads = std::max(1, static_cast<int>(std::thread::hardware_concurrency()) - 1);
            good = ok(api->SetIntraOpNumThreads(options, threads), error);
        }
        if (good) {
            if (model.data != nullptr) {
                good = ok(api->CreateSessionFromArray(env, model.data, model.size, options, &session), error);
            } else {
#ifdef _WIN32
                good = ok(api->CreateSession(env, wide(model.path).c_str(), options, &session), error);
#else
                good = ok(api->CreateSession(env, model.path.c_str(), options, &session), error);
#endif
            }
        }
        api->ReleaseSessionOptions(options);
        return good;
    }
};

std::unique_ptr<OrtBackend> OrtBackend::open(const std::string& library, const ModelSource& model, bool useGpu,
                                             std::string& error) {
    std::unique_ptr<OrtBackend> backend(new OrtBackend());
    backend->impl_.reset(new Impl());
    Impl& d = *backend->impl_;
    void* handle = loadLibrary(library);
    if (handle == nullptr) {
        error = "biblioteca do ONNX Runtime não encontrada";
        return nullptr;
    }
    auto getApiBase = reinterpret_cast<GetApiBaseFn>(symbol(handle, "OrtGetApiBase"));
    if (getApiBase == nullptr || (d.api = getApiBase()->GetApi(TRAKVION_ORT_API_VERSION)) == nullptr) {
        error = "versão do ONNX Runtime incompatível";
        return nullptr;
    }
    if (!d.ok(d.api->CreateEnv(ORT_LOGGING_LEVEL_WARNING, "trakvion-separator", &d.env), error)) return nullptr;
    if (!d.ok(d.api->CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault, &d.cpuMemory), error)) return nullptr;
    std::string gpuError;
#ifdef _WIN32
    if (useGpu && d.createSession(model, true, gpuError)) {
        backend->gpu_ = true;
        return backend;
    }
#else
    (void)useGpu;
#endif
    if (!d.createSession(model, false, error)) {
        if (!gpuError.empty()) error = "GPU: " + gpuError + "; CPU: " + error;
        return nullptr;
    }
    return backend;
}

OrtBackend::~OrtBackend() = default;

bool OrtBackend::run(const float* mix, const float* spec, float* specOut, float* waveOut, std::string& error) {
    Impl& d = *impl_;
    const int64_t mixShape[] = {1, 2, kSegment};
    const int64_t specShape[] = {1, 4, kBins, kFrames};
    const int64_t specOutShape[] = {1, kSources, 4, kBins, kFrames};
    const int64_t waveOutShape[] = {1, kSources, 2, kSegment};
    const size_t mixCount = 2 * static_cast<size_t>(kSegment);
    const size_t specCount = 4 * static_cast<size_t>(kBins) * kFrames;
    OrtValue* values[4] = {};
    auto tensor = [&](const float* data, size_t count, const int64_t* shape, size_t rank, OrtValue** out) {
        return d.ok(d.api->CreateTensorWithDataAsOrtValue(d.cpuMemory, const_cast<float*>(data), count * sizeof(float), shape,
                                                          rank, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, out), error);
    };
    bool good = tensor(mix, mixCount, mixShape, 3, &values[0]) && tensor(spec, specCount, specShape, 4, &values[1]) &&
                tensor(specOut, kSources * specCount, specOutShape, 5, &values[2]) &&
                tensor(waveOut, kSources * mixCount, waveOutShape, 4, &values[3]);
    if (good) {
        const char* inputs[] = {"mix", "spec"};
        const char* outputs[] = {"spec_out", "wave_out"};
        // Saídas já apontam para os buffers de quem chamou: o ONNX Runtime escreve direto neles.
        good = d.ok(d.api->Run(d.session, nullptr, inputs, values, 2, outputs, 2, values + 2), error);
    }
    for (OrtValue* v : values) {
        if (v != nullptr) d.api->ReleaseValue(v);
    }
    return good;
}

}  // namespace separator
}  // namespace trakvion
