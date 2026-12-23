// Ponte JNI da separação de faixas por IA (com.matheus.trakvion.separation.NativeSeparatorBridge), igual no
// Android e no PC. Lê a faixa com os leitores do motor (WAV pelo FdSource, MP3 pelo Mp3Stream) já em 44,1 kHz,
// roda o separador (StemSeparator) no ONNX Runtime e grava os 4 stems em WAV de 24 bits.

#include <jni.h>

#ifdef _WIN32
#include <windows.h>
#else
#include <sys/mman.h>
#include <unistd.h>
#endif

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "engine/FdSource.h"
#include "engine/Mp3Stream.h"
#include "engine/TrackStreamReader.h"
#include "separator/OrtBackend.h"

using namespace trakvion;
using namespace trakvion::separator;

namespace {

// String Java em UTF-8 de verdade (GetStringUTFChars dá o UTF-8 "modificado" da JVM).
std::string utf8(JNIEnv* env, jstring s) {
    const jsize length = env->GetStringLength(s);
    const jchar* chars = env->GetStringChars(s, nullptr);
    std::string out;
    out.reserve(static_cast<size_t>(length));
    for (jsize i = 0; i < length; ++i) {
        uint32_t c = chars[i];
        if (c >= 0xD800 && c < 0xDC00 && i + 1 < length && chars[i + 1] >= 0xDC00 && chars[i + 1] < 0xE000) {
            c = 0x10000 + ((c - 0xD800) << 10) + (chars[++i] - 0xDC00);
        }
        if (c < 0x80) {
            out += static_cast<char>(c);
        } else if (c < 0x800) {
            out += static_cast<char>(0xC0 | (c >> 6));
            out += static_cast<char>(0x80 | (c & 0x3F));
        } else if (c < 0x10000) {
            out += static_cast<char>(0xE0 | (c >> 12));
            out += static_cast<char>(0x80 | ((c >> 6) & 0x3F));
            out += static_cast<char>(0x80 | (c & 0x3F));
        } else {
            out += static_cast<char>(0xF0 | (c >> 18));
            out += static_cast<char>(0x80 | ((c >> 12) & 0x3F));
            out += static_cast<char>(0x80 | ((c >> 6) & 0x3F));
            out += static_cast<char>(0x80 | (c & 0x3F));
        }
    }
    env->ReleaseStringChars(s, chars);
    return out;
}

#ifdef _WIN32
std::wstring wide(const std::string& s) {
    const int n = MultiByteToWideChar(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), nullptr, 0);
    std::wstring out(static_cast<size_t>(n), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), &out[0], n);
    return out;
}
FILE* openForWrite(const std::string& path) { return _wfopen(wide(path).c_str(), L"wb"); }
void removeFile(const std::string& path) { _wremove(wide(path).c_str()); }
bool replaceFile(const std::string& from, const std::string& to) {
    return MoveFileExW(wide(from).c_str(), wide(to).c_str(), MOVEFILE_REPLACE_EXISTING) != 0;
}
#else
FILE* openForWrite(const std::string& path) { return std::fopen(path.c_str(), "wb"); }
void removeFile(const std::string& path) { std::remove(path.c_str()); }
bool replaceFile(const std::string& from, const std::string& to) { return std::rename(from.c_str(), to.c_str()) == 0; }
#endif

// A sessão do ONNX Runtime demora para abrir (carrega o modelo e prepara a GPU): fica aberta entre separações.
std::mutex backendLock;
std::unique_ptr<OrtBackend> cachedBackend;
std::string cachedKey;

