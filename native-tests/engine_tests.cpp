// Testes do núcleo do motor (sem Oboe). Compilados com o NDK e executados no aparelho:
// veja native-tests/run-device-tests.sh.
//
// Desde a Etapa 3.3 o mixer lê de sessões em streaming. As fontes de teste geram o PCM sob
// demanda (nada da faixa inteira fica na memória do teste) e podem simular armazenamento lento e
// falhas de leitura. Muitos testes usam amostras "codificadas": o valor de cada frame identifica a
// posição de origem, o que permite provar que não há perda, repetição, blocos antigos depois de
// uma busca nem faixas fora de sincronia.

#include <dirent.h>
#include <fcntl.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <climits>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <functional>
#include <memory>
#include <new>
#include <thread>
#include <vector>

#include <string>
#include "engine/FdSource.h"
#include "engine/Metronome.h"
#include "engine/MixerCore.h"
#include "engine/PcmConvert.h"
#include "engine/PeakExtractor.h"
#include "engine/PresentationClock.h"
#include "engine/Resampler.h"
#include "engine/SpscRing.h"
#include "engine/StreamingSession.h"
#include "engine/TrackLoader.h"
#include "engine/TrackStreamReader.h"
#include "engine/Transposer.h"

// Contadores globais de alocação: provam que render() não aloca e que falhas e destruições não
// deixam memória presa. `tCountThisThread` restringe a contagem à thread que simula o áudio.
static std::atomic<long> gAllocations{0};
static std::atomic<long> gLiveAllocations{0};
static thread_local bool tCountThisThread = false;
static std::atomic<long> gThreadAllocations{0};

static void* countedAlloc(size_t size, bool throwing) {
    void* p = std::malloc(size ? size : 1);
    if (p == nullptr) {
        if (throwing) throw std::bad_alloc();
        return nullptr;
    }
    gAllocations.fetch_add(1);
    gLiveAllocations.fetch_add(1);
    if (tCountThisThread) gThreadAllocations.fetch_add(1);
    return p;
}
void* operator new(size_t size) { return countedAlloc(size, true); }
void* operator new[](size_t size) { return countedAlloc(size, true); }
void* operator new(size_t size, const std::nothrow_t&) noexcept { return countedAlloc(size, false); }
void* operator new[](size_t size, const std::nothrow_t&) noexcept { return countedAlloc(size, false); }
void operator delete(void* p) noexcept {
    if (p == nullptr) return;
    gLiveAllocations.fetch_sub(1);
    std::free(p);
}
void operator delete[](void* p) noexcept { operator delete(p); }
void operator delete(void* p, size_t) noexcept { operator delete(p); }
void operator delete[](void* p, size_t) noexcept { operator delete(p); }

using namespace trakvion;

