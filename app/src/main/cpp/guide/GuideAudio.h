// Áudio da voz guia para o reconhecimento: o arquivo inteiro (WAV PCM/float ou MP3) em mono a 16 kHz, o formato que o
// Whisper espera. Leitor próprio do módulo (não usa o motor de áudio): é só uma leitura do arquivo, sem tempo real.
#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace trakvion {
namespace guide {

constexpr int kSampleRate = 16000;

// Bytes do arquivo: [path] (UTF-8), ou [fd] a partir de [offset] com [length] bytes (Android, conteúdo do sistema).
bool readFileBytes(const std::string& path, int fd, int64_t offset, int64_t length, std::vector<uint8_t>& out, std::string& error);

// WAV (16/24/32 bits inteiros ou float 32) ou MP3 -> mono 16 kHz em [-1, 1]. [durationMs]: duração do original.
bool decodeToMono16k(const std::vector<uint8_t>& bytes, std::vector<float>& out, int64_t& durationMs, std::string& error);

// Reamostragem de [in] (mono, [fromRate]) para [toRate], com filtro passa-baixas (sinc com janela).
std::vector<float> resample(const std::vector<float>& in, int fromRate, int toRate);

}  // namespace guide
}  // namespace trakvion
