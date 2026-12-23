#include "guide/GuideReader.h"

#include "guide/GuideAudio.h"

#ifdef _WIN32
#include <windows.h>
#else
#include <dlfcn.h>
#include <unistd.h>
#endif

#include <algorithm>
#include <chrono>
#include <cmath>
#include <thread>

#include "whisper.h"

namespace trakvion {
namespace guide {

namespace {

#ifdef _WIN32
constexpr const char* kWhisperLibrary = "libwhisper.dll";
constexpr const char* kGgmlLibrary = "ggml.dll";
constexpr char kSeparator = '\\';

std::wstring wide(const std::string& utf8) {
    const int n = MultiByteToWideChar(CP_UTF8, 0, utf8.data(), static_cast<int>(utf8.size()), nullptr, 0);
    std::wstring out(static_cast<size_t>(n), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, utf8.data(), static_cast<int>(utf8.size()), &out[0], n);
    return out;
}
// LOAD_WITH_ALTERED_SEARCH_PATH: as dependências (ggml.dll, ggml-base.dll) vêm da mesma pasta.
void* loadLibrary(const std::string& path) { return LoadLibraryExW(wide(path).c_str(), nullptr, LOAD_WITH_ALTERED_SEARCH_PATH); }
void* symbol(void* library, const char* name) { return reinterpret_cast<void*>(GetProcAddress(static_cast<HMODULE>(library), name)); }
#else
constexpr const char* kWhisperLibrary = "libwhisper.so";
constexpr const char* kGgmlLibrary = "libggml.so";
constexpr char kSeparator = '/';
void* loadLibrary(const std::string& path) { return dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL); }
void* symbol(void* library, const char* name) { return dlsym(library, name); }
#endif

// Margem de áudio em volta de cada trecho de fala achado pelo VAD (o começo e o fim da palavra não se perdem).
constexpr int kPadMs = 200;

// Só as funções da API C do whisper.cpp que o módulo usa (whisper.h da versão fixada em desktop/guide/LEIA-ME.md).
struct Api {
    decltype(&::whisper_context_default_params) contextDefaultParams = nullptr;
    decltype(&::whisper_init_from_file_with_params) initFromFile = nullptr;
    decltype(&::whisper_init_with_params) initWithLoader = nullptr;
    decltype(&::whisper_full_default_params) fullDefaultParams = nullptr;
    decltype(&::whisper_full) full = nullptr;
    decltype(&::whisper_full_n_segments) nSegments = nullptr;
    decltype(&::whisper_full_n_tokens) nTokens = nullptr;
    decltype(&::whisper_full_get_token_data) tokenData = nullptr;
    decltype(&::whisper_full_get_token_text) tokenText = nullptr;
    decltype(&::whisper_full_get_segment_no_speech_prob) noSpeechProb = nullptr;
    decltype(&::whisper_token_eot) tokenEot = nullptr;
    decltype(&::whisper_full_lang_id) langId = nullptr;
    decltype(&::whisper_lang_str) langStr = nullptr;
    decltype(&::whisper_log_set) logSet = nullptr;
    decltype(&::whisper_free) free = nullptr;
    decltype(&::whisper_vad_default_context_params) vadContextParams = nullptr;
    decltype(&::whisper_vad_init_from_file_with_params) vadInit = nullptr;
    decltype(&::whisper_vad_init_with_params) vadInitWithLoader = nullptr;
    decltype(&::whisper_vad_default_params) vadParams = nullptr;
    decltype(&::whisper_vad_segments_from_samples) vadSegments = nullptr;
    decltype(&::whisper_vad_segments_n_segments) vadCount = nullptr;
    decltype(&::whisper_vad_segments_get_segment_t0) vadT0 = nullptr;
    decltype(&::whisper_vad_segments_get_segment_t1) vadT1 = nullptr;
    decltype(&::whisper_vad_free_segments) vadFreeSegments = nullptr;
    decltype(&::whisper_vad_free) vadFree = nullptr;
    void (*loadBackends)(const char* dir) = nullptr;  // ggml_backend_load_all_from_path (ggml)
};

#ifdef TRAKVION_GUIDE_STATIC
// Android: o whisper.cpp vem ligado nesta biblioteca (que só é carregada quando a leitura é usada).
bool loadApi(const std::string&, Api& api, std::string&) {
    api.contextDefaultParams = &::whisper_context_default_params;
    api.initFromFile = &::whisper_init_from_file_with_params;
    api.initWithLoader = &::whisper_init_with_params;
    api.fullDefaultParams = &::whisper_full_default_params;
    api.full = &::whisper_full;
    api.nSegments = &::whisper_full_n_segments;
    api.nTokens = &::whisper_full_n_tokens;
    api.tokenData = &::whisper_full_get_token_data;
    api.tokenText = &::whisper_full_get_token_text;
    api.noSpeechProb = &::whisper_full_get_segment_no_speech_prob;
    api.tokenEot = &::whisper_token_eot;
    api.langId = &::whisper_full_lang_id;
    api.langStr = &::whisper_lang_str;
    api.logSet = &::whisper_log_set;
    api.free = &::whisper_free;
    api.vadContextParams = &::whisper_vad_default_context_params;
    api.vadInit = &::whisper_vad_init_from_file_with_params;
    api.vadInitWithLoader = &::whisper_vad_init_with_params;
    api.vadParams = &::whisper_vad_default_params;
    api.vadSegments = &::whisper_vad_segments_from_samples;
    api.vadCount = &::whisper_vad_segments_n_segments;
    api.vadT0 = &::whisper_vad_segments_get_segment_t0;
    api.vadT1 = &::whisper_vad_segments_get_segment_t1;
    api.vadFreeSegments = &::whisper_vad_free_segments;
    api.vadFree = &::whisper_vad_free;
    static const bool quiet = [] {
        ::whisper_log_set([](enum ggml_log_level, const char*, void*) {}, nullptr);  // sem log no logcat
        return true;
    }();
    (void)quiet;
    return true;
}
#else
// PC: carrega uma vez por processo (a biblioteca fica aberta; os modelos não).
bool loadApi(const std::string& dir, Api& api, std::string& error) {
    static Api loaded;
    static std::string loadedDir;
    if (loaded.full && loadedDir == dir) { api = loaded; return true; }
    void* whisper = loadLibrary(dir + kSeparator + kWhisperLibrary);
    void* ggml = loadLibrary(dir + kSeparator + kGgmlLibrary);
    if (!whisper || !ggml) { error = "biblioteca de reconhecimento de voz não encontrada"; return false; }
    Api a;
    bool ok = true;
#define TRAKVION_LOAD(field, name) ok = ok && (a.field = reinterpret_cast<decltype(a.field)>(symbol(whisper, name)))
    TRAKVION_LOAD(contextDefaultParams, "whisper_context_default_params");
    TRAKVION_LOAD(initFromFile, "whisper_init_from_file_with_params");
    TRAKVION_LOAD(initWithLoader, "whisper_init_with_params");
    TRAKVION_LOAD(fullDefaultParams, "whisper_full_default_params");
    TRAKVION_LOAD(full, "whisper_full");
    TRAKVION_LOAD(nSegments, "whisper_full_n_segments");
    TRAKVION_LOAD(nTokens, "whisper_full_n_tokens");
    TRAKVION_LOAD(tokenData, "whisper_full_get_token_data");
    TRAKVION_LOAD(tokenText, "whisper_full_get_token_text");
    TRAKVION_LOAD(noSpeechProb, "whisper_full_get_segment_no_speech_prob");
    TRAKVION_LOAD(tokenEot, "whisper_token_eot");
    TRAKVION_LOAD(langId, "whisper_full_lang_id");
    TRAKVION_LOAD(langStr, "whisper_lang_str");
    TRAKVION_LOAD(logSet, "whisper_log_set");
    TRAKVION_LOAD(free, "whisper_free");
    TRAKVION_LOAD(vadContextParams, "whisper_vad_default_context_params");
    TRAKVION_LOAD(vadInit, "whisper_vad_init_from_file_with_params");
    TRAKVION_LOAD(vadInitWithLoader, "whisper_vad_init_with_params");
    TRAKVION_LOAD(vadParams, "whisper_vad_default_params");
    TRAKVION_LOAD(vadSegments, "whisper_vad_segments_from_samples");
    TRAKVION_LOAD(vadCount, "whisper_vad_segments_n_segments");
    TRAKVION_LOAD(vadT0, "whisper_vad_segments_get_segment_t0");
    TRAKVION_LOAD(vadT1, "whisper_vad_segments_get_segment_t1");
    TRAKVION_LOAD(vadFreeSegments, "whisper_vad_free_segments");
    TRAKVION_LOAD(vadFree, "whisper_vad_free");
#undef TRAKVION_LOAD
    a.loadBackends = reinterpret_cast<void (*)(const char*)>(symbol(ggml, "ggml_backend_load_all_from_path"));
    if (!ok || !a.loadBackends) { error = "biblioteca de reconhecimento de voz incompatível"; return false; }
    a.logSet([](enum ggml_log_level, const char*, void*) {}, nullptr);  // sem log no console
    // Módulos do processador (ggml-cpu-*): o ggml escolhe o melhor para este processador (AVX2, AVX-512, só SSE…).
    a.loadBackends(dir.c_str());
    loaded = a;
    loadedDir = dir;
    api = a;
    return true;
}
#endif

// Leitura de um modelo num trecho de descritor (Android: o arquivo dentro do APK, sem cópia).
struct FdLoader {
    int fd;
    int64_t position;
    int64_t end;
};

size_t fdRead(void* ctx, void* output, size_t size) {
#ifdef _WIN32
    (void)ctx;
    (void)output;
    (void)size;
    return 0;  // no PC os modelos são arquivos
#else
    auto* s = static_cast<FdLoader*>(ctx);
    size_t done = 0;
    while (done < size && s->position < s->end) {
        const int64_t left = s->end - s->position;
        const size_t want = static_cast<size_t>(std::min<int64_t>(static_cast<int64_t>(size - done), left));
        const ssize_t n = pread(s->fd, static_cast<char*>(output) + done, want, static_cast<off_t>(s->position));
        if (n <= 0) break;
        done += static_cast<size_t>(n);
        s->position += n;
    }
    return done;
#endif
}

bool fdEof(void* ctx) {
    auto* s = static_cast<FdLoader*>(ctx);
    return s->position >= s->end;
}

void fdClose(void*) {}  // o descritor é do Kotlin

whisper_model_loader fdLoader(FdLoader& state) {
    whisper_model_loader loader{};
    loader.context = &state;
    loader.read = &fdRead;
    loader.eof = &fdEof;
    loader.close = &fdClose;
    return loader;
}

int threadCount(int requested) {
    if (requested > 0) return requested;
    const int cores = static_cast<int>(std::thread::hardware_concurrency());
#ifdef __ANDROID__
    // Celular: só os núcleos grandes rendem; mais threads caem nos pequenos e atrasam todos.
    return std::max(1, std::min(4, cores));
#else
    return std::max(1, std::min(8, cores > 2 ? cores - 1 : cores));
#endif
}

// Trechos com voz [início, fim) em amostras. Sem modelo de VAD: o áudio inteiro, em janelas de 30 s.
bool speechSpans(const Api& api, const ReadOptions& options, const std::vector<float>& audio,
                 std::vector<std::pair<int64_t, int64_t>>& spans, std::string& error) {
    const int64_t total = static_cast<int64_t>(audio.size());
    if (options.vad.empty()) {
        for (int64_t s = 0; s < total; s += 30 * kSampleRate) spans.emplace_back(s, std::min(total, s + 30 * kSampleRate));
        return true;
    }
    whisper_vad_context_params cparams = api.vadContextParams();
    cparams.n_threads = threadCount(options.threads);
    cparams.use_gpu = false;
    whisper_vad_context* vad = nullptr;
    if (options.vad.fd >= 0) {
        FdLoader state{options.vad.fd, options.vad.offset, options.vad.offset + options.vad.length};
        whisper_model_loader loader = fdLoader(state);
        vad = api.vadInitWithLoader(&loader, cparams);
    } else {
        vad = api.vadInit(options.vad.path.c_str(), cparams);
    }
    if (!vad) { error = "não deu para abrir o detector de voz"; return false; }
    whisper_vad_params params = api.vadParams();
    params.min_silence_duration_ms = 300;  // anúncios curtos e separados viram trechos separados
    params.speech_pad_ms = 0;              // a margem é posta aqui (kPadMs)
    params.max_speech_duration_s = 25;     // cabe numa janela do Whisper
    whisper_vad_segments* segments = api.vadSegments(vad, params, audio.data(), static_cast<int>(audio.size()));
    if (!segments) {
        api.vadFree(vad);
        error = "o detector de voz falhou";
        return false;
    }
    const int64_t pad = kPadMs * kSampleRate / 1000;
    const int n = api.vadCount(segments);
    for (int i = 0; i < n; ++i) {
        // Tempos do VAD em centésimos de segundo.
        const int64_t a = std::max<int64_t>(0, std::llround(api.vadT0(segments, i) / 100.0 * kSampleRate) - pad);
        const int64_t b = std::min<int64_t>(total, std::llround(api.vadT1(segments, i) / 100.0 * kSampleRate) + pad);
        if (b > a) spans.emplace_back(a, b);
    }
    api.vadFreeSegments(segments);
    api.vadFree(vad);
    return true;
}

}  // namespace

bool readGuide(const ReadOptions& options, const std::vector<float>& audio, ReadResult& result, std::string& error) {
    Api api;
    if (!loadApi(options.libraryDir, api, error)) return false;
    using clock = std::chrono::steady_clock;
    const auto t0 = clock::now();

    whisper_context_params cparams = api.contextDefaultParams();
    cparams.use_gpu = false;  // modelo pequeno: o processador basta
    whisper_context* ctx = nullptr;
    if (options.model.fd >= 0) {
        FdLoader state{options.model.fd, options.model.offset, options.model.offset + options.model.length};
        whisper_model_loader loader = fdLoader(state);
        ctx = api.initWithLoader(&loader, cparams);
    } else {
        ctx = api.initFromFile(options.model.path.c_str(), cparams);
    }
    if (!ctx) { error = "não deu para abrir o modelo de voz"; return false; }
    const auto t1 = clock::now();

    std::vector<std::pair<int64_t, int64_t>> spans;
    if (!speechSpans(api, options, audio, spans, error)) {
        api.free(ctx);
        return false;
    }

    whisper_full_params p = api.fullDefaultParams(WHISPER_SAMPLING_GREEDY);
    p.n_threads = threadCount(options.threads);
    p.print_progress = false;
    p.print_realtime = false;
    p.print_timestamps = false;
    p.print_special = false;
    p.translate = false;
    p.no_context = true;        // cada janela por si (não arrasta erro de uma para a seguinte)
    p.token_timestamps = true;  // tempo de cada palavra
    p.suppress_nst = true;      // sem "[música]", "(aplausos)"…
    p.language = options.language.empty() ? "auto" : options.language.c_str();
    if (!options.prompt.empty()) {
        p.initial_prompt = options.prompt.c_str();
        p.carry_initial_prompt = true;
    }
    const whisper_token eot = api.tokenEot(ctx);
    std::string language;
    // Cada trecho de fala é reconhecido sozinho (a janela do Whisper tem só ele): os tempos das palavras ficam certos
    // na música (início do trecho + tempo dentro dele) e um anúncio não se mistura com o seguinte. Medido na guia de
    // teste: juntar vários trechos numa janela é mais rápido, mas perde palavras e erra os tempos (LEIA-ME).
    for (const auto& [from, to] : spans) {
        if (api.full(ctx, p, audio.data() + from, static_cast<int>(to - from)) != 0) {
            api.free(ctx);
            error = "o reconhecimento de voz falhou";
            return false;
        }
        if (language.empty()) {
            // Idioma achado no 1º trecho vale para os outros: uma palavra solta ("Ponte") pode parecer de outra língua.
            language = api.langStr(api.langId(ctx));
            if (std::string(p.language) == "auto") p.language = language.c_str();
        }
        const int64_t offsetMs = from * 1000 / kSampleRate;
        const int segments = api.nSegments(ctx);
        for (int s = 0; s < segments; ++s) {
            const float noSpeech = api.noSpeechProb(ctx, s);
            Word word{};
            int tokens = 0;
            double probabilitySum = 0;
            auto flush = [&] {
                if (tokens > 0 && !word.text.empty()) {
                    word.probability = static_cast<float>(probabilitySum / tokens * (1.0 - noSpeech));
                    result.words.push_back(word);
                }
                word = Word{};
                tokens = 0;
                probabilitySum = 0;
            };
            const int n = api.nTokens(ctx, s);
            for (int t = 0; t < n; ++t) {
                const whisper_token_data data = api.tokenData(ctx, s, t);
                if (data.id >= eot) continue;  // especiais: início, fim, tempo, idioma…
                std::string text = api.tokenText(ctx, s, t);
                // Palavra nova quando o pedaço começa com espaço (o tokenizador do Whisper marca assim).
                if (!text.empty() && text[0] == ' ') {
                    flush();
                    text.erase(0, 1);
                }
                if (text.empty()) continue;
                if (tokens == 0) word.startMs = offsetMs + data.t0 * 10;  // t0/t1 em centésimos de segundo
                word.endMs = std::max<int64_t>(offsetMs + data.t1 * 10, word.startMs);
                word.text += text;
                probabilitySum += data.p;
                ++tokens;
            }
            flush();
        }
    }
    result.language = language.empty() ? options.language : language;
    result.spans = static_cast<int>(spans.size());
    api.free(ctx);
    const auto t2 = clock::now();
    result.openSeconds = std::chrono::duration<double>(t1 - t0).count();
    result.recognizeSeconds = std::chrono::duration<double>(t2 - t1).count();
    return true;
}

}  // namespace guide
}  // namespace trakvion