namespace {

int gFailures = 0;
int gChecks = 0;

#define CHECK(cond)                                                                 \
    do {                                                                            \
        ++gChecks;                                                                  \
        if (!(cond)) {                                                              \
            ++gFailures;                                                            \
            std::printf("  FALHA %s:%d: %s\n", __FILE__, __LINE__, #cond);          \
        }                                                                           \
    } while (0)

#define CHECK_NEAR(a, b, eps)                                                       \
    do {                                                                            \
        ++gChecks;                                                                  \
        const double va = (a), vb = (b);                                            \
        if (std::fabs(va - vb) > (eps)) {                                           \
            ++gFailures;                                                            \
            std::printf("  FALHA %s:%d: %s = %.9f, esperado %.9f\n", __FILE__,      \
                        __LINE__, #a, va, vb);                                      \
        }                                                                           \
    } while (0)

constexpr int64_t kNoLimit = INT64_MAX;
// Valores codificados: k / 2^24 é exato em float para k < 2^24.
constexpr double kCode = 1.0 / 16777216.0;

// ---- Fontes de teste -------------------------------------------------------------------------

using Gen = std::function<float(int64_t frame, int32_t channel)>;

struct SourceSpec {
    int32_t channels = 1;
    int32_t rate = 10000;
    int64_t frames = 0;
    Gen gen;
    int delayMs = 0;             // Atraso por leitura (armazenamento lento).
    int64_t failFromFrame = -1;  // Leituras que alcançam este frame falham.
    std::atomic<int>* closed = nullptr;
};

// F32 little-endian gerado sob demanda.
ReadAtFn proceduralReader(const SourceSpec& spec) {
    const Gen gen = spec.gen;
    const int32_t channels = spec.channels;
    const int64_t frames = spec.frames;
    const int delay = spec.delayMs;
    const int64_t failFrom = spec.failFromFrame;
    return [=](int64_t offset, uint8_t* buffer, int64_t length) -> int64_t {
        if (delay > 0) std::this_thread::sleep_for(std::chrono::milliseconds(delay));
        const int64_t frameBytes = 4LL * channels;
        const int64_t total = frames * frameBytes;
        if (offset >= total) return 0;
        if (failFrom >= 0 && offset + length > failFrom * frameBytes) return -1;
        const int64_t n = std::min(length, total - offset);
        for (int64_t b = 0; b < n;) {
            const int64_t byte = offset + b;
            const int64_t sample = byte / 4;
            const int64_t within = byte % 4;
            const float value = gen(sample / channels, static_cast<int32_t>(sample % channels));
            uint8_t bytes[4];
            std::memcpy(bytes, &value, 4);
            const int64_t take = std::min<int64_t>(4 - within, n - b);
            std::memcpy(buffer + b, bytes + within, static_cast<size_t>(take));
            b += take;
        }
        return n;
    };
}

PcmSourceFormat f32Format(const SourceSpec& spec) {
    return {0, spec.frames * 4 * spec.channels, PcmEncoding::F32, spec.channels, spec.rate};
}

ReadAtFn memoryReader(const std::vector<uint8_t>& file) {
    return [&file](int64_t off, uint8_t* buf, int64_t len) -> int64_t {
        if (off >= static_cast<int64_t>(file.size())) return 0;
        const int64_t n = std::min<int64_t>(len, static_cast<int64_t>(file.size()) - off);
        std::memcpy(buf, file.data() + off, static_cast<size_t>(n));
        return n;
    };
}

Gen constant(float left, float right = 0.0f) {
    return [=](int64_t, int32_t channel) { return channel == 0 ? left : right; };
}

// Valor = (frame + 1) / 2^24 nos dois canais (o +1 distingue o frame 0 do silêncio).
Gen codedMono() {
    return [](int64_t frame, int32_t) { return static_cast<float>((frame + 1) * kCode); };
}

// Só o canal direito, valor = (frame + 1) / 2^25: separável de uma faixa codedMono somada.
Gen codedRightOnly() {
    return [](int64_t frame, int32_t channel) { return channel == 1 ? static_cast<float>((frame + 1) * kCode / 2) : 0.0f; };
}

// Configuração de teste: a preparação reabastece até encher a fila e acorda a cada 1 ms.
StreamingConfig testConfig() {
    StreamingConfig config;
    config.ringMs = 4000;
    config.refillBelowMs = 4000;
    config.idleSleepMs = 1;
    return config;
}

std::unique_ptr<StreamingSession> makeSession(int32_t rate, const std::vector<SourceSpec>& specs,
                                              const StreamingConfig& config = testConfig(),
                                              int64_t budget = kNoLimit) {
    auto session = std::make_unique<StreamingSession>(rate, budget, config);
    for (const SourceSpec& spec : specs) {
        std::atomic<int>* closed = spec.closed;
        CHECK(session->addTrack(proceduralReader(spec), f32Format(spec), [closed] {
            if (closed != nullptr) closed->fetch_add(1);
        }) == kLoadOk);
    }
    CHECK(session->start() == kLoadOk);
    return session;
}

bool waitFor(const std::function<bool()>& condition, int timeoutMs = 5000) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeoutMs);
    while (!condition()) {
        if (std::chrono::steady_clock::now() > deadline) return false;
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return true;
}

// Espera a preparação encher as filas a partir de `position` (ou até o fim de cada faixa). Com a
// configuração de teste a fila enche por completo; com a real, a preparação para quando falta
// menos de um bloco para completar a fila.
bool waitFilled(StreamingSession* session, int64_t position) {
    const StreamingConfig& config = session->config();
    const int64_t slack = config.refillBelowMs >= config.ringMs ? 0 : config.chunkFrames;
    return waitFor([&] {
        if (!session->dataReady()) return false;
        for (size_t i = 0; i < session->trackCount(); ++i) {
            StreamTrack& track = session->track(i);
            const int64_t capacity = static_cast<int64_t>(track.ring.capacity()) / track.channels;
            const int64_t need = std::max<int64_t>(0, std::min(capacity - slack, track.frames - position));
            if (static_cast<int64_t>(session->bufferedFrames(i)) < need) return false;
        }
        return true;
    });
}

// Monta a sessão no mixer e espera os dados iniciais. Retorna o ponteiro para consultas.
StreamingSession* load(MixerCore& mixer, int32_t rate, const std::vector<SourceSpec>& specs,
                       const StreamingConfig& config = testConfig()) {
    auto session = makeSession(rate, specs, config);
    StreamingSession* raw = session.get();
    mixer.setSession(std::move(session));
    CHECK(waitFilled(raw, 0));
    return raw;
}

#ifdef __APPLE__
#include <mach/mach.h>
#endif

// Pastas do sistema para contar descritores abertos e threads (Android/Linux: /proc; Mac: /dev/fd e Mach).
#ifdef __APPLE__
constexpr const char* kFdDir = "/dev/fd";
constexpr const char* kTempTestFile = "/tmp/trakvion_fd_test.raw";
#else
constexpr const char* kFdDir = "/proc/self/fd";
constexpr const char* kTempTestFile = "/data/local/tmp/trakvion_fd_test.raw";
#endif

int countDirEntries(const char* path) {
    DIR* dir = opendir(path);
    if (dir == nullptr) return -1;
    int count = 0;
    while (readdir(dir) != nullptr) ++count;
    closedir(dir);
    return count;
}

int countThreads() {
#ifdef __APPLE__
    thread_act_array_t threads;
    mach_msg_type_number_t count = 0;
    if (task_threads(mach_task_self(), &threads, &count) != KERN_SUCCESS) return -1;
    for (mach_msg_type_number_t i = 0; i < count; ++i) mach_port_deallocate(mach_task_self(), threads[i]);
    vm_deallocate(mach_task_self(), reinterpret_cast<vm_address_t>(threads), sizeof(thread_t) * count);
    return static_cast<int>(count);
#else
    return countDirEntries("/proc/self/task");
#endif
}

// ---- Testes preservados das etapas 3.1 e 3.2 --------------------------------------------------

void testPcmConversion() {
    std::printf("Conversão PCM\n");
    const uint8_t s16[] = {0x00, 0x80, 0xFF, 0x7F, 0x00, 0x00};
    float out[3];
    convertToFloat(s16, PcmEncoding::S16, 3, out);
    CHECK_NEAR(out[0], -1.0, 1e-7);
    CHECK_NEAR(out[1], 32767.0 / 32768.0, 1e-7);
    CHECK_NEAR(out[2], 0.0, 1e-7);

    const uint8_t s24[] = {0x00, 0x00, 0x80, 0xFF, 0xFF, 0x7F, 0xFF, 0xFF, 0xFF};
    convertToFloat(s24, PcmEncoding::S24, 3, out);
    CHECK_NEAR(out[0], -1.0, 1e-7);
    CHECK_NEAR(out[1], 8388607.0 / 8388608.0, 1e-7);
    CHECK_NEAR(out[2], -1.0 / 8388608.0, 1e-9);

    const uint8_t u8[] = {0, 128, 255};
    convertToFloat(u8, PcmEncoding::U8, 3, out);
    CHECK_NEAR(out[0], -1.0, 1e-7);
    CHECK_NEAR(out[1], 0.0, 1e-7);
    CHECK_NEAR(out[2], 127.0 / 128.0, 1e-7);

    const uint8_t s32[] = {0x00, 0x00, 0x00, 0x80, 0x00, 0x00, 0x00, 0x40};
    convertToFloat(s32, PcmEncoding::S32, 2, out);
    CHECK_NEAR(out[0], -1.0, 1e-7);
    CHECK_NEAR(out[1], 0.5, 1e-7);

    const float f32src[3] = {0.25f, NAN, INFINITY};
    uint8_t f32bytes[12];
    std::memcpy(f32bytes, f32src, sizeof(f32bytes));
    convertToFloat(f32bytes, PcmEncoding::F32, 3, out);
    CHECK_NEAR(out[0], 0.25, 1e-7);
    CHECK_NEAR(out[1], 0.0, 1e-7);
    CHECK_NEAR(out[2], 0.0, 1e-7);
}

void testMixesSeveralTracks() {
    std::printf("Mistura de várias faixas em blocos\n");
    MixerCore mixer;
    load(mixer, 48000, {{1, 48000, 100, constant(0.25f)}, {2, 48000, 100, constant(0.10f, -0.10f)},
                        {1, 48000, 100, constant(0.05f)}});
    float out[64 * 2];
    mixer.render(out, 64);  // Parado: silêncio e posição inalterada.
    CHECK_NEAR(out[0], 0.0, 1e-9);
    CHECK(mixer.positionFrames() == 0);

    mixer.play();
    mixer.render(out, 64);
    CHECK_NEAR(out[0], 0.40, 1e-6);   // L = 0.25 + 0.10 + 0.05
    CHECK_NEAR(out[1], 0.20, 1e-6);   // R = 0.25 - 0.10 + 0.05
    CHECK_NEAR(out[126], 0.40, 1e-6);
    CHECK(mixer.positionFrames() == 64);
}

void testPositionAdvancesByFrames() {
    std::printf("Posição avança por frames\n");
    MixerCore mixer;
    load(mixer, 44100, {{1, 44100, 1000, codedMono()}});
    mixer.play();
    float out[96 * 2];
    int64_t expected = 0;
    for (int32_t size : {96, 17, 1, 64, 96}) {
        mixer.render(out, size);
        CHECK_NEAR(out[0], (expected + 1) * kCode, 1e-12);  // Primeiro frame do bloco = posição anterior.
        expected += size;
        CHECK(mixer.positionFrames() == expected);
    }
}

void testPauseAndResume() {
    std::printf("Pausa e retomada (sem fade, comportamento da 3.1)\n");
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    load(mixer, 44100, {{1, 44100, 1000, codedMono()}});
    float out[50 * 2];

    mixer.play();
    mixer.render(out, 50);
    mixer.pause();
    mixer.render(out, 50);
    CHECK_NEAR(out[0], 0.0, 1e-12);
    CHECK_NEAR(out[99], 0.0, 1e-12);
    CHECK(mixer.positionFrames() == 50);

    mixer.play();
    mixer.render(out, 50);
    CHECK_NEAR(out[0], 51 * kCode, 1e-12);
    CHECK(mixer.positionFrames() == 100);
}

void testStopAndRestart() {
    std::printf("Stop e reinício (pausa + volta ao início)\n");
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    StreamingSession* session = load(mixer, 44100, {{1, 44100, 1000, codedMono()}});
    float out[40 * 2];

    mixer.play();
    mixer.render(out, 40);
    mixer.render(out, 40);
    mixer.pause();
    mixer.render(out, 40);
    mixer.seek(0);  // Como AudioEngine::stop() faz depois do fade.
    CHECK(mixer.positionFrames() == 0);
    CHECK(waitFilled(session, 0));
    CHECK(!mixer.isPlaying());
    CHECK(mixer.isSilent());

    mixer.play();
    mixer.render(out, 40);
    CHECK_NEAR(out[0], 1 * kCode, 1e-12);
    CHECK_NEAR(out[2], 2 * kCode, 1e-12);
    CHECK(mixer.positionFrames() == 40);
}

void testDifferentDurations() {
    std::printf("Faixa que termina antes das outras\n");
    MixerCore mixer;
    load(mixer, 44100, {{1, 44100, 50, constant(0.3f)}, {1, 44100, 120, constant(0.2f)}});
    CHECK(mixer.totalFrames() == 120);

    float out[100 * 2];
    mixer.play();
    mixer.render(out, 100);
    CHECK_NEAR(out[2 * 49], 0.5, 1e-6);   // Ambas tocando.
    CHECK_NEAR(out[2 * 50], 0.2, 1e-6);   // A curta terminou: só a longa.
    CHECK_NEAR(out[2 * 99], 0.2, 1e-6);
    CHECK(!mixer.consumeFinished());

    mixer.render(out, 100);
    CHECK_NEAR(out[2 * 19], 0.2, 1e-6);   // Últimos frames da sessão.
    CHECK_NEAR(out[2 * 20], 0.0, 1e-9);   // Depois do fim: silêncio.
    CHECK(mixer.positionFrames() == 120);
    CHECK(!mixer.isPlaying());
    CHECK(mixer.consumeFinished());
    CHECK(!mixer.consumeFinished());      // Só uma vez.
    CHECK(mixer.underrunCount() == 0);
}

void testResamplerAndReferenceLoader() {
    std::printf("Conversão de taxa e carregador de referência\n");
    CHECK(resampledFrameCount(44100, 44100, 48000) == 48000);
    CHECK(resampledFrameCount(48000, 48000, 44100) == 44100);
    CHECK(resampledFrameCount(1, 22050, 48000) == 3);
    CHECK(resampledFrameCount(100, 48000, 48000) == 100);

    const int32_t inRate = 44100, outRate = 48000;
    const int64_t inFrames = 4410;
    std::vector<float> in(inFrames);
    for (int64_t i = 0; i < inFrames; ++i) in[i] = static_cast<float>(std::sin(2.0 * M_PI * 1000.0 * i / inRate));
    const int64_t outFrames = resampledFrameCount(inFrames, inRate, outRate);
    std::vector<float> out(outFrames);
    resampleHermite(in.data(), inFrames, 1, inRate, outRate, out.data(), outFrames);
    double maxError = 0;
    for (int64_t i = 10; i < outFrames - 10; ++i) {
        maxError = std::max(maxError, std::fabs(out[i] - std::sin(2.0 * M_PI * 1000.0 * i / outRate)));
    }
    std::printf("  erro máximo do seno 1 kHz 44,1→48 kHz: %.6f\n", maxError);
    CHECK(maxError < 0.002);

    std::vector<uint8_t> file(100 + 4 * 1000, 0);
    for (int i = 0; i < 1000; ++i) {
        const int16_t l = 8192, r = -8192;
        std::memcpy(&file[100 + i * 4], &l, 2);
        std::memcpy(&file[100 + i * 4 + 2], &r, 2);
    }
    TrackData track;
    CHECK(loadPcmTrack(memoryReader(file), {100, 4000, PcmEncoding::S16, 2, 22050}, 44100, kNoLimit, track) == kLoadOk);
    CHECK(track.frames == 2000);
    CHECK_NEAR(track.samples[2 * 777], 0.25, 1e-6);
    CHECK_NEAR(track.samples[2 * 777 + 1], -0.25, 1e-6);
}

void testGainAndClipping() {
    std::printf("Ganho e prevenção de clipping\n");
    CHECK_NEAR(MixerCore::softClip(0.5f), 0.5, 1e-9);
    CHECK_NEAR(MixerCore::softClip(-0.8f), -0.8, 1e-7);
    CHECK(MixerCore::softClip(4.0f) <= 1.0f);
    CHECK(MixerCore::softClip(-4.0f) >= -1.0f);
    CHECK(MixerCore::softClip(1.0f) > MixerCore::softClip(0.95f));

    MixerCore mixer;
    std::vector<SourceSpec> specs(4, SourceSpec{2, 48000, 2000, constant(0.5f, -0.5f)});
    load(mixer, 48000, specs);
    static float out[800 * 2];
    mixer.play();
    mixer.render(out, 100);
    float peak = 0;
    for (int i = 0; i < 200; ++i) peak = std::max(peak, std::fabs(out[i]));
    std::printf("  pico com 4 faixas a 0,5 (soma 2,0): %.6f\n", peak);
    CHECK(peak <= 1.0f);
    CHECK(peak > 0.95f);

    // Desde a 3.10 o Master muda com rampa (20 ms por unidade: 0,75 em 720 frames a 48 kHz), sem
    // degrau; ao fim da rampa vale exatamente 2,0 × 0,25.
    mixer.setMasterGain(0.25f);
    mixer.render(out, 800);
    CHECK(out[0] > 0.9f);  // Primeiro frame ainda perto do ganho anterior (limitado a 1).
    CHECK_NEAR(out[2 * 799], 0.5, 1e-6);
    CHECK_NEAR(out[2 * 799 + 1], -0.5, 1e-6);
}

void testSessionSwapWhileRendering() {
    std::printf("Troca de sessão com a thread de áudio ativa\n");
    MixerCore mixer;
    std::atomic<bool> running{true};
    std::atomic<int64_t> renders{0};
    std::thread audio([&] {
        float out[128 * 2];
        while (running.load()) {
            mixer.render(out, 128);
            renders.fetch_add(1);
        }
    });
    for (int i = 0; i < 100; ++i) {
        mixer.setSession(makeSession(48000, {{2, 48000, 4096 + i, constant(0.1f, 0.1f)}, {1, 48000, 2048, constant(0.1f)}}));
        mixer.play();
        if (i % 7 == 0) mixer.seek(i * 10);
        std::this_thread::yield();
    }
    mixer.setSession(nullptr);
    running.store(false);
    audio.join();
    std::printf("  100 sessões trocadas durante %lld callbacks simulados\n", static_cast<long long>(renders.load()));
    CHECK(renders.load() > 0);
    CHECK(mixer.totalFrames() == 0);
}

// ---- Fades (Etapa 3.2), preservados sobre o streaming -----------------------------------------

constexpr int32_t kFadeRate = 10000;
constexpr int32_t kFadeMs = 10;
constexpr int32_t kFadeFrames = 100;

StreamingSession* loadFade(MixerCore& mixer, const std::vector<SourceSpec>& specs) {
    mixer.setFadeDurationMs(kFadeMs);
    return load(mixer, kFadeRate, specs);
}

void testPauseFadePreservesPosition() {
    std::printf("Fade de pausa preserva a posição\n");
    MixerCore mixer;
    loadFade(mixer, {{1, kFadeRate, 10000, constant(0.5f)}});
    float out[300 * 2];

    mixer.play();
    mixer.render(out, 200);
    CHECK_NEAR(out[0], 0.5, 1e-6);

    mixer.pause();
    CHECK(!mixer.isSilent());
    mixer.render(out, 300);
    CHECK_NEAR(out[0], 0.5 * 0.99, 1e-5);
    bool monotonic = true;
    float maxStep = 0;
    for (int i = 1; i < 300; ++i) {
        const float drop = out[2 * (i - 1)] - out[2 * i];
        if (drop < -1e-7f) monotonic = false;
        maxStep = std::max(maxStep, std::fabs(drop));
    }
    CHECK(monotonic);
    CHECK(maxStep <= 0.5f / kFadeFrames + 1e-5f);
    CHECK_NEAR(out[2 * (kFadeFrames - 1)], 0.0, 1e-6);
    CHECK(mixer.positionFrames() == 200 + kFadeFrames - 1);
    CHECK(mixer.isSilent());

    const int64_t paused = mixer.positionFrames();
    mixer.render(out, 300);
    CHECK(mixer.positionFrames() == paused);
    CHECK_NEAR(out[0], 0.0, 1e-9);
}

void testResumeFadeKeepsSync() {
    std::printf("Retomada suave mantém as faixas alinhadas\n");
    MixerCore mixer;
    loadFade(mixer, {{1, kFadeRate, 10000, codedMono()}, {2, kFadeRate, 10000, codedRightOnly()}});
    float out[300 * 2];

    mixer.play();
    mixer.render(out, 250);
    mixer.pause();
    mixer.render(out, 200);
    const int64_t p = mixer.positionFrames();
    CHECK(p == 250 + kFadeFrames - 1);

    mixer.play();
    mixer.render(out, 300);
    for (int k : {0, 10, 50, 98}) {
        const double gain = (k + 1) * 0.01;
        CHECK_NEAR(out[2 * k], (p + k + 1) * kCode * gain, 1e-9);
        CHECK_NEAR(out[2 * k + 1] - out[2 * k], (p + k + 1) * kCode / 2 * gain, 1e-9);
    }
    for (int k : {99, 150, 299}) {
        CHECK_NEAR(out[2 * k], (p + k + 1) * kCode, 1e-12);
        CHECK_NEAR(out[2 * k + 1] - out[2 * k], (p + k + 1) * kCode / 2, 1e-12);
    }
    CHECK(mixer.positionFrames() == p + 300);
}

void testStopFadeReturnsToZero() {
    std::printf("Fade de parada volta ao início\n");
    MixerCore mixer;
    StreamingSession* session = loadFade(mixer, {{1, kFadeRate, 10000, constant(0.5f)}});
    float out[300 * 2];

    mixer.play();
    mixer.render(out, 200);
    mixer.pause();
    mixer.render(out, 300);
    CHECK_NEAR(out[0], 0.5 * 0.99, 1e-5);
    CHECK_NEAR(out[2 * (kFadeFrames - 1)], 0.0, 1e-6);
    mixer.seek(0);
    CHECK(mixer.positionFrames() == 0);
    CHECK(waitFilled(session, 0));
    CHECK(mixer.isSilent());

    mixer.play();
    mixer.render(out, 10);
    CHECK_NEAR(out[0], 0.5, 1e-6);  // Recomeço do frame 0: imediato.
    CHECK(mixer.positionFrames() == 10);
}

void testPauseDuringFadeIn() {
    std::printf("Pausa no meio do fade-in continua da mesma altura\n");
    MixerCore mixer;
    loadFade(mixer, {{1, kFadeRate, 10000, constant(0.5f)}});
    float out[300 * 2];

    mixer.play();
    mixer.render(out, 100);
    mixer.pause();
    mixer.render(out, 200);
    mixer.play();
    mixer.render(out, 40);
    CHECK_NEAR(out[2 * 39], 0.5 * 0.40, 1e-5);
    mixer.pause();
    mixer.render(out, 100);
    CHECK_NEAR(out[0], 0.5 * 0.39, 1e-5);
    CHECK_NEAR(out[2 * 39], 0.0, 1e-6);
    CHECK(mixer.isSilent());
}

void testEndOfSessionWithFades() {
    std::printf("Fim automático da sessão com fades ativos\n");
    MixerCore mixer;
    loadFade(mixer, {{1, kFadeRate, 300, constant(0.2f)}, {2, kFadeRate, 500, constant(0.1f, 0.1f)}});
    float out[1000 * 2];

    mixer.play();
    mixer.render(out, 200);
    mixer.pause();
    mixer.render(out, 200);
    mixer.play();
    mixer.render(out, 1000);
    CHECK(mixer.positionFrames() == 500);
    CHECK(!mixer.isPlaying());
    CHECK(mixer.consumeFinished());
    CHECK_NEAR(out[2 * 150], 0.1, 1e-6);
    CHECK_NEAR(out[2 * 250], 0.0, 1e-9);
}

void testSettleSilentWithoutCallbacks() {
    std::printf("Conclusão do fade com o stream parado\n");
    MixerCore mixer;
    loadFade(mixer, {{1, kFadeRate, 10000, constant(0.5f)}});
    float out[100 * 2];

    mixer.play();
    mixer.render(out, 100);
    mixer.pause();
    mixer.settleSilent();
    CHECK(mixer.isSilent());
    CHECK_NEAR(mixer.fadeGain(), 0.0, 1e-9);
    CHECK(mixer.positionFrames() == 100);
}

void testSeekWhilePlayingUsesFades() {
    std::printf("Busca tocando: fade-out, nova posição, fade-in\n");
    MixerCore mixer;
    StreamingSession* session = loadFade(mixer, {{1, kFadeRate, 20000, codedMono()}});
    float out[300 * 2];

    mixer.play();
    mixer.render(out, 200);
    mixer.pause();                     // AudioEngine::seek(): fade-out com o stream ligado...
    mixer.render(out, 300);
    CHECK(mixer.isSilent());
    mixer.seek(12000);                 // ...reposiciona...
    mixer.play();                      // ...e volta a tocar quando estiver pronto.
    mixer.render(out, 50);             // Ainda pode estar preparando: silêncio, relógio parado.
    CHECK(waitFilled(session, mixer.positionFrames()));
    const int64_t start = mixer.positionFrames();
    mixer.render(out, 300);
    CHECK(start >= 12000);
    CHECK_NEAR(out[0], (start + 1) * kCode * 0.01, 1e-9);  // Fade-in a partir da nova posição.
    CHECK_NEAR(out[2 * 150], (start + 151) * kCode, 1e-12);
}

// ---- Streaming: fila SPSC, leitor em blocos, memória -------------------------------------------

void testSpscRingConcurrency() {
    std::printf("Fila SPSC: produtor e consumidor em threads diferentes\n");
    SpscRing ring;
    CHECK(ring.allocate(1000));
    constexpr uint32_t kTotal = 2000000;
    std::atomic<bool> ok{true};
    std::thread producer([&] {
        float chunk[257];
        uint32_t next = 0;
        uint32_t seed = 7;
        while (next < kTotal) {
            seed = seed * 1103515245u + 12345u;
            const uint32_t want = std::min<uint32_t>(1 + (seed >> 16) % 257, kTotal - next);
            for (uint32_t i = 0; i < want; ++i) chunk[i] = static_cast<float>(next + i);
            next += static_cast<uint32_t>(ring.write(chunk, want));
        }
    });
    uint32_t expected = 0;
    uint32_t seed = 11;
    while (expected < kTotal) {
        seed = seed * 1103515245u + 12345u;
        const size_t want = std::min<size_t>(1 + (seed >> 16) % 300, ring.readable());
        if (want == 0) continue;
        const float* a;
        const float* b;
        size_t na, nb;
        ring.peek(want, a, na, b, nb);
        for (size_t i = 0; i < na; ++i) ok = ok && a[i] == static_cast<float>(expected++);
        for (size_t i = 0; i < nb; ++i) ok = ok && b[i] == static_cast<float>(expected++);
        ring.consume(want);
    }
    producer.join();
    CHECK(ok.load());              // Sem perda, repetição ou reordenação.
    CHECK(ring.readable() == 0);
    CHECK(std::atomic<uint64_t>::is_always_lock_free);
}

std::vector<uint8_t> makePcmFile(PcmEncoding encoding, int32_t channels, int64_t frames, uint32_t seed) {
    const int32_t bytes = bytesPerSample(encoding);
    std::vector<uint8_t> file(static_cast<size_t>(frames * channels * bytes));
    for (size_t i = 0; i < file.size(); ++i) {
        seed = seed * 1103515245u + 12345u;
        file[i] = static_cast<uint8_t>(seed >> 16);
    }
    if (encoding == PcmEncoding::F32) {  // Floats aleatórios podem ser NaN: substitui por valores válidos.
        for (int64_t i = 0; i < frames * channels; ++i) {
            const float value = static_cast<float>(std::sin(i * 0.001) * 0.7);
            std::memcpy(&file[i * 4], &value, 4);
        }
    }
    return file;
}

void testReaderMatchesReference() {
    std::printf("Leitor em blocos idêntico ao carregamento integral\n");
    struct Case {
        PcmEncoding encoding;
        int32_t channels;
        int32_t sourceRate;
        int32_t sessionRate;
    };
    const Case cases[] = {
        {PcmEncoding::S16, 2, 44100, 44100},
        {PcmEncoding::S24, 1, 22050, 44100},
        {PcmEncoding::F32, 2, 48000, 44100},
        {PcmEncoding::U8, 1, 44100, 48000},
        {PcmEncoding::S32, 2, 96000, 48000},
    };
    for (const Case& c : cases) {
        const int64_t frames = 20000;
        const std::vector<uint8_t> file = makePcmFile(c.encoding, c.channels, frames, 99);
        const PcmSourceFormat format{0, static_cast<int64_t>(file.size()), c.encoding, c.channels, c.sourceRate};
        TrackData reference;
        CHECK(loadPcmTrack(memoryReader(file), format, c.sessionRate, kNoLimit, reference) == kLoadOk);

        std::unique_ptr<TrackStreamReader> reader;
        CHECK(TrackStreamReader::create(memoryReader(file), format, c.sessionRate, reader) == kLoadOk);
        CHECK(reader->totalFrames() == reference.frames);
        ReaderScratch scratch;
        const int64_t window = reader->maxSourceWindow(4096);
        scratch.raw.resize(static_cast<size_t>(window * 8));
        scratch.window.resize(static_cast<size_t>(window * 2));
        std::vector<float> out(4096 * 2);

        // Blocos de tamanhos variados, atravessando muitas fronteiras.
        bool equal = true;
        int64_t position = 0;
        const int32_t sizes[] = {1, 7, 300, 4096, 13, 999};
        for (int i = 0; position < reference.frames; ++i) {
            const int32_t got = reader->produce(out.data(), sizes[i % 6], scratch);
            if (got <= 0) break;
            for (int64_t k = 0; k < got * c.channels; ++k) {
                equal = equal && out[k] == reference.samples[position * c.channels + k];
            }
            position += got;
        }
        CHECK(equal);
        CHECK(position == reference.frames);
        CHECK(reader->produce(out.data(), 100, scratch) == 0);  // Fim da faixa.

        // Busca para posições arbitrárias (inclusive fracionárias na origem).
        // Além do fim: a posição é limitada à duração e nada é produzido.
        reader->seek(reference.frames + 12345);
        CHECK(reader->position() == reference.frames);
        CHECK(reader->produce(out.data(), 100, scratch) == 0);
        for (int64_t target : {reference.frames / 2 + 345, int64_t{0}, reference.frames - 5, int64_t{777}}) {
            reader->seek(target);
            const int32_t got = reader->produce(out.data(), 1000, scratch);
            bool same = got == static_cast<int32_t>(std::min<int64_t>(1000, reference.frames - target));
            int64_t firstDiff = -1;
            for (int64_t k = 0; k < got * c.channels; ++k) {
                if (out[k] != reference.samples[target * c.channels + k] && firstDiff < 0) firstDiff = k;
            }
            same = same && firstDiff < 0;
            if (!same) {
                std::printf("  caso %d bits, %d canais, %d→%d Hz, alvo %lld: got=%d, primeira diferença no float %lld\n",
                            bytesPerSample(c.encoding) * 8, c.channels, c.sourceRate, c.sessionRate,
                            static_cast<long long>(target), got, static_cast<long long>(firstDiff));
            }
            CHECK(same);
        }
    }
}

void testMemoryIndependentOfDuration() {
    std::printf("Memória limitada independentemente da duração\n");
    const StreamingConfig config;  // Valores reais do app.
    auto shortSession = std::make_unique<StreamingSession>(44100, kNoLimit, config);
    auto longSession = std::make_unique<StreamingSession>(44100, kNoLimit, config);
    for (int i = 0; i < 4; ++i) {
        SourceSpec oneMinute{2, 44100, 44100LL * 60, constant(0.01f, 0.01f)};
        SourceSpec oneHour{2, 44100, 44100LL * 3600, constant(0.01f, 0.01f)};
        CHECK(shortSession->addTrack(proceduralReader(oneMinute), f32Format(oneMinute), {}) == kLoadOk);
        CHECK(longSession->addTrack(proceduralReader(oneHour), f32Format(oneHour), {}) == kLoadOk);
    }
    CHECK(shortSession->start() == kLoadOk);
    CHECK(longSession->start() == kLoadOk);
    std::printf("  4 faixas estéreo: 1 min = %lld bytes, 1 h = %lld bytes\n",
                static_cast<long long>(shortSession->usedBytes()), static_cast<long long>(longSession->usedBytes()));
    CHECK(shortSession->usedBytes() == longSession->usedBytes());
    // Inteira na memória, 1 h estéreo seria ~1,27 GB por faixa; aqui fica em torno de 2,8 MB no total.
    CHECK(longSession->usedBytes() < 4 * 1024 * 1024);

    // Tocar 10 s da sessão de 1 h não aloca nada novo.
    MixerCore mixer;
    StreamingSession* raw = longSession.get();
    mixer.setSession(std::move(longSession));
    CHECK(waitFilled(raw, 0));
    const long liveBefore = gLiveAllocations.load();
    static float out[441 * 2];
    mixer.play();
    for (int i = 0; i < 1000; ++i) {
        mixer.render(out, 441);
        if (i % 50 == 0) waitFilled(raw, mixer.positionFrames());
    }
    CHECK(mixer.positionFrames() == 441000);
    CHECK(gLiveAllocations.load() == liveBefore);
}

// Confere frame a frame que a saída é a sequência contínua de duas faixas codificadas. Frames em
// silêncio (pausa coletiva) não contam. Retorna a próxima posição esperada ou -1 em erro.
int64_t checkContiguous(const float* out, int32_t frames, int64_t next, bool& ok) {
    for (int32_t i = 0; i < frames; ++i) {
        const float left = out[2 * i];
        const float right = out[2 * i + 1];
        if (left == 0.0f && right == 0.0f) continue;
        const bool aligned = left == static_cast<float>((next + 1) * kCode) &&
                             std::fabs((right - left) - (next + 1) * kCode / 2) < 1e-12;
        if (!aligned && ok) {
            std::printf("  divergência no frame %lld: L=%.9g R-L=%.9g\n", static_cast<long long>(next),
                        left, right - left);
        }
        ok = ok && aligned;
        ++next;
    }
    return next;
}

void testContinuousConsumption() {
    std::printf("Leitura contínua com consumo progressivo e fila pequena\n");
    StreamingConfig config;
    config.ringMs = 200;
    config.refillBelowMs = 150;
    config.prefillMs = 100;
    config.resumeAfterUnderrunMs = 50;
    config.idleSleepMs = 1;
    MixerCore mixer;
    mixer.setFadeDurationMs(0);  // Valores exatos: cada frame ou é áudio inteiro ou silêncio.
    load(mixer, 10000, {{1, 10000, 600000, codedMono()}, {2, 10000, 600000, codedRightOnly()}}, config);

    float out[256 * 2];
    bool ok = true;
    int64_t next = 0;
    mixer.play();
    while (mixer.positionFrames() < 300000) {  // 30 s de áudio, 15× a capacidade da fila.
        mixer.render(out, 256);
        next = checkContiguous(out, 256, next, ok);
        std::this_thread::sleep_for(std::chrono::microseconds(500));
    }
    CHECK(ok);
    CHECK(next == mixer.positionFrames());  // Relógio = frames realmente tocados.
    std::printf("  underruns: %d\n", mixer.underrunCount());
}

void testUnderrunHoldsAllTracks() {
    std::printf("Fila vazia: pausa coletiva sem desalinhar as faixas\n");
    StreamingConfig config;
    config.ringMs = 100;
    config.refillBelowMs = 100;
    config.prefillMs = 50;
    config.resumeAfterUnderrunMs = 30;
    config.chunkFrames = 256;
    config.idleSleepMs = 1;
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    SourceSpec a{1, 10000, 200000, codedMono()};
    SourceSpec b{2, 10000, 200000, codedRightOnly()};
    b.delayMs = 15;  // Uma faixa lenta: o consumo é mais rápido que o abastecimento.
    load(mixer, 10000, {a, b}, config);

    float out[128 * 2];
    bool ok = true;
    bool sawBuffering = false;
    int64_t next = 0;
    mixer.play();
    for (int i = 0; i < 3000; ++i) {
        const int64_t before = mixer.positionFrames();
        mixer.render(out, 128);
        const int64_t after = mixer.positionFrames();
        int nonSilent = 0;
        for (int k = 0; k < 128; ++k) nonSilent += (out[2 * k] != 0.0f || out[2 * k + 1] != 0.0f);
        ok = ok && (after - before) == nonSilent;  // O relógio só anda com áudio de verdade.
        next = checkContiguous(out, 128, next, ok);
        sawBuffering = sawBuffering || mixer.isBuffering();
    }
    CHECK(ok);
    CHECK(mixer.underrunCount() > 0);
    CHECK(sawBuffering);
    CHECK(next == mixer.positionFrames());
    std::printf("  underruns: %d, posição %lld após 3000 callbacks\n", mixer.underrunCount(),
                static_cast<long long>(mixer.positionFrames()));
}

// ---- Busca --------------------------------------------------------------------------------------

struct SeekFixture {
    MixerCore mixer;
    StreamingSession* session = nullptr;
    float out[512 * 2];

    SeekFixture() {
        mixer.setFadeDurationMs(0);
        session = load(mixer, 10000, {{1, 10000, 100000, codedMono()}, {2, 10000, 100000, codedRightOnly()}});
    }
    // Busca como o AudioEngine (pausa antes se tocando) e espera os dados novos.
    void seekTo(int64_t frame) {
        const bool playing = mixer.isPlaying();
        mixer.pause();
        mixer.render(out, 16);
        mixer.seek(frame);
        CHECK(waitFilled(session, frame));
        if (playing) mixer.play();
    }
    // Renderiza `frames` e confere continuidade a partir de `from`.
    bool playFrom(int64_t from, int32_t frames) {
        bool ok = true;
        int64_t next = from;
        while (frames > 0) {
            const int32_t n = std::min(frames, 512);
            mixer.render(out, n);
            next = checkContiguous(out, n, next, ok);
            frames -= n;
        }
        return ok && next == mixer.positionFrames();
    }
};

void testSeekForwardBackward() {
    std::printf("Busca para frente e para trás durante a reprodução\n");
    SeekFixture f;
    f.mixer.play();
    CHECK(f.playFrom(0, 1000));
    f.seekTo(50000);
    CHECK(f.mixer.positionFrames() == 50000);
    CHECK(f.playFrom(50000, 5000));   // Atravessa várias voltas da fila: nenhum bloco antigo.
    f.seekTo(20000);
    CHECK(f.mixer.positionFrames() == 20000);
    CHECK(f.playFrom(20000, 5000));
    f.seekTo(99990);                  // Perto do fim.
    CHECK(f.playFrom(99990, 10));
    CHECK(f.mixer.consumeFinished());
    f.seekTo(200000);                 // Além do fim: limitado à duração.
    CHECK(f.mixer.positionFrames() == 100000);
}

void testSeekWhilePaused() {
    std::printf("Busca com a sessão pausada\n");
    SeekFixture f;
    f.mixer.play();
    CHECK(f.playFrom(0, 300));
    f.mixer.pause();
    f.mixer.render(f.out, 16);
    f.seekTo(70000);
    CHECK(f.mixer.positionFrames() == 70000);
    CHECK(!f.mixer.isPlaying());
    f.mixer.render(f.out, 100);       // Pausado: silêncio e posição parada.
    CHECK_NEAR(f.out[0], 0.0, 1e-12);
    CHECK(f.mixer.positionFrames() == 70000);
    f.mixer.play();
    CHECK(f.playFrom(70000, 3000));
}

void testRapidConsecutiveSeeks() {
    std::printf("Buscas consecutivas rápidas: só a última vale\n");
    SeekFixture f;
    f.mixer.play();
    CHECK(f.playFrom(0, 500));
    f.mixer.pause();
    f.mixer.render(f.out, 16);
    uint32_t seed = 3;
    int64_t last = 0;
    for (int i = 0; i < 50; ++i) {    // Sem esperar os dados entre uma e outra.
        seed = seed * 1103515245u + 12345u;
        last = (seed >> 8) % 90000;
        f.mixer.seek(last);
        f.mixer.render(f.out, 16);    // Callbacks continuam rodando durante as buscas.
    }
    CHECK(waitFilled(f.session, last));
    CHECK(f.mixer.positionFrames() == last);
    f.mixer.play();
    CHECK(f.playFrom(last, 8000));
}

void testDifferentRatesStayInSync() {
    std::printf("Faixas com taxas diferentes sincronizadas após buscas\n");
    // A: 10 kHz codificada; C: 5 kHz no canal direito, convertida para 10 kHz.
    SourceSpec a{1, 10000, 40000, codedMono()};
    SourceSpec c{2, 5000, 20000, codedRightOnly()};
    TrackData reference;
    CHECK(loadPcmTrack(proceduralReader(c), f32Format(c), 10000, kNoLimit, reference) == kLoadOk);

    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    StreamingSession* session = load(mixer, 10000, {a, c});
    float out[1000 * 2];
    mixer.play();
    for (int64_t target : {int64_t{0}, int64_t{12345}, int64_t{3001}, int64_t{30000}}) {
        mixer.pause();
        mixer.render(out, 8);
        mixer.seek(target);
        CHECK(waitFilled(session, target));
        mixer.play();
        mixer.render(out, 1000);
        bool ok = true;
        for (int k = 0; k < 1000; ++k) {
            const int64_t frame = target + k;
            ok = ok && out[2 * k] == static_cast<float>((frame + 1) * kCode);
            ok = ok && std::fabs((out[2 * k + 1] - out[2 * k]) - reference.samples[2 * frame + 1]) < 1e-9;
        }
        CHECK(ok);
    }
}

// ---- Proteção de memória e falhas --------------------------------------------------------------

void testOverflowAndBudget() {
    std::printf("Estouro aritmético e orçamento agregado\n");
    CHECK(resampledFrameCount(INT64_MAX / 2, 44100, 48000) == -1);
    CHECK(estimateLoadPeakBytes({0, INT64_MAX, PcmEncoding::F32, 2, 48000}, 44100) == kLoadTooLarge);
    CHECK(estimateLoadPeakBytes({INT64_MAX - 5, 100, PcmEncoding::S16, 1, 44100}, 44100) == kLoadInvalid);
    CHECK(estimateLoadPeakBytes({0, -100, PcmEncoding::S16, 1, 44100}, 44100) == kLoadInvalid);
    CHECK(estimateLoadPeakBytes({0, 100, PcmEncoding::S16, 1, 800000}, 44100) == kLoadInvalid);
    CHECK(estimateLoadPeakBytes({0, 100, static_cast<PcmEncoding>(9), 1, 44100}, 44100) == kLoadUnsupported);
    CHECK(estimateLoadPeakBytes({44, 4000, PcmEncoding::S16, 2, 44100}, 44100) == 12000);

    const long liveBefore = gLiveAllocations.load();
    {
        const ReadAtFn none = [](int64_t, uint8_t*, int64_t) -> int64_t { return 0; };
        // Tamanho impossível na conversão de taxa: recusado sem alocar filas.
        StreamingSession huge(44100, kNoLimit);
        CHECK(huge.addTrack(none, {0, INT64_MAX - 7, PcmEncoding::S16, 2, 48000}, {}) == kLoadTooLarge);
        CHECK(huge.addTrack(none, {0, 100, PcmEncoding::S16, 3, 44100}, {}) == kLoadUnsupported);
        CHECK(huge.addTrack(none, {-4, 100, PcmEncoding::S16, 1, 44100}, {}) == kLoadInvalid);
        // Uma faixa de 1 h é aceita: só a fila de 2 s conta, não a duração.
        CHECK(huge.addTrack(none, {0, 44100LL * 3600 * 4, PcmEncoding::S16, 2, 44100}, {}) == kLoadOk);

        // Orçamento agregado: a segunda faixa não cabe junto com a primeira.
        const StreamingConfig config;
        const int64_t oneTrack = StreamingSession::ringFrames(44100, kNoLimit, config) * 2 * 4 + config.trackOverheadBytes +
                                 StreamingSession::scratchBytes(config.chunkFrames, config.chunkFrames + 5);
        StreamingSession tight(44100, oneTrack + 1000, config);
        CHECK(tight.addTrack(none, {0, 44100LL * 600 * 4, PcmEncoding::S16, 2, 44100}, {}) == kLoadOk);
        CHECK(tight.addTrack(none, {0, 44100LL * 600 * 4, PcmEncoding::S16, 2, 44100}, {}) == kLoadOverBudget);
        CHECK(tight.usedBytes() <= tight.budgetBytes());

        StreamingConfig few;
        few.maxTracks = 2;
        StreamingSession limited(44100, kNoLimit, few);
        CHECK(limited.addTrack(none, {0, 400, PcmEncoding::S16, 1, 44100}, {}) == kLoadOk);
        CHECK(limited.addTrack(none, {0, 400, PcmEncoding::S16, 1, 44100}, {}) == kLoadOk);
        CHECK(limited.addTrack(none, {0, 400, PcmEncoding::S16, 1, 44100}, {}) == kLoadTooManyTracks);
    }
    CHECK(gLiveAllocations.load() == liveBefore);  // Recusas e destruição não deixam memória presa.
}

void testReadFailureDuringPlayback() {
    std::printf("Falha de leitura durante a reprodução\n");
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    SourceSpec ok{1, 10000, 100000, codedMono()};
    SourceSpec failing{2, 10000, 100000, codedRightOnly()};
    failing.failFromFrame = 30000;
    StreamingConfig config = testConfig();
    config.ringMs = 1000;  // A fila (1 s) enche antes do ponto da falha (3 s).
    config.refillBelowMs = 1000;
    load(mixer, 10000, {ok, failing}, config);
    float out[512 * 2];
    mixer.play();
    bool aligned = true;
    int64_t next = 0;
    for (int i = 0; i < 200 && mixer.streamError() == 0; ++i) {
        mixer.render(out, 512);
        next = checkContiguous(out, 512, next, aligned);
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    CHECK(waitFor([&] { return mixer.streamError() != 0; }));
    CHECK(mixer.streamError() == kLoadReadError);
    CHECK(mixer.streamErrorTrack() == 1);
    CHECK(!mixer.dataReady());
    const int64_t frozen = mixer.positionFrames();
    mixer.render(out, 512);
    CHECK_NEAR(out[0], 0.0, 1e-12);          // Nada mais é lido: silêncio.
    CHECK(mixer.positionFrames() == frozen);  // Relógio parado.
    CHECK(mixer.isBuffering());
    CHECK(aligned);
    CHECK(frozen <= 30000);
}

void testInaccessibleSourcesAndDescriptors() {
    std::printf("Fontes inacessíveis, sem busca e descritores liberados\n");
    FdSource source;
    CHECK(openFdSource(-1, 0, source) == kLoadInvalid);
    CHECK(openFdSource(987654, 0, source) == kLoadReadError);  // Descritor inexistente.
    int pipeFds[2];
    CHECK(pipe(pipeFds) == 0);
    CHECK(openFdSource(pipeFds[0], 0, source) == kLoadNotSeekable);
    close(pipeFds[0]);
    close(pipeFds[1]);

    const char* path = kTempTestFile;
    {
        std::vector<float> samples(20000);
        for (size_t i = 0; i < samples.size(); ++i) samples[i] = static_cast<float>((i + 1) * kCode);
        FILE* file = std::fopen(path, "wb");
        CHECK(file != nullptr);
        if (file == nullptr) return;
        std::fwrite(samples.data(), sizeof(float), samples.size(), file);
        std::fclose(file);
    }
    const int fdsBefore = countDirEntries(kFdDir);
    const int threadsBefore = countThreads();
    {
        MixerCore mixer;
        mixer.setFadeDurationMs(0);
        auto session = std::make_unique<StreamingSession>(10000, kNoLimit, testConfig());
        for (int i = 0; i < 3; ++i) {
            const int fd = open(path, O_RDONLY);
            CHECK(fd >= 0);
            CHECK(openFdSource(fd, 0, source) == kLoadOk);
            close(fd);  // O motor ficou com a própria cópia.
            CHECK(session->addTrack(source.readAt, {0, 80000, PcmEncoding::F32, 1, 10000}, source.close) == kLoadOk);
        }
        CHECK(session->start() == kLoadOk);
        StreamingSession* raw = session.get();
        mixer.setSession(std::move(session));
        CHECK(waitFilled(raw, 0));
        CHECK(countDirEntries(kFdDir) == fdsBefore + 3);
        CHECK(countThreads() == threadsBefore + 1);  // Uma thread de preparação.
        float out[64 * 2];
        mixer.play();
        mixer.render(out, 64);
        CHECK_NEAR(out[0], 3 * kCode, 1e-12);  // Três faixas iguais somadas.
        mixer.setSession(nullptr);
    }
    CHECK(countDirEntries(kFdDir) == fdsBefore);         // Descritores fechados.
    CHECK(countThreads() == threadsBefore);   // Thread encerrada.
    unlink(path);
}

void testCancellationDuringPreparation() {
    std::printf("Cancelamento durante a preparação (stop, troca de sessão)\n");
    std::atomic<int> closed{0};
    std::vector<SourceSpec> slow(4, SourceSpec{2, 44100, 44100 * 60, constant(0.1f, 0.1f)});
    for (SourceSpec& spec : slow) {
        spec.delayMs = 40;
        spec.closed = &closed;
    }
    // Destruir no meio do pré-preenchimento: a thread sai depois de no máximo uma leitura.
    const auto start = std::chrono::steady_clock::now();
    {
        auto session = makeSession(44100, slow);
        std::this_thread::sleep_for(std::chrono::milliseconds(60));
        CHECK(!session->dataReady());
    }
    const auto elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - start).count();
    std::printf("  sessão destruída em %lld ms durante leituras lentas\n", static_cast<long long>(elapsed));
    CHECK(elapsed < 400);
    CHECK(closed.load() == 4);

    // Buscas durante o pré-preenchimento: o trabalho antigo é descartado e só a última fica pronta.
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    SourceSpec coded{1, 10000, 100000, codedMono()};
    coded.delayMs = 5;
    auto session = makeSession(10000, {coded});
    StreamingSession* raw = session.get();
    mixer.setSession(std::move(session));
    mixer.seek(40000);
    mixer.seek(10000);
    mixer.seek(60000);
    CHECK(waitFor([&] { return raw->dataReady(); }));
    mixer.play();
    float out[64 * 2];
    mixer.render(out, 64);
    CHECK_NEAR(out[0], 60001 * kCode, 1e-12);
    // Troca de sessão enquanto a preparação lê: a anterior é destruída sem vazar.
    mixer.setSession(makeSession(10000, {coded}));
    mixer.setSession(nullptr);
}

void testCallbackWithoutAllocationOrBlocking() {
    std::printf("Callback sem alocação, sem I/O e sem esperar a preparação\n");
    MixerCore mixer;
    std::vector<SourceSpec> specs;
    for (int i = 0; i < 4; ++i) {
        SourceSpec spec{i % 2 + 1, 10000, 100000, constant(0.1f, 0.05f)};
        spec.delayMs = (i == 0) ? 30 : 0;  // A preparação passa boa parte do tempo presa numa leitura lenta.
        specs.push_back(spec);
    }
    StreamingConfig config = testConfig();
    config.ringMs = 300;
    config.refillBelowMs = 300;
    config.prefillMs = 100;
    StreamingSession* session = load(mixer, 10000, specs, config);
    (void)session;

    std::atomic<bool> running{true};
    std::atomic<long long> worstMicros{0};
    std::thread audio([&] {
        tCountThisThread = true;
        static float out[256 * 2];
        while (running.load()) {
            const auto t0 = std::chrono::steady_clock::now();
            mixer.render(out, 256);
            const auto micros = std::chrono::duration_cast<std::chrono::microseconds>(std::chrono::steady_clock::now() - t0).count();
            if (micros > worstMicros.load()) worstMicros.store(micros);
            std::this_thread::sleep_for(std::chrono::milliseconds(2));
        }
        tCountThisThread = false;
    });
    const long before = gThreadAllocations.load();
    mixer.play();
    for (int i = 0; i < 6; ++i) {  // Pausas, buscas e retomadas com a thread de áudio rodando.
        std::this_thread::sleep_for(std::chrono::milliseconds(150));
        mixer.pause();
        std::this_thread::sleep_for(std::chrono::milliseconds(30));
        mixer.seek(i * 9000);
        mixer.play();
        mixer.beginPerformanceFade(500);  // Fade de performance com a thread de áudio rodando.
    }
    std::this_thread::sleep_for(std::chrono::milliseconds(300));
    running.store(false);
    audio.join();
    const long during = gThreadAllocations.load() - before;
    std::printf("  alocações na thread de áudio: %ld; pior callback: %lld µs; underruns: %d\n", during,
                worstMicros.load(), mixer.underrunCount());
    CHECK(during == 0);
    CHECK(worstMicros.load() < 5000);  // Nunca espera a leitura de 30 ms da preparação.
}

// ---- Posição apresentada (Etapa 3.4) -----------------------------------------------------------

void testPresentationClockMapping() {
    std::printf("Relógio de apresentação: tradução, pausa e busca\n");
    PresentationClock clock;
    CHECK(clock.sessionPositionAt(0, 0, -7) == -7);  // Vazio: usa o valor de reserva.

    for (int i = 0; i < 10; ++i) clock.record(i * 100, 100, 100, 1);  // Tocando de 0 a 1000.
    CHECK(clock.deliveredFrames() == 1000);
    CHECK(clock.sessionPositionAt(550, 1, -1) == 550);
    CHECK(clock.sessionPositionAt(999, 1, -1) == 999);

    clock.record(1000, 100, 30, 1);   // Fade-out: só 30 frames tocados no bloco.
    clock.record(1030, 100, 0, 1);    // Pausado: silêncio, a sessão não anda.
    CHECK(clock.sessionPositionAt(1010, 1, -1) == 1010);
    CHECK(clock.sessionPositionAt(1080, 1, -1) == 1030);  // Depois do fade: parado onde o som zerou.
    CHECK(clock.sessionPositionAt(1150, 1, -1) == 1030);

    clock.record(5000, 100, 100, 2);  // Busca para 5000 (nova época).
    CHECK(clock.sessionPositionAt(1150, 2, 5000) == 5000);  // Áudio de antes da busca: mostra o alvo.
    CHECK(clock.sessionPositionAt(1250, 2, 5000) == 5050);
    CHECK(clock.sessionPositionAt(-50, 2, 5000) == 5000);   // Fora do registro: reserva.
}

void testPresentationClockConcurrent() {
    std::printf("Relógio de apresentação: escritor e leitor em threads diferentes\n");
    PresentationClock clock;
    std::atomic<bool> running{true};
    std::thread writer([&] {
        int64_t delivered = 0;
        while (running.load()) {  // Identidade: sessão = frame entregue, então toda leitura é conferível.
            clock.record(delivered, 192, 192, 1);
            delivered += 192;
        }
    });
    bool consistent = true;
    int64_t reads = 0;
    const auto end = std::chrono::steady_clock::now() + std::chrono::milliseconds(300);
    while (std::chrono::steady_clock::now() < end) {
        const int64_t target = clock.deliveredFrames() - 300;
        if (target < 0) continue;
        const int64_t value = clock.sessionPositionAt(target, 1, -1);
        consistent = consistent && (value == target || value == -1);  // -1 só se já saiu do registro.
        ++reads;
    }
    running.store(false);
    writer.join();
    std::printf("  %lld leituras concorrentes\n", static_cast<long long>(reads));
    CHECK(consistent);
    CHECK(reads > 1000);
}

void testMixerPresentedPosition() {
    std::printf("Posição apresentada pelo mixer\n");
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    StreamingSession* session = load(mixer, 10000, {{1, 10000, 100000, constant(0.1f)}});
    float out[256 * 2];
    mixer.play();
    for (int i = 0; i < 20; ++i) mixer.render(out, 256);
    CHECK(mixer.positionFrames() == 5120);
    CHECK(mixer.presentedPositionFrames(0) == 5120);
    CHECK(mixer.presentedPositionFrames(1000) == 4120);   // 100 ms de latência.
    CHECK(mixer.presentedPositionFrames(99999) == 0);     // Nada audível ainda: início.

    mixer.pause();
    for (int i = 0; i < 10; ++i) mixer.render(out, 256);
    CHECK(mixer.positionFrames() == 5120);
    CHECK(mixer.presentedPositionFrames(512) == 5120);    // Pausado: para onde o som parou, sem avançar.

    mixer.seek(30000);
    CHECK(mixer.presentedPositionFrames(512) == 30000);   // Busca pendente: o alvo.
    CHECK(waitFilled(session, 30000));
    mixer.play();
    mixer.render(out, 256);
    CHECK(mixer.presentedPositionFrames(1000) == 30000);  // O áudio da nova posição ainda não saiu.
    for (int i = 0; i < 10; ++i) mixer.render(out, 256);
    CHECK(mixer.presentedPositionFrames(1000) == 30000 + 2816 - 1000);
}

// ---- Fade de performance (3.6) -------------------------------------------------------------------

// Ganho esperado no k-ésimo frame (0-based) de uma rampa de `total` frames: (1 - (k+1)/total)².
double perfGain(int64_t k, int64_t total) {
    const double left = 1.0 - static_cast<double>(k + 1) / static_cast<double>(total);
    return left * left;
}

void testPerformanceFadeCurveAndStop() {
    std::printf("Fade de performance: curva quadrática, para no zero e sinaliza uma vez\n");
    MixerCore mixer;
    loadFade(mixer, {{1, kFadeRate, 50000, constant(0.5f)}});
    float out[400 * 2];

    CHECK(!mixer.beginPerformanceFade(100));  // Parado: não começa.
    CHECK(mixer.performanceFadeRemainingFrames() == -1);

    mixer.play();
    mixer.render(out, 200);
    CHECK(mixer.beginPerformanceFade(100));  // 100 ms a 10 kHz = 1000 frames.
    CHECK(mixer.performanceFadeRemainingFrames() == 1000);

    std::vector<float> ramp;
    for (int block = 0; block < 4; ++block) {
        mixer.render(out, 400);
        for (int k = 0; k < 400; ++k) ramp.push_back(out[2 * k]);
        if (block == 0) CHECK(mixer.performanceFadeRemainingFrames() == 600);
    }
    CHECK_NEAR(ramp[0], 0.5 * perfGain(0, 1000), 1e-6);
    CHECK_NEAR(ramp[499], 0.5 * perfGain(499, 1000), 1e-6);  // Metade do tempo: 1/4 do ganho.
    CHECK_NEAR(ramp[499], 0.125, 1e-6);
    CHECK_NEAR(ramp[899], 0.5 * perfGain(899, 1000), 1e-6);
    bool monotonic = true;
    float maxStep = 0;
    for (size_t i = 1; i < 1000; ++i) {
        const float drop = ramp[i - 1] - ramp[i];
        if (drop < -1e-7f) monotonic = false;
        maxStep = std::max(maxStep, std::fabs(drop));
    }
    CHECK(monotonic);
    CHECK(maxStep <= 2.0f * 0.5f / 1000 + 1e-5f);  // Maior degrau no começo: 2/N do nível.
    CHECK(ramp[998] < 1e-6f);                       // Chega a zero sem degrau no fim.
    CHECK_NEAR(ramp[999], 0.0, 1e-9);
    CHECK_NEAR(ramp[1500], 0.0, 1e-9);

    CHECK(mixer.positionFrames() == 200 + 999);  // O frame de ganho zero não conta como tocado.
    CHECK(!mixer.isPlaying());
    CHECK(mixer.isSilent());
    CHECK(mixer.performanceFadeRemainingFrames() == 0);
    CHECK(mixer.consumePerformanceFadeCompleted());
    CHECK(!mixer.consumePerformanceFadeCompleted());
    CHECK(!mixer.consumeFinished());  // Não é o fim da sessão.

    const int64_t stoppedAt = mixer.positionFrames();
    mixer.render(out, 400);
    CHECK(mixer.positionFrames() == stoppedAt);
}

void testPerformanceFadeKeepsSync() {
    std::printf("Fade de performance mantém as faixas alinhadas\n");
    MixerCore mixer;
    loadFade(mixer, {{1, kFadeRate, 50000, codedMono()}, {2, kFadeRate, 50000, codedRightOnly()}});
    float out[300 * 2];

    mixer.play();
    mixer.render(out, 300);
    const int64_t p = mixer.positionFrames();
    CHECK(mixer.beginPerformanceFade(50));  // 500 frames.
    mixer.render(out, 300);
    for (int k : {0, 100, 250, 299}) {
        const double gain = perfGain(k, 500);
        CHECK_NEAR(out[2 * k], (p + k + 1) * kCode * gain, 1e-9);
        CHECK_NEAR(out[2 * k + 1] - out[2 * k], (p + k + 1) * kCode / 2 * gain, 1e-9);
    }
    CHECK(mixer.positionFrames() == p + 300);
}

void testPerformanceFadeCancelledByPauseAndPlay() {
    std::printf("Pausa no meio do fade de performance e retomada com volume cheio\n");
    MixerCore mixer;
    loadFade(mixer, {{1, kFadeRate, 50000, constant(0.5f)}});
    float out[400 * 2];

    mixer.play();
    mixer.render(out, 100);
    CHECK(mixer.beginPerformanceFade(100));
    mixer.render(out, 300);
    const float before = out[2 * 299];
    CHECK_NEAR(before, 0.5 * perfGain(299, 1000), 1e-6);

    mixer.pause();  // A rampa anti-clique desce a partir do nível atual, sem salto.
    mixer.render(out, 400);
    CHECK(out[0] <= before + 1e-6f);
    CHECK(out[0] > before * 0.97f);
    CHECK(mixer.isSilent());
    CHECK(!mixer.consumePerformanceFadeCompleted());

    mixer.play();  // Volta com fade-in anti-clique até o volume cheio.
    CHECK(mixer.performanceFadeRemainingFrames() == -1);
    mixer.render(out, 400);
    CHECK(out[0] < 0.01f);
    CHECK_NEAR(out[2 * 399], 0.5, 1e-6);
    CHECK(mixer.isPlaying());
    CHECK(!mixer.consumePerformanceFadeCompleted());
}

void testPerformanceFadeCancelledBySeek() {
    std::printf("Busca cancela o fade de performance\n");
    MixerCore mixer;
    StreamingSession* session = loadFade(mixer, {{1, kFadeRate, 50000, constant(0.5f)}});
    float out[400 * 2];

    mixer.play();
    mixer.render(out, 100);
    CHECK(mixer.beginPerformanceFade(100));
    mixer.render(out, 300);
    mixer.pause();  // Como o AudioEngine: silencia antes de reposicionar.
    mixer.render(out, 400);
    mixer.seek(0);
    CHECK(mixer.performanceFadeRemainingFrames() == -1);
    CHECK(waitFilled(session, 0));
    mixer.play();
    mixer.render(out, 400);
    CHECK_NEAR(out[0], 0.5, 1e-6);
    CHECK_NEAR(out[2 * 399], 0.5, 1e-6);
    CHECK(mixer.positionFrames() == 400);
}

void testPerformanceFadeFreezesDuringUnderrun() {
    std::printf("Fade de performance congela junto com o relógio numa falta de dados\n");
    StreamingConfig config;
    config.ringMs = 100;
    config.refillBelowMs = 100;
    config.prefillMs = 50;
    config.resumeAfterUnderrunMs = 30;
    config.chunkFrames = 256;
    config.idleSleepMs = 1;
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    SourceSpec a{1, 10000, 200000, codedMono()};
    SourceSpec b{2, 10000, 200000, codedRightOnly()};
    b.delayMs = 15;
    load(mixer, 10000, {a, b}, config);

    float out[128 * 2];
    mixer.play();
    mixer.render(out, 128);
    CHECK(mixer.beginPerformanceFade(3000));  // 30000 frames: atravessa vários underruns.
    bool ok = true;
    int underrunsDuring = 0;
    const int underrunsBefore = mixer.underrunCount();
    bool completed = false;
    // Consumo (128 frames a cada ~0,5 ms) bem mais rápido que a faixa lenta: underruns garantidos.
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(20);
    while (!completed && std::chrono::steady_clock::now() < deadline) {
        const int64_t before = mixer.positionFrames();
        const int64_t remainingBefore = mixer.performanceFadeRemainingFrames();
        mixer.render(out, 128);
        const int64_t advanced = mixer.positionFrames() - before;
        completed = mixer.consumePerformanceFadeCompleted();
        // A rampa anda exatamente o que o relógio andou (+1 no frame final, que não conta).
        const int64_t rampAdvanced = remainingBefore - mixer.performanceFadeRemainingFrames();
        ok = ok && rampAdvanced == advanced + (completed ? 1 : 0);
        std::this_thread::sleep_for(std::chrono::microseconds(500));
    }
    underrunsDuring = mixer.underrunCount() - underrunsBefore;
    CHECK(ok);
    CHECK(completed);
    CHECK(underrunsDuring > 0);
    std::printf("  underruns durante o fade: %d\n", underrunsDuring);
}

// ---- Forma de onda (3.7) ------------------------------------------------------------------------

uint8_t peakByte(double amplitude) {
    return static_cast<uint8_t>(std::lround(std::min(1.0, amplitude) * 255.0));
}

std::unique_ptr<PeakExtractor> makeExtractor(const SourceSpec& spec) {
    std::unique_ptr<PeakExtractor> extractor;
    CHECK(PeakExtractor::create(proceduralReader(spec), f32Format(spec), extractor) == kLoadOk);
    return extractor;
}

void testPeaksPerTimeBucket() {
    std::printf("Forma de onda: um pico por bloco de 10 ms, último bloco parcial\n");
    // 10 kHz: blocos de 100 frames. Amplitude do bloco k = 0,1·(k+1), sinal alternado por frame.
    Gen gen = [](int64_t frame, int32_t) {
        const float amplitude = 0.1f * static_cast<float>(frame / 100 + 1);
        return (frame % 2 == 0) ? amplitude : -amplitude;
    };
    auto extractor = makeExtractor({1, 10000, 1050, gen});
    CHECK(extractor->bucketCount() == 11);  // 10 blocos cheios + 50 frames.
    CHECK(extractor->step(1000) == kLoadOk);
    CHECK(extractor->done());
    const std::vector<uint8_t>& peaks = extractor->peaks();
    CHECK(peaks.size() == 11);
    for (int k = 0; k < 10; ++k) CHECK(peaks[k] == peakByte(0.1 * (k + 1)));
    CHECK(peaks[10] == 255);  // Bloco parcial com amplitude 1,1: limitado a 1.

    auto silence = makeExtractor({2, 10000, 500, constant(0.0f, 0.0f)});
    CHECK(silence->step(100) == kLoadOk);
    bool allZero = true;
    for (uint8_t p : silence->peaks()) allZero = allZero && p == 0;
    CHECK(allZero);
}

void testPeaksAlignAcrossRates() {
    std::printf("Forma de onda: 44,1 e 48 kHz alinhadas no tempo\n");
    // Um click em 0,5 s e outro em 1,234 s nas duas taxas.
    auto clickAt = [](int32_t rate) {
        const int64_t a = rate / 2;
        const int64_t b = static_cast<int64_t>(rate) * 1234 / 1000;
        return Gen([=](int64_t frame, int32_t) { return (frame == a || frame == b) ? 0.8f : 0.0f; });
    };
    auto low = makeExtractor({1, 44100, 88200, clickAt(44100)});
    auto high = makeExtractor({2, 48000, 96000, clickAt(48000)});
    CHECK(low->bucketCount() == 200);
    CHECK(high->bucketCount() == 200);
    CHECK(low->step(500) == kLoadOk);
    CHECK(high->step(500) == kLoadOk);
    bool same = true;
    for (size_t k = 0; k < 200; ++k) same = same && low->peaks()[k] == high->peaks()[k];
    CHECK(same);
    CHECK(low->peaks()[50] == peakByte(0.8));
    CHECK(low->peaks()[123] == peakByte(0.8));
    CHECK(low->peaks()[49] == 0);
    CHECK(low->peaks()[51] == 0);
}

void testPeaksEncodingsAndChannels() {
    std::printf("Forma de onda: codificações inteiras e estéreo\n");
    struct Case {
        PcmEncoding encoding;
        std::vector<uint8_t> frame;  // Um frame estéreo little-endian.
        uint8_t expected;
    };
    const std::vector<Case> cases = {
        // Esquerdo 0,25, direito -0,5: vale o maior |valor| entre os canais.
        {PcmEncoding::S16, {0x00, 0x20, 0x00, 0xC0}, peakByte(0.5)},
        {PcmEncoding::S16, {0x00, 0x80, 0x00, 0x00}, 255},  // -32768 = -1,0.
        {PcmEncoding::S24, {0x00, 0x00, 0x20, 0x00, 0x00, 0xA0}, peakByte(0.75)},
        {PcmEncoding::S32, {0x00, 0x00, 0x00, 0x40, 0x00, 0x00, 0x00, 0x00}, peakByte(0.5)},
        {PcmEncoding::U8, {0xC0, 0x80}, peakByte(0.5)},
    };
    for (const Case& c : cases) {
        std::vector<uint8_t> file;
        for (int i = 0; i < 100; ++i) file.insert(file.end(), c.frame.begin(), c.frame.end());
        const PcmSourceFormat format{0, static_cast<int64_t>(file.size()), c.encoding, 2, 10000};
        std::unique_ptr<PeakExtractor> extractor;
        CHECK(PeakExtractor::create(memoryReader(file), format, extractor) == kLoadOk);
        CHECK(extractor->step(10) == kLoadOk);
        CHECK(extractor->peaks().size() == 1);
        CHECK_NEAR(extractor->peaks()[0], c.expected, 1.0);
    }
}

void testPeaksStepsAndFailures() {
    std::printf("Forma de onda: passos, arquivo cortado, erro de leitura e formato inválido\n");
    auto extractor = makeExtractor({1, 10000, 100000, constant(0.5f)});  // 1000 blocos.
    CHECK(extractor->step(300) == kLoadOk);
    CHECK(extractor->bucketsDone() == 300);
    CHECK(!extractor->done());
    CHECK(extractor->peaks().size() == 300);
    CHECK(extractor->step(10000) == kLoadOk);
    CHECK(extractor->done());
    CHECK(extractor->peaks().size() == 1000);

    // Cabeçalho diz 2000 frames, o arquivo tem 1250: termina em 13 blocos (o último parcial).
    SourceSpec shortSpec{1, 10000, 1250, constant(0.5f)};
    PcmSourceFormat declared = f32Format(shortSpec);
    declared.dataBytes = 2000 * 4;
    std::unique_ptr<PeakExtractor> cut;
    CHECK(PeakExtractor::create(proceduralReader(shortSpec), declared, cut) == kLoadOk);
    CHECK(cut->bucketCount() == 20);
    CHECK(cut->step(100) == kLoadOk);
    CHECK(cut->done());
    CHECK(cut->bucketCount() == 13);
    CHECK(cut->peaks().size() == 13);

    SourceSpec failing{1, 10000, 100000, constant(0.5f)};
    failing.failFromFrame = 40000;
    auto broken = makeExtractor(failing);
    CHECK(broken->step(100000) == kLoadReadError);

    std::unique_ptr<PeakExtractor> invalid;
    const PcmSourceFormat threeChannels{0, 1200, PcmEncoding::S16, 3, 10000};
    CHECK(PeakExtractor::create(memoryReader({}), threeChannels, invalid) == kLoadUnsupported);
    CHECK(!invalid);
}

// ---- Mixer (3.10) -------------------------------------------------------------------------------

void testTrackGainsSteadyAndIndependent() {
    std::printf("Mixer: ganho por faixa exato, independente e sem mexer na sincronia\n");
    MixerCore mixer;
    loadFade(mixer, {{1, kFadeRate, 50000, codedMono()}, {2, kFadeRate, 50000, codedRightOnly()}});
    float out[300 * 2];

    mixer.setTrackGain(0, 0.5f);  // Antes do play: vale já no primeiro frame.
    mixer.play();
    mixer.render(out, 300);
    for (int k : {0, 1, 100, 299}) {
        CHECK_NEAR(out[2 * k], (k + 1) * kCode * 0.5, 1e-12);          // Só a faixa 0, pela metade.
        CHECK_NEAR(out[2 * k + 1], (k + 1) * kCode * 0.5 + (k + 1) * kCode / 2, 1e-12);  // Faixa 1 intacta.
    }
    CHECK(mixer.positionFrames() == 300);

    CHECK(mixer.trackGainTarget(0) == 0.5f);
    mixer.setTrackGain(0, 10.0f);
    CHECK(mixer.trackGainTarget(0) == MixerCore::kMaxGain);  // Limitado.
    mixer.setTrackGain(0, -1.0f);
    CHECK(mixer.trackGainTarget(0) == 0.0f);
    mixer.setTrackGain(999, 0.3f);  // Índice inválido: ignorado.
    CHECK(mixer.trackGainTarget(999) == 0.0f);
}

void testTrackGainRampWithoutSteps() {
    std::printf("Mixer: mudo e volta com rampa de 20 ms, sem degrau, relógio seguindo\n");
    MixerCore mixer;
    loadFade(mixer, {{1, kFadeRate, 50000, constant(0.5f)}});  // 10 kHz: rampa de 200 frames por unidade.
    float out[400 * 2];

    mixer.play();
    mixer.render(out, 100);
    CHECK_NEAR(out[0], 0.5, 1e-6);

    mixer.setTrackGain(0, 0.0f);
    mixer.render(out, 400);
    bool monotonic = true;
    float maxStep = std::fabs(0.5f - out[0]);
    for (int i = 1; i < 400; ++i) {
        const float drop = out[2 * (i - 1)] - out[2 * i];
        if (drop < -1e-7f) monotonic = false;
        maxStep = std::max(maxStep, std::fabs(drop));
    }
    CHECK(monotonic);
    CHECK(maxStep <= 0.5f / 200 + 1e-5f);
    CHECK_NEAR(out[2 * 99], 0.5 * 0.5, 1e-3);  // Metade da rampa.
    CHECK_NEAR(out[2 * 199], 0.0, 1e-5);
    CHECK_NEAR(out[2 * 399], 0.0, 1e-9);
    CHECK(mixer.positionFrames() == 500);  // Mudo não para o relógio.

    mixer.setTrackGain(0, 1.0f);
    mixer.render(out, 400);
    CHECK(out[0] > 0.0f && out[0] < 0.01f);
    CHECK_NEAR(out[2 * 399], 0.5, 1e-6);
}

void testMasterGainRamp() {
    std::printf("Mixer: Master com rampa e combinado com o ganho da faixa\n");
    MixerCore mixer;
    loadFade(mixer, {{1, kFadeRate, 50000, constant(0.5f)}});
    float out[400 * 2];
    mixer.setTrackGain(0, 0.5f);
    mixer.play();
    mixer.render(out, 100);
    CHECK_NEAR(out[0], 0.25, 1e-6);

    mixer.setMasterGain(0.25f);  // Desce 0,75: 150 frames.
    mixer.render(out, 400);
    float maxStep = 0;
    for (int i = 1; i < 400; ++i) maxStep = std::max(maxStep, std::fabs(out[2 * (i - 1)] - out[2 * i]));
    CHECK(maxStep <= 0.25f / 200 + 1e-5f);
    CHECK_NEAR(out[2 * 149], 0.25 * 0.25, 1e-5);
    CHECK_NEAR(out[2 * 399], 0.25 * 0.25, 1e-7);
}

void testGainsSnapWhenSilentAndResetOnNewSession() {
    std::printf("Mixer: com o som zerado o ganho salta; sessão nova começa sem mixagem\n");
    MixerCore mixer;
    loadFade(mixer, {{1, kFadeRate, 50000, constant(0.5f)}});
    float out[300 * 2];
    mixer.play();
    mixer.render(out, 100);
    mixer.pause();
    mixer.render(out, 300);
    CHECK(mixer.isSilent());

    mixer.setTrackGain(0, 0.25f);
    mixer.play();
    mixer.render(out, 300);
    CHECK_NEAR(out[0], 0.5 * 0.25 * 0.01, 1e-6);  // Só o fade-in anti-clique, já no ganho novo.
    CHECK_NEAR(out[2 * 299], 0.5 * 0.25, 1e-7);

    loadFade(mixer, {{1, kFadeRate, 50000, constant(0.5f)}});
    CHECK(mixer.trackGainTarget(0) == 1.0f);
    mixer.play();
    mixer.render(out, 10);
    CHECK_NEAR(out[0], 0.5, 1e-6);
}

void testThirtyTwoTracksWithMovingFaders() {
    std::printf("Mixer: 32 faixas a 48 kHz com faders mexendo, sem alocação\n");
    MixerCore mixer;
    std::vector<SourceSpec> specs;
    for (int i = 0; i < 32; ++i) specs.push_back({i % 2 + 1, 48000, 48000 * 30, constant(0.01f, 0.02f)});
    StreamingConfig config = testConfig();
    config.ringMs = 500;
    config.refillBelowMs = 500;
    config.prefillMs = 200;
    load(mixer, 48000, specs, config);

    std::atomic<bool> running{true};
    std::atomic<long long> worstMicros{0};
    std::atomic<long long> totalMicros{0};
    std::atomic<int> callbacks{0};
    std::thread audio([&] {
        tCountThisThread = true;
        static float out[256 * 2];
        while (running.load()) {
            const auto t0 = std::chrono::steady_clock::now();
            mixer.render(out, 256);
            const long long micros =
                std::chrono::duration_cast<std::chrono::microseconds>(std::chrono::steady_clock::now() - t0).count();
            totalMicros.fetch_add(micros);
            callbacks.fetch_add(1);
            if (micros > worstMicros.load()) worstMicros.store(micros);
            std::this_thread::sleep_for(std::chrono::milliseconds(4));
        }
        tCountThisThread = false;
    });
    const long before = gThreadAllocations.load();
    mixer.play();
    for (int step = 0; step < 300; ++step) {  // Faders mexendo a cada 10 ms durante 3 s.
        for (int i = 0; i < 32; ++i) mixer.setTrackGain(i, static_cast<float>((step + i) % 20) / 10.0f);
        mixer.setMasterGain(step % 2 == 0 ? 1.0f : 0.8f);
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
    running.store(false);
    audio.join();
    const long during = gThreadAllocations.load() - before;
    const int count = std::max(1, callbacks.load());
    std::printf("  alocações na thread de áudio: %ld; callback médio %lld µs, pior %lld µs (orçamento 5333 µs); underruns: %d\n",
                during, totalMicros.load() / count, worstMicros.load(), mixer.underrunCount());
    CHECK(during == 0);
    CHECK(worstMicros.load() < 2666);  // Menos da metade do tempo de um bloco de 256 frames a 48 kHz.
}

// ---- Transição entre músicas (crossfade, 4.4.2) -------------------------------------------------

constexpr double kTestHalfPi = 1.5707963267948966;
using Transition = MixerCore::Transition;

void testTransitionEqualPowerHandover() {
    std::printf("Transição: potência constante, troca de papéis e anterior liberada\n");
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    std::atomic<int> closedA{0};
    SourceSpec a{1, 10000, 20000, constant(0.4f)};
    a.closed = &closedA;
    StreamingSession* sa = load(mixer, 10000, {a});
    mixer.seek(14000);
    CHECK(waitFilled(sa, 14000));
    auto next = makeSession(10000, {{2, 10000, 30000, constant(0.0f, 0.3f)}});
    CHECK(waitFilled(next.get(), 0));
    CHECK(mixer.armTransition(next, 15000, 5000));
    CHECK(next == nullptr);
    CHECK(mixer.transition() == Transition::Armed);
    CHECK(mixer.nextDataReady());
    mixer.setNextTrackGain(0, 0.5f);  // Mixagem da próxima: direito = 0,15 depois da transição.

    static float out[4096 * 2];
    mixer.play();
    mixer.render(out, 1000);  // A até o ponto de entrada.
    CHECK(mixer.positionFrames() == 15000);
    CHECK(mixer.transition() == Transition::Armed);
    CHECK(!mixer.consumeTransitionStarted());
    CHECK_NEAR(out[2 * 999], 0.4, 1e-7);

    mixer.render(out, 1000);  // Primeiro bloco da transição: a próxima vira a principal.
    CHECK(mixer.consumeTransitionStarted());
    CHECK(mixer.transition() == Transition::Running);
    CHECK(mixer.positionFrames() == 1000);
    CHECK(mixer.totalFrames() == 30000);
    CHECK(mixer.outgoingPositionFrames() == 16000);
    CHECK(mixer.transitionRemainingFrames() == 4000);
    for (int k : {0, 1, 500, 999}) {
        const double angle = k / 5000.0 * kTestHalfPi;
        CHECK_NEAR(out[2 * k], 0.4 * std::cos(angle), 1e-5);
        CHECK_NEAR(out[2 * k + 1], 0.4 * std::cos(angle) + 0.15 * std::sin(angle), 1e-5);
    }
    mixer.render(out, 2000);  // Meio da transição em k = 2500 (i = 1500): cos² + sin² = 1.
    CHECK_NEAR(out[2 * 1500], 0.4 * std::cos(kTestHalfPi / 2), 1e-5);
    CHECK_NEAR(out[2 * 1500 + 1], 0.4 * std::cos(kTestHalfPi / 2) + 0.15 * std::sin(kTestHalfPi / 2), 1e-5);
    CHECK(mixer.transition() == Transition::Running);
    mixer.render(out, 2000);  // Fim: a anterior chega a zero exatamente no fim dela.
    CHECK(mixer.transition() == Transition::Finished);
    CHECK(mixer.outgoingPositionFrames() == 20000);
    CHECK(mixer.transitionRemainingFrames() == 0);
    CHECK_NEAR(out[2 * 1999], 0.4 * std::cos(4999 / 5000.0 * kTestHalfPi), 1e-5);
    CHECK(closedA.load() == 0);  // O render() nunca libera nada.

    CHECK(mixer.retireOutgoing());
    CHECK(closedA.load() == 1);
    CHECK(mixer.transition() == Transition::None);
    CHECK(mixer.outgoingPositionFrames() == -1);
    mixer.render(out, 100);
    CHECK_NEAR(out[0], 0.0, 1e-9);
    CHECK_NEAR(out[1], 0.15, 1e-7);
    CHECK(mixer.positionFrames() == 5100);
    CHECK(!mixer.consumeFinished());
}

void testTransitionKeepsEachSongInSync() {
    std::printf("Transição: faixas de cada música alinhadas e as duas músicas no mesmo passo\n");
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    // A entrada fica no início de um bloco (1920 = 10 × 192): a transição começa nesse bloco.
    load(mixer, 10000, {{1, 10000, 7920, constant(0.0f)}});
    auto next = makeSession(10000, {{1, 10000, 50000, codedMono()}, {2, 10000, 50000, codedRightOnly()}});
    CHECK(waitFilled(next.get(), 0));
    CHECK(mixer.armTransition(next, 1920, 6000));
    mixer.play();
    static float out[192 * 2];
    bool aligned = true;
    bool together = true;
    int checked = 0;
    for (int block = 0; block < 200 && mixer.transition() != Transition::Finished; ++block) {
        const bool running = mixer.transition() == Transition::Running;
        const int64_t before = running ? mixer.positionFrames() : 0;
        mixer.render(out, 192);
        if (mixer.transition() == Transition::Armed) continue;
        const int64_t start = running ? before : 0;
        for (int i = 0; i < 192; ++i) {
            const int64_t k = start + i;
            if (k >= 6000) break;
            const double in = std::sin(k / 6000.0 * kTestHalfPi);
            const double coded = (k + 1) * kCode;
            // Faixa 0 nos dois canais, faixa 1 só à direita pela metade: alinhadas => R = 1,5 L.
            aligned = aligned && std::fabs(out[2 * i] - in * coded) <= 1e-6 * coded + 1e-12;
            aligned = aligned && std::fabs(out[2 * i + 1] - 1.5 * out[2 * i]) <= 1e-6 * coded + 1e-12;
            ++checked;
        }
        // Enquanto a anterior soa, as duas andam juntas (no último bloco a nova segue sozinha).
        if (mixer.transition() == Transition::Running) {
            together = together && mixer.outgoingPositionFrames() - 1920 == mixer.positionFrames();
        }
    }
    CHECK(aligned);
    CHECK(together);
    CHECK(checked >= 6000);
    CHECK(mixer.transition() == Transition::Finished);
    CHECK(mixer.retireOutgoing());
}

void testTransitionFreezesOnUnderrun() {
    std::printf("Transição: falta de dados congela as duas músicas e a curva juntas\n");
    StreamingConfig config;
    config.ringMs = 100;
    config.refillBelowMs = 100;
    config.prefillMs = 50;
    config.resumeAfterUnderrunMs = 30;
    config.chunkFrames = 256;
    config.idleSleepMs = 1;
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    SourceSpec slow{1, 10000, 200000, constant(0.2f)};
    slow.delayMs = 15;  // A música que sai lê devagar: underruns garantidos.
    load(mixer, 10000, {slow}, config);
    auto next = makeSession(10000, {{2, 10000, 200000, constant(0.1f, 0.1f)}}, config);
    CHECK(waitFilled(next.get(), 0));
    CHECK(mixer.armTransition(next, 0, 30000));
    mixer.play();
    float out[128 * 2];
    bool ok = true;
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(30);
    while (mixer.transition() != Transition::Finished && std::chrono::steady_clock::now() < deadline) {
        const int64_t primaryBefore = mixer.positionFrames();
        const int64_t outgoingBefore = mixer.outgoingPositionFrames();
        const int64_t remainingBefore = mixer.transitionRemainingFrames();
        mixer.render(out, 128);
        if (outgoingBefore >= 0 && remainingBefore >= 0) {
            const int64_t moved = mixer.positionFrames() - primaryBefore;
            const int64_t outgoingMoved = mixer.outgoingPositionFrames() - outgoingBefore;
            if (mixer.transition() == Transition::Running) {
                // As duas músicas e a curva andam exatamente o mesmo (0 num underrun).
                ok = ok && outgoingMoved == moved && remainingBefore - mixer.transitionRemainingFrames() == moved;
            } else {
                // Último bloco: a anterior anda só o que faltava; a nova pode seguir além.
                ok = ok && outgoingMoved == remainingBefore && moved >= outgoingMoved;
            }
        }
        std::this_thread::sleep_for(std::chrono::microseconds(500));
    }
    CHECK(ok);
    CHECK(mixer.transition() == Transition::Finished);
    CHECK(mixer.underrunCount() > 0);
    CHECK(mixer.outgoingPositionFrames() == 30000);
    std::printf("  underruns durante a transição: %d\n", mixer.underrunCount());
    CHECK(mixer.retireOutgoing());
}

void testTransitionArmCancelAndRefusals() {
    std::printf("Transição: recusas, desarmar e pausa no meio\n");
    {
        MixerCore empty;
        auto lonely = makeSession(10000, {{1, 10000, 1000, constant(0.1f)}});
        CHECK(!empty.armTransition(lonely, 0, 100));  // Sem música principal.
        CHECK(lonely != nullptr);
    }
    MixerCore mixer;
    mixer.setFadeDurationMs(kFadeMs);
    load(mixer, 10000, {{1, 10000, 20000, constant(0.4f)}});
    auto wrongRate = makeSession(48000, {{1, 48000, 1000, constant(0.1f)}});
    CHECK(!mixer.armTransition(wrongRate, 0, 100));
    CHECK(wrongRate != nullptr);
    std::unique_ptr<StreamingSession> none;
    CHECK(!mixer.armTransition(none, 0, 100));

    std::atomic<int> closedB{0};
    SourceSpec b{1, 10000, 10000, constant(0.2f)};
    b.closed = &closedB;
    auto next = makeSession(10000, {b});
    CHECK(mixer.armTransition(next, 1000, 4000));
    auto another = makeSession(10000, {{1, 10000, 1000, constant(0.1f)}});
    CHECK(!mixer.armTransition(another, 0, 100));  // Já há uma armada.
    CHECK(another != nullptr);
    CHECK(!mixer.retireOutgoing());
    CHECK(mixer.cancelArmedTransition());
    CHECK(closedB.load() == 1);
    CHECK(mixer.transition() == Transition::None);
    CHECK(!mixer.cancelArmedTransition());

    // Pausa no meio da transição: as duas músicas e a curva param juntas e continuam do mesmo ponto.
    auto again = makeSession(10000, {{1, 10000, 10000, constant(0.2f)}});
    CHECK(waitFilled(again.get(), 0));
    CHECK(mixer.armTransition(again, 1000, 4000));
    static float out[1000 * 2];
    mixer.play();
    mixer.render(out, 1000);
    mixer.render(out, 500);
    CHECK(mixer.transition() == Transition::Running);
    CHECK(!mixer.cancelArmedTransition());  // Já começou: não se desarma.
    mixer.pause();
    mixer.render(out, 300);  // Fade-out de 10 ms.
    const int64_t primary = mixer.positionFrames();
    const int64_t outgoing = mixer.outgoingPositionFrames();
    const int64_t remaining = mixer.transitionRemainingFrames();
    CHECK(outgoing - 1000 == primary);
    CHECK(remaining == 4000 - primary);
    mixer.render(out, 300);  // Pausado: nada anda.
    CHECK(mixer.positionFrames() == primary);
    CHECK(mixer.outgoingPositionFrames() == outgoing);
    CHECK(mixer.transitionRemainingFrames() == remaining);
    mixer.play();
    for (int i = 0; i < 20 && mixer.transition() == Transition::Running; ++i) mixer.render(out, 1000);
    CHECK(mixer.transition() == Transition::Finished);
    CHECK(mixer.outgoingPositionFrames() == 5000);
    CHECK(mixer.retireOutgoing());
}

void testNextReadErrorIsReported() {
    std::printf("Transição: erro de leitura da próxima armada aparece antes de ela entrar\n");
    MixerCore mixer;
    load(mixer, 10000, {{1, 10000, 20000, constant(0.4f)}});
    SourceSpec broken{1, 10000, 20000, constant(0.2f)};
    broken.failFromFrame = 0;  // Nenhuma leitura funciona.
    auto session = std::make_unique<StreamingSession>(10000, kNoLimit, testConfig());
    CHECK(session->addTrack(proceduralReader(broken), f32Format(broken), [] {}) == kLoadOk);
    CHECK(session->start() == kLoadOk);
    CHECK(mixer.armTransition(session, 15000, 3000));
    CHECK(waitFor([&] { return mixer.nextStreamError() != 0; }));
    CHECK(!mixer.nextDataReady());
    CHECK(mixer.streamError() == 0);  // A música atual continua sem erro.
    CHECK(mixer.cancelArmedTransition());
    CHECK(mixer.nextStreamError() == 0);
}

void testSeekDuringTransitionRetiresOutgoing() {
    std::printf("Transição: busca no meio encerra a anterior e vale para a nova\n");
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    std::atomic<int> closedA{0};
    SourceSpec a{1, 10000, 20000, constant(0.4f)};
    a.closed = &closedA;
    load(mixer, 10000, {a});
    auto next = makeSession(10000, {{1, 10000, 30000, constant(0.2f)}});
    CHECK(waitFilled(next.get(), 0));
    StreamingSession* sb = next.get();
    CHECK(mixer.armTransition(next, 0, 8000));
    static float out[1000 * 2];
    mixer.play();
    mixer.render(out, 1000);
    CHECK(mixer.transition() == Transition::Running);
    mixer.pause();
    mixer.render(out, 10);
    mixer.seek(12000);
    CHECK(closedA.load() == 1);
    CHECK(mixer.transition() == Transition::None);
    CHECK(waitFilled(sb, 12000));
    mixer.play();
    mixer.render(out, 100);
    CHECK(mixer.positionFrames() == 12100);
    CHECK_NEAR(out[2 * 99], 0.2, 1e-7);
}

void testTransitionWithoutOverlapAtEnd() {
    std::printf("Transição sem sobreposição: a próxima entra no fim, sem parar a reprodução\n");
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    load(mixer, 10000, {{1, 10000, 2000, constant(0.4f)}});
    auto next = makeSession(10000, {{1, 10000, 5000, constant(0.2f)}});
    CHECK(waitFilled(next.get(), 0));
    CHECK(mixer.armTransition(next, 2000, 0));
    static float out[1000 * 2];
    mixer.play();
    mixer.render(out, 1000);
    mixer.render(out, 1000);  // A termina exatamente no fim do bloco.
    CHECK(!mixer.consumeFinished());
    CHECK(mixer.isPlaying());
    mixer.render(out, 100);
    CHECK(mixer.consumeTransitionStarted());
    CHECK(mixer.transition() == Transition::Finished);
    CHECK_NEAR(out[0], 0.2, 1e-7);
    CHECK(mixer.positionFrames() == 100);
    CHECK(mixer.retireOutgoing());
}

void testTransitionThirtyTwoPlusThirtyTwo() {
    std::printf("Transição: 32 + 32 faixas a 48 kHz, sem alocação, anterior liberada com o áudio rodando\n");
    MixerCore mixer;
    StreamingConfig config = testConfig();
    config.ringMs = 500;
    config.refillBelowMs = 500;
    config.prefillMs = 200;
    std::atomic<int> closedA{0};
    std::vector<SourceSpec> specsA;
    std::vector<SourceSpec> specsB;
    for (int i = 0; i < 32; ++i) {
        SourceSpec spec{i % 2 + 1, 48000, 48000 * 30, constant(0.01f, 0.02f)};
        spec.closed = &closedA;
        specsA.push_back(spec);
        specsB.push_back({(i + 1) % 2 + 1, 48000, 48000 * 30, constant(0.015f, 0.01f)});
    }
    load(mixer, 48000, specsA, config);
    auto next = makeSession(48000, specsB, config);
    CHECK(waitFilled(next.get(), 0));
    CHECK(mixer.armTransition(next, 48000 / 2, 48000 * 2));  // Entra em 0,5 s, transição de 2 s.

    std::atomic<bool> running{true};
    std::atomic<long long> worstMicros{0};
    std::atomic<long long> totalMicros{0};
    std::atomic<int> callbacks{0};
    std::thread audio([&] {
        tCountThisThread = true;
        static float out[256 * 2];
        while (running.load()) {
            const auto t0 = std::chrono::steady_clock::now();
            mixer.render(out, 256);
            const long long micros =
                std::chrono::duration_cast<std::chrono::microseconds>(std::chrono::steady_clock::now() - t0).count();
            totalMicros.fetch_add(micros);
            callbacks.fetch_add(1);
            if (micros > worstMicros.load()) worstMicros.store(micros);
            std::this_thread::sleep_for(std::chrono::milliseconds(4));
        }
        tCountThisThread = false;
    });
    const long before = gThreadAllocations.load();
    mixer.play();
    CHECK(waitFor([&] { return mixer.transition() == Transition::Finished; }, 15000));
    CHECK(mixer.retireOutgoing());  // Com o callback rodando.
    std::this_thread::sleep_for(std::chrono::milliseconds(300));
    running.store(false);
    audio.join();
    const long during = gThreadAllocations.load() - before;
    const int count = std::max(1, callbacks.load());
    std::printf("  alocações na thread de áudio: %ld; callback médio %lld µs, pior %lld µs (orçamento 5333 µs); underruns: %d\n",
                during, totalMicros.load() / count, worstMicros.load(), mixer.underrunCount());
    CHECK(during == 0);
    CHECK(closedA.load() == 32);
    CHECK(worstMicros.load() < 2666);
    CHECK(mixer.transition() == Transition::None);
}

// ---- Loop de seção: preparação (4.6.1) -----------------------------------------------------------

// Configuração realista em escala de 10 kHz: fila de 2 s, decisão do loop a 1 s do fim do trecho.
StreamingConfig loopConfig() {
    StreamingConfig config;
    config.ringMs = 2000;
    config.refillBelowMs = 1000;
    config.prefillMs = 500;
    config.chunkFrames = 256;
    config.idleSleepMs = 1;
    return config;
}

double codedValue(int64_t frame) { return (frame + 1) * kCode; }

// Consumidor de teste com as regras de volta do loop (as mesmas que o mixer seguirá na 4.6.2):
// ao chegar ao fim do trecho numa passagem decidida, descarta o pulo, lê a junção e volta ao início.
struct LoopConsumer {
    StreamingSession* session;
    int32_t lap = 0;
    int64_t position = 0;
    // Fim do trecho ligado (para não ler além dele antes da decisão); -1 sem loop.
    int64_t loopEnd = -1;
    int wraps = 0;
    std::vector<int64_t> logical;               // Frame da sessão de cada frame ouvido.
    std::vector<std::vector<float>> heard;      // Canal 0 de cada faixa (0 = silêncio).
    std::vector<std::vector<float>> preRolls;   // Junção lida na última volta, por faixa.
    std::vector<int64_t> lastSkips;
    std::vector<int64_t> skipHistory;           // Pulo da faixa 0 em cada volta.

    explicit LoopConsumer(StreamingSession* s)
        : session(s), heard(s->trackCount()), preRolls(s->trackCount()), lastSkips(s->trackCount(), -1) {}

    std::vector<float> take(StreamTrack& track, int64_t frames) {
        std::vector<float> out;
        const float* a;
        const float* b;
        size_t countA, countB;
        track.ring.peek(static_cast<size_t>(frames) * track.channels, a, countA, b, countB);
        for (size_t k = 0; k < countA; k += track.channels) out.push_back(a[k]);
        for (size_t k = 0; k < countB; k += track.channels) out.push_back(b[k]);
        track.ring.consume(static_cast<size_t>(frames) * track.channels);
        return out;
    }

    // Lê até `frames` frames (ou faz a volta, se estiver no fim do trecho). Falso se os dados não chegam.
    bool step(int64_t frames) {
        session->setConsumer(lap, position);
        const LoopPass& pass = session->loopPass(lap);
        // No fim de um trecho ligado ainda sem decisão (loop ligado em cima da hora): espera a decisão.
        if (loopEnd >= 0 && position == loopEnd &&
            !waitFor([&] { return pass.decision.load() != LoopPass::kUndecided; })) {
            return false;
        }
        const int32_t decision = pass.decision.load();
        const int64_t end = pass.end.load();
        if (decision != LoopPass::kUndecided && position == end) {
            if (decision == LoopPass::kWrap) {
                for (size_t i = 0; i < session->trackCount(); ++i) {
                    StreamTrack& track = session->track(i);
                    if (!waitFor([&] { return pass.skip[i].load() >= 0; })) return false;
                    const int64_t skip = pass.skip[i].load();
                    const int32_t pre = session->loopPreRollFrames(pass, i);
                    if (!waitFor([&] { return static_cast<int64_t>(session->bufferedFrames(i)) >= skip + pre; })) return false;
                    track.ring.consume(static_cast<size_t>(skip) * track.channels);
                    preRolls[i] = take(track, pre);
                    lastSkips[i] = skip;
                    if (i == 0) skipHistory.push_back(skip);
                }
                position = pass.start.load();
                ++wraps;
            }
            ++lap;
            session->setConsumer(lap, position);
            return true;
        }
        int64_t n = std::min<int64_t>(frames, session->totalFrames() - position);
        const int64_t stopAt = decision != LoopPass::kUndecided ? end : loopEnd;
        if (stopAt > position) n = std::min(n, stopAt - position);
        if (n <= 0) return false;
        for (size_t i = 0; i < session->trackCount(); ++i) {
            StreamTrack& track = session->track(i);
            const int64_t need = std::max<int64_t>(0, std::min(n, track.frames - position));
            if (!waitFor([&] { return static_cast<int64_t>(session->bufferedFrames(i)) >= need; })) return false;
            std::vector<float> got = take(track, need);
            got.resize(static_cast<size_t>(n), 0.0f);  // Depois do fim da faixa: silêncio.
            heard[i].insert(heard[i].end(), got.begin(), got.end());
        }
        for (int64_t k = 0; k < n; ++k) logical.push_back(position + k);
        position += n;
        session->setConsumer(lap, position);
        return true;
    }

    // Cada frame ouvido da faixa `i` é exatamente o frame lógico (ou silêncio depois do fim dela).
    bool matches(size_t i, int64_t trackFrames) const {
        for (size_t k = 0; k < logical.size(); ++k) {
            const double expected = logical[k] < trackFrames ? codedValue(logical[k]) : 0.0;
            if (std::fabs(heard[i][k] - expected) > 1e-12) return false;
        }
        return true;
    }
};

void testLoopWrapsSampleExact() {
    std::printf("Loop: volta ao início do trecho amostra a amostra, com junção, e sai ao desligar\n");
    auto session = makeSession(10000, {{1, 10000, 60000, codedMono()}}, loopConfig());
    StreamingSession* s = session.get();
    CHECK(waitFilled(s, 0));
    // Trecho de 1,5 s: desligar no começo da passagem cai antes da decisão (1 s antes do fim).
    s->setLoop(20000, 35000, true);
    LoopConsumer consumer(s);
    consumer.loopEnd = 35000;
    bool ok = true;
    while (ok && consumer.wraps < 3) ok = consumer.step(512);
    CHECK(ok);
    CHECK(consumer.wraps == 3);
    CHECK(consumer.lastSkips[0] == 0);  // Ligado cedo: a preparação parou no fim e esperou a decisão.
    CHECK(consumer.preRolls[0].size() == 100);  // 10 ms a 10 kHz.
    bool preRollOk = consumer.preRolls[0].size() == 100;
    for (size_t j = 0; j < consumer.preRolls[0].size(); ++j) {
        preRollOk = preRollOk && std::fabs(consumer.preRolls[0][j] - codedValue(19900 + static_cast<int64_t>(j))) < 1e-12;
    }
    CHECK(preRollOk);  // A junção é o áudio logo antes do início do trecho.
    // Desliga cedo na volta (antes da decisão): termina esta volta e segue a música.
    s->setLoop(20000, 35000, false);
    consumer.loopEnd = -1;
    while (ok && consumer.position < 45000) ok = consumer.step(512);
    CHECK(ok);
    CHECK(consumer.wraps == 3);
    CHECK(consumer.matches(0, 60000));
    // 0..35000, duas voltas inteiras (20000..35000) e, da terceira, até onde parou (blocos de 512).
    CHECK(static_cast<int64_t>(consumer.logical.size()) == 35000 + 2 * 15000 + (consumer.position - 20000));
}

void testLoopEnabledLateUsesSkip() {
    std::printf("Loop: ligado com a preparação já além do fim do trecho, o excesso é descartado\n");
    auto session = makeSession(10000, {{1, 10000, 60000, codedMono()}}, loopConfig());
    StreamingSession* s = session.get();
    CHECK(waitFilled(s, 0));
    LoopConsumer consumer(s);
    bool ok = true;
    while (ok && consumer.position < 25000) ok = consumer.step(500);
    // Fila com 1 s ou mais à frente: a preparação já escreveu bem além de 28000. (Não espera 1,5 s:
    // depois de encher, a preparação só volta a escrever abaixo de 1 s, então a fila pode parar em 1,2 s.)
    CHECK(waitFor([&] { return s->bufferedFrames(0) >= 10000; }));
    s->setLoop(20000, 28000, true);
    consumer.loopEnd = 28000;
    while (ok && consumer.wraps < 2) ok = consumer.step(500);
    CHECK(ok);
    CHECK(consumer.wraps == 2);
    CHECK(consumer.skipHistory.size() == 2);
    CHECK(consumer.skipHistory[0] > 0);   // Primeira volta: o que já estava escrito além do fim é descartado.
    CHECK(consumer.skipHistory[1] == 0);  // Segunda: decidida antes, sem excesso.
    CHECK(consumer.matches(0, 60000));
    std::printf("  posição ao ligar: 25000; descartados na primeira volta: %lld frames\n",
                static_cast<long long>(consumer.skipHistory.empty() ? -1 : consumer.skipHistory[0]));
}

void testLoopDisabledAfterDecisionDoesOneMorePass() {
    std::printf("Loop: desligado depois da decisão faz mais uma volta e então segue\n");
    auto session = makeSession(10000, {{1, 10000, 60000, codedMono()}}, loopConfig());
    StreamingSession* s = session.get();
    CHECK(waitFilled(s, 0));
    s->setLoop(20000, 30000, true);
    LoopConsumer consumer(s);
    consumer.loopEnd = 30000;
    bool ok = true;
    // Entra na janela de decisão (a menos de 1 s do fim) e espera a preparação decidir.
    while (ok && consumer.position < 29500) ok = consumer.step(500);
    CHECK(waitFor([&] { return s->loopPass(0).decision.load() == LoopPass::kWrap; }));
    s->setLoop(20000, 30000, false);
    consumer.loopEnd = -1;
    while (ok && consumer.position < 35000 && consumer.wraps < 3) ok = consumer.step(500);
    CHECK(ok);
    CHECK(consumer.wraps == 1);  // A volta já decidida acontece; a seguinte não.
    // A passagem seguinte não volta. Com o loop desligado ela pode ficar sem decisão (a preparação
    // escreve sem limite e o consumidor pode atravessar a janela antes de ela decidir).
    CHECK(s->loopPass(1).decision.load() != LoopPass::kWrap);
    CHECK(consumer.matches(0, 60000));
}

void testLoopTracksOfDifferentLengths() {
    std::printf("Loop: faixas que acabam dentro ou antes do trecho voltam juntas com as outras\n");
    auto session = makeSession(10000, {{1, 10000, 60000, codedMono()}, {1, 10000, 25000, codedMono()},
                                       {1, 10000, 15000, codedMono()}}, loopConfig());
    StreamingSession* s = session.get();
    CHECK(waitFilled(s, 0));
    s->setLoop(20000, 30000, true);
    LoopConsumer consumer(s);
    consumer.loopEnd = 30000;
    bool ok = true;
    while (ok && consumer.wraps < 2) ok = consumer.step(512);
    CHECK(ok);
    CHECK(consumer.matches(0, 60000));
    CHECK(consumer.matches(1, 25000));  // Silêncio de 25000 a 30000, de novo a partir de 20000.
    CHECK(consumer.matches(2, 15000));  // Nunca soa no trecho.
    CHECK(consumer.preRolls[1].size() == 100);
    CHECK(consumer.preRolls[2].empty());
}

void testLoopResetBySeek() {
    std::printf("Loop: a busca recomeça as passagens e o loop continua valendo\n");
    auto session = makeSession(10000, {{1, 10000, 60000, codedMono()}}, loopConfig());
    StreamingSession* s = session.get();
    CHECK(waitFilled(s, 0));
    s->setLoop(20000, 30000, true);
    LoopConsumer consumer(s);
    consumer.loopEnd = 30000;
    bool ok = true;
    while (ok && consumer.wraps < 1) ok = consumer.step(512);
    CHECK(ok);
    // Busca (sem consumidor ativo, como o mixer faz).
    const uint64_t generation = s->beginSeek();
    s->commitSeek(generation, 5000);
    CHECK(waitFilled(s, 5000));
    CHECK(s->loopPass(0).decision.load() == LoopPass::kUndecided);
    LoopConsumer again(s);
    again.position = 5000;
    again.loopEnd = 30000;
    while (ok && again.wraps < 1) ok = again.step(512);
    CHECK(ok);
    CHECK(again.wraps == 1);
    CHECK(again.matches(0, 60000));
}

// ---- Loop de seção: mixer (4.6.2) ----------------------------------------------------------------

// O que se espera ouvir na faixa codedMono com loop em [start, end): em linha reta, a volta nas
// passagens que voltam e, nos últimos `junction` frames antes do fim, a mistura linear com o áudio
// de antes do início do trecho.
struct LoopExpectation {
    int64_t start;
    int64_t end;
    int64_t junction;
    int64_t logical = 0;
    int passes = 0;          // Vezes que chegou ao fim do trecho.
    int wrappingPasses = 0;  // As primeiras N passagens voltam.

    bool wrapsNow() const { return passes < wrappingPasses; }
    double value() const {
        if (wrapsNow() && logical >= end - junction && logical < end) {
            const int64_t j = logical - (end - junction);
            const double t = (j + 0.5) / static_cast<double>(junction);
            return codedValue(logical) * (1.0 - t) + codedValue(start - junction + j) * t;
        }
        return codedValue(logical);
    }
    void advance() {
        ++logical;
        if (logical == end) {
            if (wrapsNow()) logical = start;
            ++passes;
        }
    }
};

void testMixerLoopWrapsSampleAccurate() {
    std::printf("Mixer: volta do loop com junção, faixas alinhadas, sem alocação, e saída ao desligar\n");
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    load(mixer, 10000, {{1, 10000, 60000, codedMono()}, {2, 10000, 60000, codedRightOnly()}}, loopConfig());
    // Trecho de 1,5 s: desligar no começo da passagem cai antes da decisão (1 s antes do fim).
    mixer.setLoop(20000, 35000, true);
    LoopExpectation expect{20000, 35000, 100};
    expect.wrappingPasses = 1000;  // Até desligar.
    mixer.play();
    static float out[64 * 2];
    bool values = true;
    bool aligned = true;
    bool disabled = false;
    const long before = gThreadAllocations.load();
    while (expect.logical < 50000 && values) {
        tCountThisThread = true;
        mixer.render(out, 64);
        tCountThisThread = false;
        for (int i = 0; i < 64; ++i) {
            if (values && std::fabs(out[2 * i] - expect.value()) >= 1e-8) {
                std::printf("  primeira diferença: lógico %lld, passagens %d, voltas %d, ouvido %.12g, esperado %.12g, posição %lld\n",
                            static_cast<long long>(expect.logical), expect.passes, mixer.loopWraps(), out[2 * i],
                            expect.value(), static_cast<long long>(mixer.positionFrames()));
            }
            values = values && std::fabs(out[2 * i] - expect.value()) < 1e-8;
            aligned = aligned && std::fabs(out[2 * i + 1] - 1.5 * out[2 * i]) < 1e-8;
            expect.advance();
        }
        // Depois de 3 voltas, desliga no começo da passagem (antes da decisão): termina e segue.
        if (!disabled && mixer.loopWraps() == 3 && expect.logical >= 20500) {
            mixer.setLoop(20000, 35000, false);
            expect.wrappingPasses = expect.passes;
            disabled = true;
        }
        std::this_thread::sleep_for(std::chrono::microseconds(300));
    }
    CHECK(values);
    CHECK(aligned);
    CHECK(mixer.loopWraps() == 3);
    CHECK(mixer.underrunCount() == 0);
    CHECK(gThreadAllocations.load() - before == 0);
    CHECK(mixer.positionFrames() == expect.logical);
}

void testMixerLoopHoldsTransitionAndEnd() {
    std::printf("Mixer: com loop na última seção a música não termina e a transição espera\n");
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    load(mixer, 10000, {{1, 10000, 40000, constant(0.4f)}}, loopConfig());
    mixer.setLoop(20000, 40000, true);  // Última seção (2 s): o fim do trecho é o fim da música.
    auto next = makeSession(10000, {{1, 10000, 30000, constant(0.2f)}}, loopConfig());
    CHECK(waitFilled(next.get(), 0));
    CHECK(mixer.armTransition(next, 35000, 5000));
    mixer.play();
    static float out[256 * 2];
    bool held = true;
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(20);
    while (mixer.loopWraps() < 2 && std::chrono::steady_clock::now() < deadline) {
        mixer.render(out, 256);
        held = held && mixer.transition() == Transition::Armed && !mixer.consumeFinished();
        std::this_thread::sleep_for(std::chrono::microseconds(500));
    }
    std::printf("  voltas antes de desligar: %d, posição %lld\n", mixer.loopWraps(), static_cast<long long>(mixer.positionFrames()));
    CHECK(held);
    CHECK(mixer.loopWraps() == 2);
    // Desliga no começo da passagem: a música segue, chega ao ponto de entrada e a transição começa.
    while (mixer.positionFrames() < 21000) mixer.render(out, 256);
    mixer.setLoop(20000, 40000, false);
    while (mixer.transition() == Transition::Armed && std::chrono::steady_clock::now() < deadline) {
        mixer.render(out, 256);
        std::this_thread::sleep_for(std::chrono::microseconds(500));
    }
    CHECK(mixer.transition() == Transition::Running);
    CHECK(mixer.loopWraps() == 2);
}

void testMixerLoopEnabledLate() {
    std::printf("Mixer: loop ligado a 30 ms do fim do trecho volta sem seguir em linha reta\n");
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    load(mixer, 10000, {{1, 10000, 60000, codedMono()}}, loopConfig());
    LoopExpectation expect{20000, 25300, 100};
    mixer.play();
    static float out[50 * 2];
    while (expect.logical < 25000) {
        mixer.render(out, 50);
        for (int i = 0; i < 50; ++i) expect.advance();
        std::this_thread::sleep_for(std::chrono::microseconds(300));
    }
    CHECK(mixer.positionFrames() == 25000);
    mixer.setLoop(20000, 25300, true);
    expect.wrappingPasses = 1000;
    bool values = true;
    while (mixer.loopWraps() < 2 && values && expect.logical < 60000) {
        mixer.render(out, 50);
        for (int i = 0; i < 50; ++i) {
            values = values && std::fabs(out[2 * i] - expect.value()) < 1e-8;
            expect.advance();
        }
        std::this_thread::sleep_for(std::chrono::microseconds(300));
    }
    CHECK(values);
    CHECK(mixer.loopWraps() == 2);
}

void testMixerLoopSurvivesSeek() {
    std::printf("Mixer: busca durante o loop recomeça as passagens e o loop continua\n");
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    StreamingSession* session = load(mixer, 10000, {{1, 10000, 60000, codedMono()}}, loopConfig());
    mixer.setLoop(20000, 30000, true);
    mixer.play();
    static float out[256 * 2];
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(20);
    while (mixer.loopWraps() < 1 && std::chrono::steady_clock::now() < deadline) {
        mixer.render(out, 256);
        std::this_thread::sleep_for(std::chrono::microseconds(300));
    }
    CHECK(mixer.loopWraps() == 1);
    mixer.pause();
    mixer.render(out, 256);
    mixer.seek(15000);
    // Com o loop ligado a fila não enche além do fim do trecho (antes da decisão): espera só os dados.
    CHECK(waitFor([&] { return session->dataReady(); }));
    mixer.play();
    while (mixer.loopWraps() < 2 && std::chrono::steady_clock::now() < deadline) {
        mixer.render(out, 256);
        std::this_thread::sleep_for(std::chrono::microseconds(300));
    }
    CHECK(mixer.loopWraps() == 2);
    CHECK(mixer.positionFrames() >= 20000 && mixer.positionFrames() < 30000);
}

}  // namespace

// ---- Medidores de sinal (4.8) -------------------------------------------------------------------

void testMetersReportPeaksAndReset() {
    std::printf("Medidores: pico por faixa depois do fader, Master na saída, zera ao ler\n");
    MixerCore mixer;
    loadFade(mixer, {{1, kFadeRate, 50000, constant(0.5f)}, {2, kFadeRate, 50000, constant(0.25f)}});
    float out[400 * 2];
    float levels[1 + 4] = {};

    CHECK(mixer.readMeters(levels, 5) == 2);  // Antes de tocar: tudo zero.
    CHECK(levels[0] == 0.0f && levels[1] == 0.0f && levels[2] == 0.0f);

    mixer.setTrackGain(1, 0.5f);
    mixer.play();
    mixer.render(out, 400);
    CHECK(mixer.readMeters(levels, 5) == 2);
    CHECK_NEAR(levels[1], 0.5, 1e-6);
    CHECK_NEAR(levels[2], 0.125, 1e-6);  // Depois do fader da faixa.
    CHECK_NEAR(levels[0], 0.625, 1e-6);  // Soma na saída (abaixo do limitador).

    // Sem novo áudio, a leitura seguinte é zero.
    CHECK(mixer.readMeters(levels, 5) == 2);
    CHECK(levels[0] == 0.0f && levels[1] == 0.0f && levels[2] == 0.0f);

    // Espaço para só uma faixa: devolve o total e não escreve além.
    levels[2] = -1.0f;
    mixer.render(out, 100);
    CHECK(mixer.readMeters(levels, 2) == 2);
    CHECK_NEAR(levels[1], 0.5, 1e-6);
    CHECK(levels[2] == -1.0f);

    // Faixa no mudo: depois da rampa, o medidor dela zera; o Master continua com a outra.
    mixer.setTrackGain(0, 0.0f);
    mixer.render(out, 400);
    mixer.readMeters(levels, 5);
    mixer.render(out, 400);
    mixer.readMeters(levels, 5);
    CHECK(levels[1] == 0.0f);
    CHECK_NEAR(levels[2], 0.125, 1e-6);
    CHECK_NEAR(levels[0], 0.125, 1e-6);

    // Pausado e com o som já zerado: nada chega aos medidores.
    mixer.pause();
    for (int i = 0; i < 10; ++i) mixer.render(out, 400);
    mixer.readMeters(levels, 5);
    mixer.render(out, 400);
    mixer.readMeters(levels, 5);
    CHECK(levels[0] == 0.0f && levels[1] == 0.0f && levels[2] == 0.0f);

    // Sem sessão: nenhuma faixa.
    mixer.setSession(nullptr);
    CHECK(mixer.readMeters(levels, 5) == 0);
    CHECK(mixer.readMeters(levels, 0) == 0);
}

// ---- Salto natural de seção (4.9) ---------------------------------------------------------------

// Toca até `stopAt` (lógico) conferindo cada amostra contra `expect`; `hook` roda a cada bloco.
template <typename Hook>
bool playExpecting(MixerCore& mixer, LoopExpectation& expect, int64_t stopAt, Hook hook) {
    static float out[64 * 2];
    bool values = true;
    bool aligned = true;
    while (expect.logical < stopAt && values) {
        mixer.render(out, 64);
        for (int i = 0; i < 64; ++i) {
            if (values && std::fabs(out[2 * i] - expect.value()) >= 1e-8) {
                std::printf("  primeira diferença: lógico %lld, ouvido %.12g, esperado %.12g, posição %lld\n",
                            static_cast<long long>(expect.logical), out[2 * i], expect.value(),
                            static_cast<long long>(mixer.positionFrames()));
            }
            values = values && std::fabs(out[2 * i] - expect.value()) < 1e-8;
            aligned = aligned && std::fabs(out[2 * i + 1] - 1.5 * out[2 * i]) < 1e-8;
            expect.advance();
        }
        hook();
        std::this_thread::sleep_for(std::chrono::microseconds(300));
    }
    return values && aligned;
}

void testJumpBackwardOnce() {
    std::printf("Salto: para trás no fim da seção, com junção, uma vez só, faixas alinhadas\n");
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    load(mixer, 10000, {{1, 10000, 60000, codedMono()}, {2, 10000, 60000, codedRightOnly()}}, loopConfig());
    mixer.setJump(35000, 10000);
    CHECK(mixer.jumpPending());
    CHECK(!mixer.loopEnabled());
    LoopExpectation expect{10000, 35000, 100};
    expect.wrappingPasses = 1;
    mixer.play();
    bool pendingUntilWrap = true;
    const long before = gThreadAllocations.load();
    // Passa pelo ponto de saída de novo (depois da volta) e segue em linha reta.
    CHECK(playExpecting(mixer, expect, 45000, [&] {
        if (mixer.loopWraps() == 0) pendingUntilWrap = pendingUntilWrap && mixer.jumpPending();
        CHECK(!mixer.loopExiting());
    }));
    CHECK(pendingUntilWrap);
    CHECK(mixer.loopWraps() == 1);
    CHECK(!mixer.jumpPending());
    CHECK(expect.passes == 2);
    CHECK(mixer.underrunCount() == 0);
    CHECK(gThreadAllocations.load() - before == 0);
}

void testJumpForward() {
    std::printf("Salto: para frente, do fim da seção ao início de outra mais adiante\n");
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    load(mixer, 10000, {{1, 10000, 60000, codedMono()}, {2, 10000, 60000, codedRightOnly()}}, loopConfig());
    mixer.setJump(20000, 40000);
    LoopExpectation expect{40000, 20000, 100};
    expect.wrappingPasses = 1;
    mixer.play();
    CHECK(playExpecting(mixer, expect, 55000, [] {}));
    CHECK(mixer.loopWraps() == 1);
    CHECK(!mixer.jumpPending());
    CHECK(mixer.positionFrames() == expect.logical);
}

void testJumpCancelledBeforeDecision() {
    std::printf("Salto: cancelado antes da decisão, a música segue em linha reta\n");
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    load(mixer, 10000, {{1, 10000, 60000, codedMono()}, {2, 10000, 60000, codedRightOnly()}}, loopConfig());
    mixer.setJump(35000, 10000);
    LoopExpectation expect{10000, 35000, 100};
    expect.wrappingPasses = 0;
    mixer.play();
    bool cancelled = false;
    CHECK(playExpecting(mixer, expect, 40000, [&] {
        if (!cancelled && expect.logical >= 15000) {
            mixer.setLoop(10000, 35000, false);  // Antes da decisão (1 s antes do fim).
            cancelled = true;
        }
    }));
    CHECK(mixer.loopWraps() == 0);
    CHECK(!mixer.jumpPending());
}

void testJumpReplacesLoop() {
    std::printf("Salto: armado durante um loop, sai do loop no fim do trecho e vai ao destino\n");
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    load(mixer, 10000, {{1, 10000, 60000, codedMono()}, {2, 10000, 60000, codedRightOnly()}}, loopConfig());
    mixer.setLoop(20000, 35000, true);
    LoopExpectation expect{20000, 35000, 100};
    expect.wrappingPasses = 1000;
    mixer.play();
    bool armed = false;
    CHECK(playExpecting(mixer, expect, 55000, [&] {
        if (!armed && mixer.loopWraps() == 1 && expect.logical >= 20500) {
            mixer.setJump(35000, 45000);  // Começo da passagem: antes da decisão.
            CHECK(!mixer.loopEnabled());
            CHECK(mixer.jumpPending());
            expect.start = 45000;          // A próxima volta vai ao destino do salto…
            expect.wrappingPasses = expect.passes + 1;  // …e é a última.
            armed = true;
        }
    }));
    CHECK(armed);
    CHECK(mixer.loopWraps() == 2);
    CHECK(!mixer.jumpPending());
    CHECK(!mixer.loopEnabled());
}

// ---- Metrônomo novo (4.12.1) --------------------------------------------------------------------

// Banco de teste: sons de 10 frames com valores fáceis de reconhecer (forte 1,0; fraco 0,5; voz n
// = 0,1·n), na taxa `rate`.
std::unique_ptr<MetronomeBank> testBank(int32_t rate, int32_t voices = 0, size_t length = 10) {
    auto bank = std::make_unique<MetronomeBank>();
    bank->sampleRate = rate;
    bank->sounds[MetronomeBank::kAccent].assign(length, 1.0f);
    bank->sounds[MetronomeBank::kBeat].assign(length, 0.5f);
    for (int32_t n = 1; n <= voices; ++n) {
        bank->sounds[static_cast<size_t>(MetronomeBank::kFirstVoice + n - 1)].assign(length, 0.1f * n);
    }
    return bank;
}

// Toca `frames` frames da música a partir de 0 em blocos de tamanhos irregulares; devolve o canal
// esquerdo (o direito é igual).
std::vector<float> renderMetronomeSong(Metronome& m, int32_t rate, int64_t frames) {
    std::vector<float> left(static_cast<size_t>(frames), 0.0f);
    std::vector<float> block(2 * 512);
    const int32_t sizes[] = {37, 64, 1, 255, 512, 100, 3};
    int64_t done = 0;
    for (int i = 0; done < frames; ++i) {
        const int32_t count = static_cast<int32_t>(std::min<int64_t>(sizes[i % 7], frames - done));
        std::fill(block.begin(), block.end(), 0.0f);
        m.mixSong(done, count, rate, block.data());
        for (int32_t k = 0; k < count; ++k) left[static_cast<size_t>(done + k)] = block[2 * static_cast<size_t>(k)];
        done += count;
    }
    return left;
}

void testMetronomeGrid() {
    std::printf("Metrônomo: grade em frames (BPM, origem, tempos antes da origem, BPM quebrado)\n");
    Metronome m;
    m.setGrid(120.0, 4, 0.0);
    CHECK(m.beatFrame(0, 10000) == 0);
    CHECK(m.beatFrame(1, 10000) == 5000);
    CHECK(m.beatFrame(-1, 10000) == -5000);
    m.setGrid(120.0, 4, 1250.0);  // 1º tempo em 1,25 s.
    CHECK(m.beatFrame(0, 10000) == 12500);
    CHECK(m.beatFrame(-2, 10000) == 2500);
    m.setGrid(7.0, 4, 0.0);  // 60/7 s por tempo: 85714,28… frames a 10 kHz.
    CHECK(m.beatFrame(1, 10000) == 85715);
    CHECK(m.beatFrame(7, 10000) == 600000);  // Sete tempos = 60 s exatos, sem erro acumulado.
}

void testMetronomeCompoundCount() {
    std::printf("Metrônomo: 6/8 na semínima pontuada conta as colcheias 1 a 6; Click igual em todas\n");
    Metronome m;
    auto bank = testBank(12000, 12);
    bank->sounds[MetronomeBank::kSub].assign(10, 0.25f);
    m.installBank(std::move(bank));
    m.setGrid(60.0, 2, 0.0, 3);  // 1 tempo por segundo, 3 colcheias de 4000 frames.
    m.setMode(Metronome::kCount);
    m.setGain(1.0f);
    m.setEnabled(true);
    // 31000 frames: a última conferência "entre colcheias" lê o frame 30000 (7 * 4000 + 2000).
    std::vector<float> out = renderMetronomeSong(m, 12000, 31000);
    // 1, 2, 3, 4, 5, 6 e o compasso seguinte: 1, 2.
    const int voices[] = {1, 2, 3, 4, 5, 6, 1, 2};
    bool count = true;
    for (int i = 0; i < 8; ++i) {
        const float v = out[static_cast<size_t>(i * 4000)];
        if (std::fabs(v - 0.1f * voices[i]) > 1e-5f) {
            std::printf("  colcheia %d: %.3f, esperado %.3f\n", i, v, 0.1f * voices[i]);
            count = false;
        }
        if (std::fabs(out[static_cast<size_t>(i * 4000 + 2000)]) > 1e-6f) count = false;  // Nada entre elas.
    }
    CHECK(count);

    m.setMode(Metronome::kClick);
    Metronome fresh;
    auto clickBank = testBank(12000);
    clickBank->sounds[MetronomeBank::kSub].assign(10, 0.25f);
    fresh.installBank(std::move(clickBank));
    fresh.setGrid(60.0, 2, 0.0, 3);
    fresh.setGain(1.0f);
    fresh.setEnabled(true);
    out = renderMetronomeSong(fresh, 12000, 30000);
    // Todas as colcheias com o mesmo click (sem o 1 agudo nem colcheias baixas).
    const float clicks[] = {0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f};
    bool click = true;
    for (int i = 0; i < 7; ++i) click = click && std::fabs(out[static_cast<size_t>(i * 4000)] - clicks[i]) < 1e-6f;
    CHECK(click);
    CHECK(fresh.beatFrame(1, 12000) == 12000);  // beatFrame continua em tempos, não em colcheias.
}

void testMetronomePan() {
    std::printf("Metrônomo: R/L com a lei das faixas (o lado oposto desce)\n");
    for (float pan : {-1.0f, -0.5f, 0.0f, 0.5f, 1.0f}) {
        Metronome m;
        m.installBank(testBank(10000));
        m.setGrid(120.0, 4, 0.0);
        m.setGain(1.0f);
        m.setPan(pan);
        m.setEnabled(true);
        static float out[2 * 100];
        std::fill(out, out + 200, 0.0f);
        m.mixSong(0, 100, 10000, out);
        const float left = pan <= 0.0f ? 1.0f : 1.0f - pan;
        const float right = pan >= 0.0f ? 1.0f : 1.0f + pan;
        CHECK_NEAR(out[0], 0.5 * left, 1e-6);   // Click (0,5) no 1º tempo: igual aos outros.
        CHECK_NEAR(out[1], 0.5 * right, 1e-6);
    }
}

void testMetronomeClicksOnBeats() {
    std::printf("Metrônomo: click no frame exato de cada tempo, igual em todos (sem 1º agudo)\n");
    Metronome m;
    m.installBank(testBank(10000));
    m.setGrid(120.0, 4, 0.0);
    m.setGain(1.0f);
    m.setEnabled(true);
    const std::vector<float> out = renderMetronomeSong(m, 10000, 25000);
    bool exact = true;
    for (int64_t f = 0; f < 25000; ++f) {
        const int64_t inBeat = f % 5000;
        const int64_t beat = f / 5000;
        const float expected = inBeat < 10 ? 0.5f : 0.0f;
        (void)beat;
        if (std::fabs(out[static_cast<size_t>(f)] - expected) > 1e-6f) {
            if (exact) std::printf("  diferença no frame %lld: %.3f, esperado %.3f\n", static_cast<long long>(f), out[static_cast<size_t>(f)], expected);
            exact = false;
        }
    }
    CHECK(exact);
}

void testMetronomeOriginAndCount() {
    std::printf("Metrônomo: 1º tempo na origem (seção) e contagem com a voz de cada tempo\n");
    Metronome m;
    m.installBank(testBank(10000, 3));  // Vozes só de 1 a 3: o 4º tempo cai no click fraco.
    m.setGrid(120.0, 4, 1250.0);
    m.setMode(Metronome::kCount);
    m.setGain(1.0f);
    m.setEnabled(true);
    const std::vector<float> out = renderMetronomeSong(m, 10000, 20000);
    // Tempos em 2500 (−2: 3º do compasso), 7500 (−1: 4º), 12500 (0: 1º), 17500 (1: 2º).
    CHECK_NEAR(out[2500], 0.3, 1e-6);
    CHECK_NEAR(out[7500], 0.5, 1e-6);   // Sem voz do 4: click fraco.
    CHECK_NEAR(out[12500], 0.1, 1e-6);  // "um".
    CHECK_NEAR(out[17500], 0.2, 1e-6);  // "dois".
    CHECK(out[0] == 0.0f && out[5000] == 0.0f && out[12499] == 0.0f && out[12510] == 0.0f);
}

void testMetronomeCutAndDisable() {
    std::printf("Metrônomo: som novo corta o anterior com fade curto; desligado, só termina o som\n");
    Metronome m;
    m.installBank(testBank(10000, 0, 8000));  // Sons mais longos que um tempo (5000 frames).
    m.setGrid(120.0, 4, 0.0);
    m.setGain(1.0f);
    m.setEnabled(true);
    const std::vector<float> out = renderMetronomeSong(m, 10000, 6000);
    // No frame 5000: click novo (0,5) + o anterior no começo do fade (0,5).
    CHECK_NEAR(out[5000], 1.0, 1e-6);
    CHECK_NEAR(out[5000 + Metronome::kCutFadeFrames / 2], 0.75, 0.02);  // Fade pela metade.
    CHECK_NEAR(out[5000 + Metronome::kCutFadeFrames], 0.5, 1e-6);     // Só o novo.
    bool smooth = true;
    for (int64_t f = 5001; f < 5000 + Metronome::kCutFadeFrames; ++f) {
        smooth = smooth && out[static_cast<size_t>(f)] <= out[static_cast<size_t>(f - 1)] + 1e-6f;
    }
    CHECK(smooth);

    // Desligado no meio do som: o som termina, mas nenhum tempo novo começa.
    Metronome d;
    d.installBank(testBank(10000));
    d.setGrid(120.0, 4, 0.0);
    d.setGain(1.0f);
    d.setEnabled(true);
    std::vector<float> block(2 * 5);
    d.mixSong(0, 5, 10000, block.data());
    d.setEnabled(false);
    std::vector<float> rest(2 * 6000, 0.0f);
    d.mixSong(5, 6000, 10000, rest.data());
    CHECK(rest[0] == 0.5f && rest[2 * 4] == 0.5f && rest[2 * 5] == 0.0f);  // Frames 5–9 ainda soam.
    CHECK(rest[2 * (5000 - 5)] == 0.0f);  // Nada no tempo seguinte.
}

void testMetronomeFreeClock() {
    std::printf("Metrônomo: relógio próprio começa num 1º tempo e ignora a origem da música\n");
    Metronome m;
    m.installBank(testBank(10000));
    m.setGrid(120.0, 4, 1250.0);
    m.setGain(1.0f);
    m.setEnabled(true);
    std::vector<float> out(2 * 21000, 0.0f);
    m.mixFree(7000, 10000, out.data(), 1.0f);
    m.mixFree(14000, 10000, out.data() + 2 * 7000, 0.5f);  // Ganho extra (Master) só no 2º bloco.
    CHECK(out[0] == 0.5f);               // 1º tempo logo no começo.
    CHECK(out[2 * 5000] == 0.5f);        // 2º tempo, sem ganho extra.
    CHECK(out[2 * 10000] == 0.25f);      // 3º tempo × 0,5.
    CHECK(out[2 * 20000] == 0.25f);      // Novo compasso × 0,5 (mesmo click).
    m.resetFree();
    std::vector<float> again(2 * 10, 0.0f);
    m.mixFree(10, 10000, again.data(), 1.0f);
    CHECK(again[0] == 0.5f);  // Recomeça no 1º tempo.

    // Banco em outra taxa: silêncio (nunca tom errado).
    Metronome wrong;
    wrong.installBank(testBank(44100));
    wrong.setGrid(120.0, 4, 0.0);
    wrong.setEnabled(true);
    std::vector<float> silent(2 * 100, 0.0f);
    wrong.mixFree(100, 10000, silent.data(), 1.0f);
    CHECK(silent[0] == 0.0f);
}

void testMetronomeSounds() {
    std::printf("Metrônomo: sons de click gerados (4 kits) e reamostragem das vozes\n");
    for (int32_t kit = 0; kit < kMetronomeClickKits; ++kit) {
        const std::vector<float> accent = synthesizeMetronomeClick(kit, true, 48000);
        const std::vector<float> beat = synthesizeMetronomeClick(kit, false, 48000);
        float peakA = 0.0f, peakB = 0.0f;
        for (float v : accent) peakA = std::max(peakA, std::fabs(v));
        for (float v : beat) peakB = std::max(peakB, std::fabs(v));
        CHECK(!accent.empty() && accent.size() <= 48000 / 5);
        CHECK_NEAR(peakA, 0.9, 1e-4);
        CHECK_NEAR(peakB, 0.6, 1e-4);
        CHECK(std::fabs(accent.front()) < 0.05f);  // Ataque sem degrau.
        CHECK(synthesizeMetronomeClick(kit, true, 48000) == accent);  // Sempre o mesmo som.
    }
    const std::vector<float> voice = {0.0f, 1.0f, 0.0f, -1.0f};
    const std::vector<float> doubled = resampleLinear(voice, 22050, 44100);
    CHECK(doubled.size() == 7);
    CHECK_NEAR(doubled[1], 0.5, 1e-6);
    CHECK_NEAR(doubled[2], 1.0, 1e-6);
    CHECK(resampleLinear(voice, 44100, 44100) == voice);
}

void testMixerMetronomeFollowsSong() {
    std::printf("Mixer: metrônomo no frame da música, segue a busca; pausado, só sozinho se pedido\n");
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    loadFade(mixer, {{1, kFadeRate, 60000, constant(0.0f)}});
    mixer.installMetronomeBank(testBank(kFadeRate));
    Metronome& m = mixer.metronome();
    m.setGrid(120.0, 4, 0.0);  // Tempo a cada 5000 frames.
    m.setGain(1.0f);
    m.setEnabled(true);
    mixer.play();
    static float out[2 * 6000];
    // Saída indexada pela posição da música (o mixer pode entregar menos que o pedido no começo).
    std::vector<float> bySong(12000, 0.0f);
    const auto start = std::chrono::steady_clock::now();
    while (mixer.positionFrames() < 6000 && std::chrono::steady_clock::now() - start < std::chrono::seconds(5)) {
        const int64_t before = mixer.positionFrames();
        mixer.render(out, 500);
        for (int64_t i = 0; i < mixer.positionFrames() - before; ++i) bySong[static_cast<size_t>(before + i)] = out[2 * i];
        std::this_thread::sleep_for(std::chrono::microseconds(200));
    }
    // O click (0,5) passa pelo limitador da saída, como a música.
    CHECK_NEAR(bySong[0], MixerCore::softClip(0.5f), 1e-6);
    CHECK(bySong[5000] == 0.5f && bySong[100] == 0.0f && bySong[4999] == 0.0f);

    // Busca para 7000: o próximo tempo é o do frame 10000 da música (3º do compasso, fraco).
    mixer.pause();
    mixer.render(out, 100);
    mixer.seek(7000);
    mixer.play();
    float firstClick = 0.0f;
    int64_t clickAt = -1;
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (clickAt < 0 && std::chrono::steady_clock::now() < deadline) {
        const int64_t before = mixer.positionFrames();
        mixer.render(out, 500);
        const int64_t advanced = mixer.positionFrames() - before;
        for (int64_t i = 0; i < advanced && clickAt < 0; ++i) {
            if (out[2 * i] != 0.0f) {
                clickAt = before + i;
                firstClick = out[2 * i];
            }
        }
        std::this_thread::sleep_for(std::chrono::microseconds(200));
    }
    CHECK(clickAt == 10000);
    CHECK(firstClick == 0.5f);

    // Pausado e sem o modo sozinho: silêncio. Com o modo sozinho: começa num 1º tempo.
    mixer.pause();
    for (int i = 0; i < 4; ++i) mixer.render(out, 500);
    std::fill(out, out + 2 * 6000, 0.0f);
    mixer.render(out, 6000);
    bool silent = true;
    for (int i = 0; i < 2 * 6000; ++i) silent = silent && out[i] == 0.0f;
    CHECK(silent);
    mixer.setMetronomeFreeRunning(true);
    mixer.render(out, 6000);
    CHECK_NEAR(out[0], MixerCore::softClip(0.5f), 1e-6);
    CHECK(out[2 * 5000] == 0.5f);
    const int64_t paused = mixer.positionFrames();
    mixer.render(out, 6000);
    CHECK(mixer.positionFrames() == paused);  // O metrônomo sozinho não anda a música.
}


// ---- Fade de volume (abaixar sem parar) ---------------------------------------------------------

// Toca até a música andar `frames` frames e devolve o canal esquerdo indexado pela posição dela.
std::vector<float> playBySong(MixerCore& mixer, int64_t frames) {
    std::vector<float> bySong;
    static float out[2 * 500];
    const int64_t start = mixer.positionFrames();
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (mixer.positionFrames() - start < frames && std::chrono::steady_clock::now() < deadline) {
        const int64_t before = mixer.positionFrames();
        mixer.render(out, 500);
        for (int64_t i = 0; i < mixer.positionFrames() - before; ++i) bySong.push_back(out[2 * i]);
        std::this_thread::sleep_for(std::chrono::microseconds(200));
    }
    return bySong;
}

void testVolumeFadeLowersWithoutStopping() {
    std::printf("Fade de volume: abaixa até zero sem parar a música, volta, e sem som vale na hora\n");
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    loadFade(mixer, {{1, kFadeRate, 60000, constant(0.5f)}});
    mixer.play();
    std::vector<float> before = playBySong(mixer, 1000);
    CHECK(before.size() >= 1000 && std::fabs(before.back() - 0.5f) < 1e-6f);

    // 100 ms por percurso inteiro = 1000 frames a 10 kHz.
    mixer.setVolumeFade(0.0f, 100);
    std::vector<float> down = playBySong(mixer, 3000);
    bool falling = true;
    for (size_t i = 1; i < 1000 && i < down.size(); ++i) falling = falling && down[i] <= down[i - 1] + 1e-7f;
    CHECK(falling);
    CHECK(down.size() >= 3000);
    CHECK(down[1100] == 0.0f && down[2999] == 0.0f);  // Chegou a zero…
    CHECK(mixer.isPlaying());                          // …e a música continua andando.
    CHECK(mixer.volumeFadeLevel() == 0.0f);
    // Curva quadrática: no meio do percurso, nível 0,5 → ganho 0,25.
    CHECK_NEAR(down[499], 0.5 * 0.25, 0.01);

    mixer.setVolumeFade(1.0f, 100);
    std::vector<float> up = playBySong(mixer, 1500);
    CHECK(up.size() >= 1500 && std::fabs(up[1200] - 0.5f) < 1e-6f);
    CHECK(mixer.volumeFadeLevel() == 1.0f);

    // Pausado (sem som): o novo nível vale já no primeiro frame do play.
    mixer.pause();
    playBySong(mixer, 0);
    static float silent[2 * 200];
    mixer.render(silent, 200);
    mixer.setVolumeFade(0.5f, 5000);
    mixer.play();
    std::vector<float> resumed = playBySong(mixer, 300);
    // Depois da rampa anti-clique da retomada (10 ms = 100 frames), já no novo nível: 0,5 × 0,5².
    CHECK(resumed.size() >= 300);
    if (resumed.size() >= 300) CHECK_NEAR(resumed[150], 0.5 * 0.25, 1e-6);
    CHECK_NEAR(mixer.volumeFadeLevel(), 0.5, 1e-6);
}


// ---- Trecho tocado: começo, fim e fades (4.13.1) -------------------------------------------------

void testTrimGainCurves() {
    std::printf("Trecho: curvas de fade in (sen) e fade out (cos) nos frames certos\n");
    SongTrim trim;
    trim.start = 1000;
    trim.end = 9000;
    trim.fadeIn = 1000;
    trim.fadeOut = 2000;
    CHECK(MixerCore::trimGain(trim, 10000, 1000) < 0.002f);  // Começa do zero…
    CHECK_NEAR(MixerCore::trimGain(trim, 10000, 1500), std::sin(500.5 / 1000.0 * kTestHalfPi), 1e-6);
    CHECK(MixerCore::trimGain(trim, 10000, 2000) == 1.0f);   // …e chega a 1 no fim do fade in.
    CHECK(MixerCore::trimGain(trim, 10000, 5000) == 1.0f);
    CHECK(MixerCore::trimGain(trim, 10000, 6999) == 1.0f);
    CHECK(MixerCore::trimGain(trim, 10000, 7000) > 0.9999f);  // Fade out sai devagar…
    CHECK_NEAR(MixerCore::trimGain(trim, 10000, 8000), std::sin(999.5 / 2000.0 * kTestHalfPi), 1e-6);
    CHECK(MixerCore::trimGain(trim, 10000, 8999) < 0.001f);   // …e cai até zero no fim.
    trim.end = -1;  // Sem fim: o fade out acaba no fim do arquivo.
    CHECK(MixerCore::trimGain(trim, 10000, 9999) < 0.001f);
    CHECK(MixerCore::trimGain(trim, 10000, 7000) == 1.0f);
}

// Toca até a música terminar (ou `maxFrames`); devolve o canal esquerdo indexado pela posição.
std::vector<float> playUntilFinished(MixerCore& mixer, int64_t maxFrames) {
    std::vector<float> bySong;
    static float out[2 * 500];
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (static_cast<int64_t>(bySong.size()) < maxFrames && std::chrono::steady_clock::now() < deadline) {
        const int64_t before = mixer.positionFrames();
        mixer.render(out, 500);
        for (int64_t i = 0; i < mixer.positionFrames() - before; ++i) bySong.push_back(out[2 * i]);
        if (mixer.consumeFinished()) break;
        std::this_thread::sleep_for(std::chrono::microseconds(200));
    }
    return bySong;
}

void testTrimPlaysOnlyTheWindow() {
    std::printf("Trecho: busca fica dentro dele, começa no começo e termina no fim com o fade out\n");
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    loadFade(mixer, {{1, kFadeRate, 10000, constant(0.5f)}});
    SongTrim trim;
    trim.start = 2000;
    trim.end = 6000;
    trim.fadeOut = 1000;
    mixer.setTrim(trim);
    mixer.seek(9000);
    CHECK(mixer.positionFrames() == 6000);  // Depois do fim: vai para o fim.
    mixer.seek(0);
    CHECK(mixer.positionFrames() == 2000);  // Antes do começo: vai para o começo.
    mixer.play();
    std::vector<float> played = playUntilFinished(mixer, 20000);
    CHECK(played.size() == 4000);           // Só [2000, 6000)…
    CHECK(mixer.positionFrames() == 6000);  // …e termina no fim do trecho, não do arquivo.
    CHECK(!mixer.isPlaying());
    if (played.size() == 4000) {
        CHECK_NEAR(played[0], 0.5, 1e-6);     // Começo do trecho sem rampa (nada soava antes).
        CHECK_NEAR(played[2999], 0.5, 1e-6);  // Antes do fade out: volume cheio.
        CHECK_NEAR(played[3500], 0.5 * std::sin(499.5 / 1000.0 * kTestHalfPi), 1e-5);
        CHECK(std::fabs(played[3999]) < 0.001f);
        bool falling = true;
        for (size_t i = 3001; i < 4000; ++i) falling = falling && played[i] <= played[i - 1] + 1e-7f;
        CHECK(falling);
    }

    // Fade in: do começo do trecho, subindo.
    MixerCore in;
    in.setFadeDurationMs(0);
    loadFade(in, {{1, kFadeRate, 10000, constant(0.5f)}});
    SongTrim fadeIn;
    fadeIn.start = 1000;
    fadeIn.fadeIn = 2000;
    in.setTrim(fadeIn);
    in.seek(0);
    in.play();
    std::vector<float> rising = playUntilFinished(in, 3000);
    CHECK(rising.size() >= 3000);
    if (rising.size() >= 3000) {
        CHECK(std::fabs(rising[0]) < 0.001f);
        CHECK_NEAR(rising[1000], 0.5 * std::sin(1000.5 / 2000.0 * kTestHalfPi), 1e-5);
        CHECK_NEAR(rising[2500], 0.5, 1e-6);
    }
    CHECK(in.trim().start == 1000 && in.trim().fadeIn == 2000);
}

void testTrimNextSongStartsAtItsStart() {
    std::printf("Trecho: a próxima armada entra no começo do trecho dela; a atual sai no fim do dela\n");
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    StreamingSession* sa = load(mixer, 10000, {{1, 10000, 20000, constant(0.4f)}});
    SongTrim endEarly;
    endEarly.end = 12000;  // A atual acaba em 12000 (o arquivo vai até 20000).
    mixer.setTrim(endEarly);
    mixer.seek(11000);
    CHECK(waitFilled(sa, 11000));
    auto next = makeSession(10000, {{2, 10000, 30000, constant(0.0f, 0.3f)}});
    CHECK(waitFilled(next.get(), 0));
    CHECK(mixer.armTransition(next, 12000, 0));  // Sem sobreposição, no fim do trecho.
    SongTrim later;
    later.start = 5000;
    CHECK(mixer.setNextTrim(later));
    CHECK(mixer.nextTotalFrames() == 30000);
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (!mixer.nextDataReady() && std::chrono::steady_clock::now() < deadline) {
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    CHECK(mixer.nextDataReady());

    static float out[2 * 4096];
    mixer.play();
    mixer.render(out, 1000);  // A até o fim do trecho dela.
    CHECK(mixer.positionFrames() == 12000);
    CHECK(!mixer.consumeFinished());  // Com a próxima pronta, não para.
    mixer.render(out, 1000);  // A próxima entra do frame 5000 dela.
    CHECK(mixer.consumeTransitionStarted());
    CHECK(mixer.positionFrames() == 6000);
    CHECK_NEAR(out[2 * 500 + 1], 0.3, 1e-6);
    CHECK(mixer.trim().start == 5000);  // O trecho foi junto com a música.

    MixerCore none;
    CHECK(!none.setNextTrim(later));  // Sem próxima armada.
}


// ---- Transpose (4.14.1) --------------------------------------------------------------------------

// Frequência pelo número de subidas por zero (seno limpo) em `samples`.
double zeroCrossingHz(const std::vector<float>& samples, size_t from, size_t to, int32_t rate) {
    int crossings = 0;
    size_t first = 0, last = 0;
    for (size_t i = from + 1; i < to; ++i) {
        if (samples[i - 1] <= 0.0f && samples[i] > 0.0f) {
            if (crossings == 0) first = i;
            last = i;
            ++crossings;
        }
    }
    if (crossings < 2) return 0.0;
    return (crossings - 1) * static_cast<double>(rate) / static_cast<double>(last - first);
}

void testTransposerPitchAndCost() {
    std::printf("Transpose: muda o tom sem mudar o andamento, atraso fixo, sem alocar; custo no aparelho\n");
    const int32_t rate = 48000;
    const int32_t block = 192;  // Callback típico do tablet (4 ms).
    const int32_t seconds = 8;
    for (int32_t semitones : {5, -6, 0}) {
        Transposer t;
        t.configure(rate);
        t.setSemitones(semitones);
        std::vector<float> buf(2 * static_cast<size_t>(block));
        std::vector<float> left;
        left.reserve(static_cast<size_t>(rate) * seconds);
        double phase = 0.0;
        double totalMicros = 0.0, worstMicros = 0.0;
        tCountThisThread = true;
        gThreadAllocations.store(0);
        for (int64_t done = 0; done < static_cast<int64_t>(rate) * seconds; done += block) {
            for (int32_t i = 0; i < block; ++i) {
                const float v = 0.5f * static_cast<float>(std::sin(phase));
                phase += 2.0 * 3.141592653589793 * 440.0 / rate;
                buf[2 * static_cast<size_t>(i)] = v;
                buf[2 * static_cast<size_t>(i) + 1] = v;
            }
            const auto start = std::chrono::steady_clock::now();
            t.process(buf.data(), block);
            const double micros = std::chrono::duration<double, std::micro>(std::chrono::steady_clock::now() - start).count();
            totalMicros += micros;
            worstMicros = std::max(worstMicros, micros);
            for (int32_t i = 0; i < block; ++i) left.push_back(buf[2 * static_cast<size_t>(i)]);
        }
        tCountThisThread = false;
        const long allocations = gThreadAllocations.load();
        const double expected = 440.0 * std::pow(2.0, semitones / 12.0);
        const double measured = zeroCrossingHz(left, left.size() / 2, left.size(), rate);
        double energy = 0.0;
        for (size_t i = left.size() / 2; i < left.size(); ++i) energy += left[i] * left[i];
        const double rms = std::sqrt(energy / static_cast<double>(left.size() / 2));
        const double realtimeShare = totalMicros / (seconds * 1e6);
        std::printf("  %+d semitons: %.1f Hz (esperado %.1f), rms %.3f, atraso %d frames (%.0f ms), "
                    "custo médio %.1f%% do tempo real, pior bloco %.0f µs de %d µs, alocações %ld\n",
                    semitones, measured, expected, rms, t.latencyFrames(), t.latencyFrames() * 1000.0 / rate,
                    realtimeShare * 100.0, worstMicros, block * 1000000 / rate, allocations);
        CHECK(std::fabs(measured - expected) < expected * 0.01);
        CHECK(rms > 0.25 && rms < 0.5);  // Seno de pico 0,5: rms ≈ 0,35.
        CHECK(allocations == 0);
        CHECK(realtimeShare < 0.35);  // Folga para 32 faixas + o resto do mixer.
    }
}

Gen sine(double hz, int32_t rate, float amplitude = 0.5f) {
    return [=](int64_t frame, int32_t) {
        return amplitude * static_cast<float>(std::sin(2.0 * 3.141592653589793 * hz * frame / rate));
    };
}

// Toca em blocos de 192 frames (callback do tablet) até `outputFrames` de saída; devolve o canal
// esquerdo da saída (não indexado pela música: o transpose atrasa o som).
std::vector<float> renderOutput(MixerCore& mixer, int64_t outputFrames, long* allocations = nullptr) {
    std::vector<float> left;
    left.reserve(static_cast<size_t>(outputFrames));
    static float out[2 * 192];
    if (allocations != nullptr) {
        tCountThisThread = true;
        gThreadAllocations.store(0);
    }
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(10);
    while (static_cast<int64_t>(left.size()) < outputFrames && std::chrono::steady_clock::now() < deadline) {
        mixer.render(out, 192);
        if (!mixer.isBuffering()) {
            for (int i = 0; i < 192; ++i) left.push_back(out[2 * i]);
        }
        std::this_thread::sleep_for(std::chrono::microseconds(100));
    }
    if (allocations != nullptr) {
        tCountThisThread = false;
        *allocations = gThreadAllocations.load();
    }
    return left;
}

// Maior salto entre amostras vizinhas (estalo) em [from, to).
float largestStep(const std::vector<float>& samples, size_t from, size_t to) {
    float worst = 0.0f;
    for (size_t i = std::max<size_t>(from, 1); i < to && i < samples.size(); ++i) {
        worst = std::max(worst, std::fabs(samples[i] - samples[i - 1]));
    }
    return worst;
}

void testTransposeInMixer() {
    std::printf("Transpose no mixer: tom, atraso compensado no relógio, sem alocar\n");
    const int32_t rate = 48000;
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    load(mixer, rate, {{1, rate, rate * 6, sine(440.0, rate)}});
    mixer.setTranspose(5);
    CHECK(mixer.transpose() == 5);
    mixer.play();
    long allocations = -1;
    const std::vector<float> left = renderOutput(mixer, rate * 3, &allocations);
    const int64_t latency = mixer.transposeLatencyFrames();
    CHECK(latency > 0);
    CHECK(allocations == 0);
    CHECK(left.size() >= static_cast<size_t>(rate * 3));
    if (left.size() >= static_cast<size_t>(rate * 3)) {
        float early = 0.0f;
        for (int64_t i = 0; i < latency - 1000; ++i) early = std::max(early, std::fabs(left[static_cast<size_t>(i)]));
        CHECK(early < 0.02f);  // O começo da música sai depois do atraso…
        const double hz = zeroCrossingHz(left, static_cast<size_t>(rate * 2), left.size(), rate);
        std::printf("  atraso %lld frames, %.1f Hz (esperado 587,3)\n", static_cast<long long>(latency), hz);
        CHECK(std::fabs(hz - 587.33) < 6.0);  // …já no tom novo.
    }
    // O relógio mostra o que se ouve: a posição processada menos o atraso.
    const int64_t presented = mixer.presentedPositionFrames(0);
    const int64_t expected = mixer.positionFrames() - latency;
    CHECK(std::llabs(presented - expected) <= 2 * 192);
}

void testTransposeFixedTrackOnlyDelayed() {
    std::printf("Transpose: faixa \"Não transpor\" sai igual, só atrasada como o resto\n");
    const int32_t rate = 48000;
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    Gen impulse = [](int64_t frame, int32_t) { return frame == 9600 ? 0.5f : 0.0f; };
    load(mixer, rate, {{1, rate, rate * 2, constant(0.0f)}, {1, rate, rate * 2, impulse}});
    mixer.setTrackTransposeFixed(1, true);
    mixer.setTranspose(3);
    mixer.play();
    const std::vector<float> left = renderOutput(mixer, rate);
    const int64_t latency = mixer.transposeLatencyFrames();
    const size_t at = static_cast<size_t>(9600 + latency);
    CHECK(at < left.size());
    if (at < left.size()) {
        CHECK_NEAR(left[at], 0.5, 1e-6);
        float elsewhere = 0.0f;
        for (size_t i = 0; i < left.size(); ++i) {
            if (i != at) elsewhere = std::max(elsewhere, std::fabs(left[i]));
        }
        CHECK(elsewhere < 1e-4f);
    }
}

void testTransposeSwitchWhilePlaying() {
    std::printf("Transpose: ligar e voltar a 0 tocando, sem estalo\n");
    const int32_t rate = 48000;
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    load(mixer, rate, {{1, rate, rate * 10, sine(440.0, rate)}});
    mixer.play();
    std::vector<float> all = renderOutput(mixer, rate / 2);  // Som direto.
    mixer.setTranspose(4);
    std::vector<float> on = renderOutput(mixer, rate * 2);
    all.insert(all.end(), on.begin(), on.end());
    const double hzOn = zeroCrossingHz(all, all.size() - rate / 2, all.size(), rate);
    mixer.setTranspose(0);  // Tocando: continua pelo transposer, agora sem mudar o tom.
    std::vector<float> off = renderOutput(mixer, rate);
    all.insert(all.end(), off.begin(), off.end());
    const double hzOff = zeroCrossingHz(all, all.size() - rate / 2, all.size(), rate);
    // Seno de 440 Hz e pico 0,5 muda no máximo ≈ 0,029 por amostra; o de 554 Hz, ≈ 0,036.
    const float step = largestStep(all, 0, all.size());
    std::printf("  ligado %.1f Hz (esperado 554,4), em 0 %.1f Hz, maior salto %.3f\n", hzOn, hzOff, step);
    for (size_t i = 1; i < all.size(); ++i) {
        if (std::fabs(all[i] - all[i - 1]) > 0.08f) {
            std::printf("  salto em %zu (som direto até %d; ligado até %d): %.3f -> %.3f\n", i, rate / 2,
                        rate / 2 + 2 * rate, all[i - 1], all[i]);
        }
    }
    CHECK(std::fabs(hzOn - 554.37) < 6.0);
    CHECK(std::fabs(hzOff - 440.0) < 5.0);
    CHECK(step < 0.08f);
    CHECK(mixer.transposeLatencyFrames() > 0);  // Ainda pelo transposer (em 0) até parar.
    mixer.pause();
    renderOutput(mixer, 2000);
    mixer.play();
    renderOutput(mixer, 2000);
    CHECK(mixer.transposeLatencyFrames() == 0);  // Depois da pausa, em 0: som direto, sem atraso.
}

void testTransposeEndDrainsTail() {
    std::printf("Transpose: no fim da música, o atraso ainda sai antes de terminar\n");
    const int32_t rate = 48000;
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    load(mixer, rate, {{1, rate, rate, sine(440.0, rate)}});
    mixer.setTranspose(2);
    mixer.play();
    std::vector<float> left;
    static float out[2 * 192];
    int64_t afterEnd = 0;
    bool finished = false;
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(10);
    while (!finished && std::chrono::steady_clock::now() < deadline) {
        const bool atEnd = mixer.positionFrames() >= rate;
        mixer.render(out, 192);
        if (atEnd) {
            for (int i = 0; i < 192; ++i) afterEnd += std::fabs(out[2 * i]) > 0.05f ? 1 : 0;
        }
        finished = mixer.consumeFinished();
        std::this_thread::sleep_for(std::chrono::microseconds(100));
    }
    const int64_t latency = 7200;  // Preset do transposer a 48 kHz.
    std::printf("  frames com som depois do fim do arquivo: %lld (atraso %lld)\n",
                static_cast<long long>(afterEnd), static_cast<long long>(latency));
    CHECK(finished);
    CHECK(afterEnd > latency * 7 / 10);  // O fim da música (que estava no transposer) foi ouvido.
    CHECK(!mixer.isPlaying());
}

// ---- Modo dividido (4.16.3) ------------------------------------------------------------------------

void testSplitModeRoutesTracksAndMetronome() {
    std::printf("Modo dividido: faixas marcadas em mono no L, o resto em mono no R, metrônomo no L, sem pan\n");
    MixerCore mixer;
    mixer.setFadeDurationMs(0);
    // Faixa 0 (click, mono 0,4) vai para o L; faixa 1 (música, estéreo 0,2/0,6) vai para o R.
    load(mixer, 10000, {{1, 10000, 20000, constant(0.4f)}, {2, 10000, 20000, constant(0.2f, 0.6f)}});
    mixer.setTrackPan(1, 1.0f);  // Pan não vale no modo dividido.
    mixer.setTrackSplitLeft(0, true);
    mixer.setSplitMode(true);
    mixer.play();
    static float out[2 * 512];
    mixer.render(out, 512);
    CHECK_NEAR(out[2 * 300], 0.4, 1e-6);      // L: só o click.
    CHECK_NEAR(out[2 * 300 + 1], 0.4, 1e-6);  // R: música em mono, (0,2 + 0,6) / 2.
    // Sem o modo: volta ao estéreo de sempre (com o pan).
    mixer.setSplitMode(false);
    mixer.render(out, 512);
    CHECK_NEAR(out[2 * 300], 0.4 + 0.0, 1e-6);       // Música com pan todo à direita: L só o click.
    CHECK_NEAR(out[2 * 300 + 1], MixerCore::softClip(0.4f + 0.6f), 1e-6);  // R: click + direito (no limitador).

    // Metrônomo: só no L com o modo ligado, mesmo com pan à direita.
    Metronome m;
    m.installBank(testBank(10000));
    m.setGrid(120.0, 4, 0.0);
    m.setGain(1.0f);
    m.setPan(1.0f);
    m.setForceLeft(true);
    m.setEnabled(true);
    static float click[2 * 100];
    std::fill(click, click + 200, 0.0f);
    m.mixSong(0, 100, 10000, click);
    CHECK_NEAR(click[0], 0.5, 1e-6);  // Click (o mesmo em todos os tempos), todo no L.
    CHECK_NEAR(click[1], 0.0, 1e-6);
}

// ---- Diagnóstico com arquivos reais (não roda nos testes; só com --diag-transpose) --------------

// Lê o cabeçalho de um WAV PCM/float: devolve o formato ou dataBytes = 0.
PcmSourceFormat readWavFormat(int fd) {
    PcmSourceFormat format;
    unsigned char header[12];
    if (pread(fd, header, 12, 0) != 12 || std::memcmp(header, "RIFF", 4) != 0 || std::memcmp(header + 8, "WAVE", 4) != 0) {
        return format;
    }
    int64_t offset = 12;
    int16_t audioFormat = 0, channels = 0, bits = 0;
    int32_t rate = 0;
    while (true) {
        unsigned char chunk[8];
        if (pread(fd, chunk, 8, offset) != 8) break;
        const uint32_t size = chunk[4] | (chunk[5] << 8) | (chunk[6] << 16) | (static_cast<uint32_t>(chunk[7]) << 24);
        if (std::memcmp(chunk, "fmt ", 4) == 0) {
            unsigned char fmt[16];
            if (pread(fd, fmt, 16, offset + 8) != 16) break;
            audioFormat = static_cast<int16_t>(fmt[0] | (fmt[1] << 8));
            channels = static_cast<int16_t>(fmt[2] | (fmt[3] << 8));
            rate = fmt[4] | (fmt[5] << 8) | (fmt[6] << 16) | (fmt[7] << 24);
            bits = static_cast<int16_t>(fmt[14] | (fmt[15] << 8));
            if (audioFormat == static_cast<int16_t>(0xFFFE) && size >= 26) audioFormat = bits == 32 ? 3 : 1;
        } else if (std::memcmp(chunk, "data", 4) == 0) {
            format.dataOffset = offset + 8;
            format.dataBytes = size;
            break;
        }
        offset += 8 + size + (size & 1);
    }
    format.channels = channels;
    format.sampleRate = rate;
    format.encoding = audioFormat == 3 ? PcmEncoding::F32 : bits == 24 ? PcmEncoding::S24 : PcmEncoding::S16;
    return format;
}

// --diag-transpose <segundos de início> <ganho:caminho>...: toca 20 s da música no mixer com o
// tom 0, +2, −2 e +4 e mede o que passa do limitador (estouro).
int diagTranspose(int argc, char** argv) {
    const double startSeconds = std::atof(argv[2]);
    std::vector<std::pair<float, std::string>> tracks;
    for (int i = 3; i < argc; ++i) {
        const std::string arg = argv[i];
        const size_t colon = arg.find(':');
        tracks.emplace_back(std::stof(arg.substr(0, colon)), arg.substr(colon + 1));
    }
    for (int semitones : {0, 2, -2, 4}) {
        int32_t rate = 0;
        auto session = std::unique_ptr<StreamingSession>();
        for (const auto& track : tracks) {
            const int fd = open(track.second.c_str(), O_RDONLY);
            if (fd < 0) { std::printf("não abriu %s\n", track.second.c_str()); return 1; }
            const PcmSourceFormat format = readWavFormat(fd);
            if (!session) {
                rate = format.sampleRate;
                session = std::make_unique<StreamingSession>(rate, kNoLimit, StreamingConfig());
            }
            FdSource source;
            if (openFdSource(fd, 0, source) != kLoadOk) return 1;
            close(fd);
            if (session->addTrack(source.readAt, format, source.close) != kLoadOk) {
                std::printf("faixa recusada %s\n", track.second.c_str());
                return 1;
            }
        }
        session->start();
        MixerCore mixer;
        StreamingSession* raw = session.get();
        mixer.setSession(std::move(session));
        for (size_t i = 0; i < tracks.size(); ++i) mixer.setTrackGain(static_cast<int32_t>(i), tracks[i].first);
        mixer.seek(static_cast<int64_t>(startSeconds * rate));
        waitFor([&] { return raw->dataReady(); }, 10000);
        mixer.setTranspose(semitones);
        mixer.play();
        static float out[2 * 192];
        int64_t frames = 0, clipped = 0, nearFull = 0;
        double energy = 0.0;
        float peak = 0.0f;
        const int64_t total = static_cast<int64_t>(rate) * 20;
        const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(60);
        while (frames < total && std::chrono::steady_clock::now() < deadline) {
            mixer.render(out, 192);
            if (mixer.isBuffering()) { std::this_thread::sleep_for(std::chrono::milliseconds(2)); continue; }
            // Pula o atraso do transposer (silêncio inicial) para comparar música com música.
            if (mixer.positionFrames() < static_cast<int64_t>(startSeconds * rate) + rate) continue;
            for (int i = 0; i < 2 * 192; ++i) {
                const float v = std::fabs(out[i]);
                peak = std::max(peak, v);
                energy += static_cast<double>(v) * v;
                if (v > 0.891251f) ++clipped;      // Passou do limitador (−1 dBFS): está comprimindo.
                if (v > 0.98f) ++nearFull;         // Quase no teto: distorção audível.
            }
            frames += 192;
        }
        const double rms = std::sqrt(energy / std::max<int64_t>(1, 2 * frames));
        std::printf("tom %+d: pico %.3f (%.1f dBFS), rms %.3f (%.1f dBFS), amostras acima de -1 dBFS %.3f%%, acima de 0,98 %.3f%%\n",
                    semitones, peak, 20 * std::log10(std::max(peak, 1e-9f)), rms, 20 * std::log10(std::max(rms, 1e-9)),
                    100.0 * clipped / std::max<int64_t>(1, 2 * frames), 100.0 * nearFull / std::max<int64_t>(1, 2 * frames));
        mixer.setSession(nullptr);
    }
    return 0;
}


int main(int argc, char** argv) {
    if (argc >= 3 && std::string(argv[1]) == "--diag-transpose") return diagTranspose(argc, argv);
    // Preservados (3.1/3.2), agora sobre streaming.
    testPcmConversion();
    testMixesSeveralTracks();
    testPositionAdvancesByFrames();
    testPauseAndResume();
    testStopAndRestart();
    testDifferentDurations();
    testResamplerAndReferenceLoader();
    testGainAndClipping();
    testSessionSwapWhileRendering();
    testPauseFadePreservesPosition();
    testResumeFadeKeepsSync();
    testStopFadeReturnsToZero();
    testPauseDuringFadeIn();
    testEndOfSessionWithFades();
    testSettleSilentWithoutCallbacks();
    // Streaming (3.3).
    testSpscRingConcurrency();
    testReaderMatchesReference();
    testMemoryIndependentOfDuration();
    testContinuousConsumption();
    testUnderrunHoldsAllTracks();
    testSeekWhilePlayingUsesFades();
    testSeekForwardBackward();
    testSeekWhilePaused();
    testRapidConsecutiveSeeks();
    testDifferentRatesStayInSync();
    testOverflowAndBudget();
    testReadFailureDuringPlayback();
    testInaccessibleSourcesAndDescriptors();
    testCancellationDuringPreparation();
    testCallbackWithoutAllocationOrBlocking();
    // Posição apresentada (3.4).
    testPresentationClockMapping();
    testPresentationClockConcurrent();
    testMixerPresentedPosition();
    // Fade de performance (3.6).
    testPerformanceFadeCurveAndStop();
    testPerformanceFadeKeepsSync();
    testPerformanceFadeCancelledByPauseAndPlay();
    testPerformanceFadeCancelledBySeek();
    testPerformanceFadeFreezesDuringUnderrun();
    // Forma de onda (3.7).
    testPeaksPerTimeBucket();
    testPeaksAlignAcrossRates();
    testPeaksEncodingsAndChannels();
    testPeaksStepsAndFailures();
    // Mixer (3.10).
    testTrackGainsSteadyAndIndependent();
    testTrackGainRampWithoutSteps();
    testMasterGainRamp();
    testGainsSnapWhenSilentAndResetOnNewSession();
    testThirtyTwoTracksWithMovingFaders();
    // Transição entre músicas (4.4.2).
    testTransitionEqualPowerHandover();
    testTransitionKeepsEachSongInSync();
    testTransitionFreezesOnUnderrun();
    testTransitionArmCancelAndRefusals();
    testNextReadErrorIsReported();
    testSeekDuringTransitionRetiresOutgoing();
    testTransitionWithoutOverlapAtEnd();
    testTransitionThirtyTwoPlusThirtyTwo();
    // Loop de seção: preparação (4.6.1).
    testLoopWrapsSampleExact();
    testLoopEnabledLateUsesSkip();
    testLoopDisabledAfterDecisionDoesOneMorePass();
    testLoopTracksOfDifferentLengths();
    testLoopResetBySeek();
    // Loop de seção: mixer (4.6.2).
    testMixerLoopWrapsSampleAccurate();
    testMixerLoopHoldsTransitionAndEnd();
    testMixerLoopEnabledLate();
    testMixerLoopSurvivesSeek();
    // Medidores de sinal (4.8).
    testMetersReportPeaksAndReset();
    // Salto natural de seção (4.9).
    testJumpBackwardOnce();
    testJumpForward();
    testJumpCancelledBeforeDecision();
    testJumpReplacesLoop();
    // Metrônomo novo (4.12.1).
    testMetronomeGrid();
    testMetronomeClicksOnBeats();
    testMetronomePan();
    testMetronomeCompoundCount();
    testMetronomeOriginAndCount();
    testMetronomeCutAndDisable();
    testMetronomeFreeClock();
    testMetronomeSounds();
    testMixerMetronomeFollowsSong();
    // Fade de volume.
    testVolumeFadeLowersWithoutStopping();
    testTrimGainCurves();
    testTrimPlaysOnlyTheWindow();
    testTrimNextSongStartsAtItsStart();
    testTransposerPitchAndCost();
    testTransposeInMixer();
    testTransposeFixedTrackOnlyDelayed();
    testTransposeSwitchWhilePlaying();
    testTransposeEndDrainsTail();
    testSplitModeRoutesTracksAndMetronome();
    std::printf("\n%d verificações, %d falhas\n", gChecks, gFailures);
    return gFailures == 0 ? 0 : 1;
}
