// Reconhecimento de fala da voz guia com o whisper.cpp, carregado na hora do uso (LoadLibrary/dlopen) da pasta do
// módulo: sem a biblioteca ou os modelos, o resto do app funciona igual. Devolve as palavras com tempo e
// probabilidade; o que é anúncio de parte decide o Kotlin (guide/GuideCueParser.kt).
#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace trakvion {
namespace guide {

struct Word {
    std::string text;  // UTF-8, sem o espaço inicial
    int64_t startMs;
    int64_t endMs;
    float probability;
};

// Um modelo: um arquivo ([path]) ou um trecho de um descritor ([fd] a partir de [offset], [length] bytes; Android,
// lido direto do APK).
struct ModelSource {
    std::string path;
    int fd = -1;
    int64_t offset = 0;
    int64_t length = 0;
    bool empty() const { return path.empty() && fd < 0; }
};

struct ReadOptions {
    std::string libraryDir;  // pasta com a biblioteca do whisper.cpp e os módulos do ggml (PC; no Android vai junto)
    ModelSource model;       // ggml-base-q8_0.bin
    ModelSource vad;         // ggml-silero-*.bin (vazio = sem VAD)
    std::string language;    // "pt", "en" ou "auto"
    std::string prompt;      // vocabulário esperado, para orientar o reconhecimento
    int threads = 0;         // 0 = automático
};

struct ReadResult {
    std::vector<Word> words;
    std::string language;   // idioma usado ou detectado
    int64_t durationMs = 0;  // duração do áudio
    double openSeconds = 0, recognizeSeconds = 0;  // abrir o modelo; reconhecer (VAD + Whisper)
    int spans = 0;                                 // trechos de fala reconhecidos
};

// [audio]: mono 16 kHz (GuideAudio). Falso com o motivo em [error].
bool readGuide(const ReadOptions& options, const std::vector<float>& audio, ReadResult& result, std::string& error);

}  // namespace guide
}  // namespace trakvion
