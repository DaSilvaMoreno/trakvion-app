#include "analyzer/OnnxModel.h"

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
namespace analyzer {

namespace {
using GetApiBaseFn = const OrtApiBase*(ORT_API_CALL*)();

#ifdef _WIN32
struct OrtDmlApi {  // Começo de dml_provider_factory.h (ver separator/OrtBackend.cpp).
    OrtStatus*(ORT_API_CALL* SessionOptionsAppendExecutionProvider_DML)(OrtSessionOptions* options, int device_id);
};

std::wstring wide(const std::string& utf8) {
    const int n = MultiByteToWideChar(CP_UTF8, 0, utf8.data(), static_cast<int>(utf8.size()), nullptr, 0);
    std::wstring out(static_cast<size_t>(n), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, utf8.data(), static_cast<int>(utf8.size()), &out[0], n);
    return out;
}

void* loadLibrary(const std::string& path) { return LoadLibraryExW(wide(path).c_str(), nullptr, LOAD_WITH_ALTERED_SEARCH_PATH); }
void* symbol(void* library, const char* name) { return reinterpret_cast<void*>(GetProcAddress(static_cast<HMODULE>(library), name)); }
#else
void* loadLibrary(const std::string& path) { return dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL); }
void* symbol(void* library, const char* name) { return dlsym(library, name); }
#endif
}  // namespace

struct OnnxModel::Impl {
    const OrtApi* api = nullptr;
    OrtEnv* env = nullptr;
    OrtSession* session = nullptr;
    OrtMemoryInfo* cpuMemory = nullptr;

    ~Impl() {
        if (api == nullptr) return;
        if (session != nullptr) api->ReleaseSession(session);
        if (cpuMemory != nullptr) api->ReleaseMemoryInfo(cpuMemory);
        if (env != nullptr) api->ReleaseEnv(env);
    }

    bool ok(OrtStatus* status, std::string& error) {
        if (status == nullptr) return true;
        error = api->GetErrorMessage(status);
        api->ReleaseStatus(status);
        return false;
    }

    bool createSession(const std::string& path, const void* data, size_t size, bool gpu, std::string& error) {
        OrtSessionOptions* options = nullptr;
        if (!ok(api->CreateSessionOptions(&options), error)) return false;
        bool good = ok(api->SetSessionGraphOptimizationLevel(options, ORT_ENABLE_ALL), error);
#ifdef _WIN32
        if (good && gpu) {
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
            const int threads = std::max(1, static_cast<int>(std::thread::hardware_concurrency()) - 1);
            good = ok(api->SetIntraOpNumThreads(options, threads), error);
        }
        if (good) {
            if (data != nullptr) {
                good = ok(api->CreateSessionFromArray(env, data, size, options, &session), error);
            } else {
#ifdef _WIN32
                good = ok(api->CreateSession(env, wide(path).c_str(), options, &session), error);
#else
                good = ok(api->CreateSession(env, path.c_str(), options, &session), error);
#endif
            }
        }
        api->ReleaseSessionOptions(options);
        return good;
    }
};

std::unique_ptr<OnnxModel> OnnxModel::open(const std::string& library, const std::string& modelPath, const void* modelData,
                                           size_t modelSize, bool useGpu, std::string& error) {
    std::unique_ptr<OnnxModel> model(new OnnxModel());
    model->impl_.reset(new Impl());
    Impl& d = *model->impl_;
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
    if (!d.ok(d.api->CreateEnv(ORT_LOGGING_LEVEL_WARNING, "trakvion-analyzer", &d.env), error)) return nullptr;
    if (!d.ok(d.api->CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault, &d.cpuMemory), error)) return nullptr;
    std::string gpuError;
#ifdef _WIN32
    if (useGpu && d.createSession(modelPath, modelData, modelSize, true, gpuError)) {
        model->gpu_ = true;
        return model;
    }
#else
    (void)useGpu;
#endif
    if (!d.createSession(modelPath, modelData, modelSize, false, error)) {
        if (!gpuError.empty()) error = "GPU: " + gpuError + "; CPU: " + error;
        return nullptr;
    }
    return model;
}

OnnxModel::~OnnxModel() = default;

bool OnnxModel::run(const char* inputName, const Tensor& input, const std::vector<const char*>& outputNames,
                    std::vector<Tensor>& outputs, std::string& error) {
    Impl& d = *impl_;
    OrtValue* in = nullptr;
    if (!d.ok(d.api->CreateTensorWithDataAsOrtValue(d.cpuMemory, const_cast<float*>(input.data.data()),
                                                     input.data.size() * sizeof(float), input.shape.data(),
                                                     input.shape.size(), ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, &in),
              error)) {
        return false;
    }
    std::vector<OrtValue*> outs(outputNames.size(), nullptr);
    bool good = d.ok(d.api->Run(d.session, nullptr, &inputName, &in, 1, outputNames.data(), outputNames.size(), outs.data()),
                     error);
    outputs.clear();
    for (size_t i = 0; good && i < outs.size(); ++i) {
        OrtTensorTypeAndShapeInfo* info = nullptr;
        size_t dims = 0, count = 0;
        Tensor t;
        float* data = nullptr;
        good = d.ok(d.api->GetTensorTypeAndShape(outs[i], &info), error) && d.ok(d.api->GetDimensionsCount(info, &dims), error);
        if (good) {
            t.shape.resize(dims);
            good = d.ok(d.api->GetDimensions(info, t.shape.data(), dims), error) &&
                   d.ok(d.api->GetTensorShapeElementCount(info, &count), error) &&
                   d.ok(d.api->GetTensorMutableData(outs[i], reinterpret_cast<void**>(&data)), error);
        }
        if (info != nullptr) d.api->ReleaseTensorTypeAndShapeInfo(info);
        if (good) {
            t.data.assign(data, data + count);
            outputs.push_back(std::move(t));
        }
    }
    for (OrtValue* v : outs) {
        if (v != nullptr) d.api->ReleaseValue(v);
    }
    d.api->ReleaseValue(in);
    return good;
}

}  // namespace analyzer
}  // namespace trakvion
