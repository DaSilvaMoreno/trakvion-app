#pragma once

// Rede do separador (HT-Demucs) rodando no ONNX Runtime, carregado na hora do uso (LoadLibrary/dlopen): sem a
// biblioteca o app abre e toca normalmente, só a separação fica indisponível. No Windows usa a GPU pelo DirectML
// quando dá e volta para a CPU se o DirectML não abrir; no Android, a CPU.

#include <cstddef>
#include <memory>
#include <string>

#include "separator/StemSeparator.h"

namespace trakvion {
namespace separator {

// O modelo .onnx: um arquivo (`path`) ou bytes já na memória (`data`/`size`, ex.: asset do APK mapeado).
struct ModelSource {
    std::string path;
    const void* data = nullptr;
    size_t size = 0;
};

class OrtBackend : public Backend {
public:
    // `library`: caminho da biblioteca do ONNX Runtime (Windows: ...\onnxruntime.dll, com o DirectML.dll ao lado;
    // Android: "libonnxruntime.so", achada entre as do app). Caminhos em UTF-8. `useGpu`: tentar o DirectML antes.
    static std::unique_ptr<OrtBackend> open(const std::string& library, const ModelSource& model, bool useGpu,
                                            std::string& error);
    ~OrtBackend() override;
    bool run(const float* mix, const float* spec, float* specOut, float* waveOut, std::string& error) override;
    bool usingGpu() const { return gpu_; }

private:
    OrtBackend() = default;
    struct Impl;
    std::unique_ptr<Impl> impl_;
    bool gpu_ = false;
};

}  // namespace separator
}  // namespace trakvion