class WavOut {
public:
    WavOut(const std::string& path, int64_t frames) : path_(path) {
        file_ = openForWrite(path + ".part");
        if (file_ == nullptr) return;
        const uint32_t bytes = static_cast<uint32_t>(std::min<int64_t>(frames * 6, 0xFFFFFFF0ll));
        auto u32 = [&](uint32_t v) { std::fwrite(&v, 4, 1, file_); };
        auto u16 = [&](uint16_t v) { std::fwrite(&v, 2, 1, file_); };
        std::fwrite("RIFF", 1, 4, file_); u32(36 + bytes); std::fwrite("WAVEfmt ", 1, 8, file_);
        u32(16); u16(1); u16(2); u32(kSampleRate); u32(kSampleRate * 6); u16(6); u16(24);
        std::fwrite("data", 1, 4, file_); u32(bytes);
    }
    ~WavOut() {
        if (file_ != nullptr) {
            std::fclose(file_);
            removeFile(path_ + ".part");  // Não terminou: nada fica pela metade.
        }
    }
    bool ok() const { return file_ != nullptr; }
    bool write(const float* stereo, int32_t frames) {
        buffer_.resize(6 * static_cast<size_t>(frames));
        for (int32_t i = 0; i < 2 * frames; ++i) {
            const float v = std::max(-1.0f, std::min(1.0f, stereo[i]));
            const int32_t s = static_cast<int32_t>(std::lround(v * 8388607.0f));
            buffer_[3 * static_cast<size_t>(i)] = static_cast<uint8_t>(s);
            buffer_[3 * static_cast<size_t>(i) + 1] = static_cast<uint8_t>(s >> 8);
            buffer_[3 * static_cast<size_t>(i) + 2] = static_cast<uint8_t>(s >> 16);
        }
        return std::fwrite(buffer_.data(), 1, buffer_.size(), file_) == buffer_.size();
    }
    bool finish() {
        const bool good = std::fclose(file_) == 0;
        file_ = nullptr;
        const std::string part = path_ + ".part";
        if (!good || !replaceFile(part, path_)) {
            removeFile(part);
            return false;
        }
        return true;
    }

private:
    std::string path_;
    FILE* file_ = nullptr;
    std::vector<uint8_t> buffer_;
};

// Abre o backend, ou reaproveita o aberto. O modelo vem de `modelPath` ou, com `modelFd` >= 0, de um trecho de
// arquivo (o asset sem compressão dentro do APK), mapeado só enquanto a sessão é criada.
bool openBackend(const std::string& library, const std::string& modelPath, int modelFd, int64_t modelOffset,
                 int64_t modelLength, bool useGpu, std::string& error) {
    const std::string key = library + "|" + modelPath + (useGpu ? "|gpu" : "|cpu");
    if (cachedBackend && cachedKey == key) return true;
    cachedBackend.reset();
    ModelSource model;
    model.path = modelPath;
#ifndef _WIN32
    void* mapped = nullptr;
    size_t mappedSize = 0;
    if (modelFd >= 0) {
        const int64_t page = sysconf(_SC_PAGESIZE);
        const int64_t start = modelOffset / page * page;
        mappedSize = static_cast<size_t>(modelOffset - start + modelLength);
        mapped = mmap(nullptr, mappedSize, PROT_READ, MAP_PRIVATE, modelFd, static_cast<off_t>(start));
        if (mapped == MAP_FAILED) {
            error = "não deu para ler o modelo";
            return false;
        }
        model.data = static_cast<const uint8_t*>(mapped) + (modelOffset - start);
        model.size = static_cast<size_t>(modelLength);
    }
#else
    (void)modelFd; (void)modelOffset; (void)modelLength;
#endif
    cachedBackend = OrtBackend::open(library, model, useGpu, error);
#ifndef _WIN32
    if (mapped != nullptr) munmap(mapped, mappedSize);  // A sessão já copiou o que precisa.
#endif
    if (!cachedBackend) return false;
    cachedKey = key;
    return true;
}

}  // namespace

