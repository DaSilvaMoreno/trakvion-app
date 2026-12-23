#pragma once

// Modelo ONNX genérico (uma entrada float, saídas float de forma variável) no ONNX Runtime carregado na hora do
// uso, para a análise de estrutura. Fica separado do OrtBackend da separação de propósito: assim a separação
// não muda; a carga da biblioteca (~40 linhas) se repete aqui.

#include <cstdint>
#include <memory>
#include <string>
#include <vector>

namespace trakvion {
namespace analyzer {

struct Tensor {
    std::vector<int64_t> shape;
    std::vector<float> data;
};

class OnnxModel {
public:
    // `library`: caminho da biblioteca do ONNX Runtime (UTF-8). `modelPath` ou `modelData`/`modelSize`.
    // `useGpu`: DirectML no Windows (com as mesmas opções da separação), senão CPU.
    static std::unique_ptr<OnnxModel> open(const std::string& library, const std::string& modelPath,
                                           const void* modelData, size_t modelSize, bool useGpu, std::string& error);
    ~OnnxModel();

    // Roda com uma entrada e devolve as saídas pedidas, na ordem.
    bool run(const char* inputName, const Tensor& input, const std::vector<const char*>& outputNames,
             std::vector<Tensor>& outputs, std::string& error);
    bool usingGpu() const { return gpu_; }

private:
    OnnxModel() = default;
    struct Impl;
    std::unique_ptr<Impl> impl_;
    bool gpu_ = false;
};

}  // namespace analyzer
}  // namespace trakvion