extern "C" {

// Separa a faixa do descritor `fd` (WAV com o formato dado, ou MP3 quando `mp3`) nos 4 arquivos de `outPaths`
// (bateria, baixo, outros, vocais). `listener.progress(double)` devolve falso para cancelar.
// Devolve "OK:gpu", "OK:cpu", "CANCELLED" ou a mensagem do erro.
JNIEXPORT jstring JNICALL
Java_com_matheus_trakvion_separation_NativeSeparatorBridge_separate(
        JNIEnv* env, jclass, jstring library, jstring modelPath, jint modelFd, jlong modelOffset, jlong modelLength,
        jboolean useGpu, jint fd, jboolean mp3, jlong fileSize, jlong dataOffset, jlong dataBytes, jint encoding,
        jint channels, jint sampleRate, jobjectArray outPaths, jobject listener) {
    auto fail = [&](const std::string& message) { return env->NewStringUTF(message.c_str()); };

    FdSource source;
    if (openFdSource(fd, mp3 ? 0 : dataOffset, source) != kLoadOk) return fail("não deu para abrir o arquivo");
    struct Closer { FdSource& s; ~Closer() { if (s.close) s.close(); } } closer{source};

    PcmSourceFormat format{dataOffset, dataBytes, static_cast<PcmEncoding>(encoding), channels, sampleRate};
    ReadAtFn readAt = source.readAt;
    std::shared_ptr<Mp3Stream> stream;
    if (mp3) {
        if (Mp3Stream::open(source.readAt, fileSize, stream) != kLoadOk) return fail("MP3 inválido ou ilegível");
        format = PcmSourceFormat{0, stream->frames() * stream->channels() * 2, PcmEncoding::S16, stream->channels(),
                                 stream->sampleRate()};
        readAt = [stream](int64_t offset, uint8_t* buffer, int64_t length) { return stream->readPcm(offset, buffer, length); };
    }
    std::unique_ptr<TrackStreamReader> reader;
    if (TrackStreamReader::create(readAt, format, kSampleRate, reader) != kLoadOk) return fail("formato de áudio não suportado");
    const int64_t total = reader->totalFrames();

    constexpr int32_t kReadChunk = 16384;
    ReaderScratch scratch;
    scratch.raw.resize(static_cast<size_t>(reader->maxSourceWindow(kReadChunk)) * 8);
    scratch.window.resize(static_cast<size_t>(reader->maxSourceWindow(kReadChunk)) * 2);
    std::vector<float> frames(2 * static_cast<size_t>(kReadChunk));
    const int inChannels = reader->channels();
    ReadFn read = [&](int64_t frame, int32_t count, float* out) {
        reader->seek(frame);
        int32_t done = 0;
        while (done < count) {
            const int32_t want = std::min(kReadChunk, count - done);
            const int32_t got = reader->produce(frames.data(), want, scratch);
            if (got <= 0) return false;
            for (int32_t i = 0; i < got; ++i) {
                const float l = frames[static_cast<size_t>(i * inChannels)];
                const float r = inChannels == 1 ? l : frames[static_cast<size_t>(i * inChannels + 1)];
                out[2 * static_cast<size_t>(done + i)] = l;
                out[2 * static_cast<size_t>(done + i) + 1] = r;
            }
            done += got;
        }
        return true;
    };

    std::vector<std::unique_ptr<WavOut>> outputs;
    for (int s = 0; s < kSources; ++s) {
        auto path = static_cast<jstring>(env->GetObjectArrayElement(outPaths, s));
        outputs.emplace_back(new WavOut(utf8(env, path), total));
        env->DeleteLocalRef(path);
        if (!outputs.back()->ok()) return fail("não deu para gravar os arquivos (pasta sem permissão ou disco cheio)");
    }

    jclass listenerClass = env->GetObjectClass(listener);
    jmethodID progressMethod = env->GetMethodID(listenerClass, "progress", "(D)Z");

    std::lock_guard<std::mutex> lock(backendLock);
    std::string error;
    if (!openBackend(utf8(env, library), utf8(env, modelPath), modelFd, modelOffset, modelLength, useGpu, error)) {
        return fail("motor de IA: " + error);
    }
    const Result result = separate(
            *cachedBackend, total, read,
            [&](int s, const float* stereo, int32_t count) { return outputs[static_cast<size_t>(s)]->write(stereo, count); },
            [&](double p) { return env->CallBooleanMethod(listener, progressMethod, static_cast<jdouble>(p)) == JNI_TRUE; },
            error);
    switch (result) {
        case Result::Ok:
            for (auto& o : outputs) {
                if (!o->finish()) return fail("não deu para salvar os arquivos");
            }
            return env->NewStringUTF(cachedBackend->usingGpu() ? "OK:gpu" : "OK:cpu");
        case Result::Cancelled: return env->NewStringUTF("CANCELLED");
        case Result::ReadFailed: return fail("erro de leitura do arquivo");
        case Result::WriteFailed: return fail("erro ao gravar (disco cheio?)");
        case Result::BackendFailed:
            cachedBackend.reset();  // Na próxima vez abre de novo (ex.: a placa de vídeo foi reiniciada).
            return fail("motor de IA: " + error);
        case Result::Empty: return fail("a faixa está vazia");
    }
    return fail("erro");
}

}  // extern "C"
