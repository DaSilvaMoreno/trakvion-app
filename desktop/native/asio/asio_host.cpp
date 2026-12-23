// Saída por driver ASIO (ver asio_host.h).
//
// A interface IASIO e os tipos abaixo seguem o formato binário publicado dos drivers ASIO
// (objeto COM registrado em HKLM\SOFTWARE\ASIO, com o próprio CLSID como IID).

#include "asio_host.h"

#ifdef _WIN32

#include <windows.h>
#include <objbase.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdlib>
#include <cstdio>
#include <cstring>
#include <deque>
#include <functional>
#include <future>
#include <memory>
#include <mutex>
#include <thread>

#define LOGA(...) (std::fprintf(stderr, "[asio] " __VA_ARGS__), std::fputc('\n', stderr))

namespace asiohost {

namespace {

using ASIOBool = long;
using ASIOError = long;
using ASIOSampleRate = double;
using ASIOSampleType = long;

constexpr ASIOError ASE_OK = 0;

struct ASIOSamples { unsigned long hi, lo; };
struct ASIOTimeStamp { unsigned long hi, lo; };

struct ASIOClockSource {
    long index;
    long associatedChannel;
    long associatedGroup;
    ASIOBool isCurrentSource;
    char name[32];
};

struct ASIOChannelInfo {
    long channel;
    ASIOBool isInput;
    ASIOBool isActive;
    long channelGroup;
    ASIOSampleType type;
    char name[32];
};

struct ASIOBufferInfo {
    ASIOBool isInput;
    long channelNum;
    void* buffers[2];
};

struct ASIOTime;  // Só repassado de volta ao driver.

struct ASIOCallbacks {
    void (*bufferSwitch)(long doubleBufferIndex, ASIOBool directProcess);
    void (*sampleRateDidChange)(ASIOSampleRate sRate);
    long (*asioMessage)(long selector, long value, void* message, double* opt);
    ASIOTime* (*bufferSwitchTimeInfo)(ASIOTime* params, long doubleBufferIndex, ASIOBool directProcess);
};

struct IASIO : public IUnknown {
    virtual ASIOBool init(void* sysHandle) = 0;
    virtual void getDriverName(char* name) = 0;
    virtual long getDriverVersion() = 0;
    virtual void getErrorMessage(char* string) = 0;
    virtual ASIOError start() = 0;
    virtual ASIOError stop() = 0;
    virtual ASIOError getChannels(long* numInputChannels, long* numOutputChannels) = 0;
    virtual ASIOError getLatencies(long* inputLatency, long* outputLatency) = 0;
    virtual ASIOError getBufferSize(long* minSize, long* maxSize, long* preferredSize, long* granularity) = 0;
    virtual ASIOError canSampleRate(ASIOSampleRate sampleRate) = 0;
    virtual ASIOError getSampleRate(ASIOSampleRate* sampleRate) = 0;
    virtual ASIOError setSampleRate(ASIOSampleRate sampleRate) = 0;
    virtual ASIOError getClockSources(ASIOClockSource* clocks, long* numSources) = 0;
    virtual ASIOError setClockSource(long reference) = 0;
    virtual ASIOError getSamplePosition(ASIOSamples* sPos, ASIOTimeStamp* tStamp) = 0;
    virtual ASIOError getChannelInfo(ASIOChannelInfo* info) = 0;
    virtual ASIOError createBuffers(ASIOBufferInfo* bufferInfos, long numChannels, long bufferSize,
                                    ASIOCallbacks* callbacks) = 0;
    virtual ASIOError disposeBuffers() = 0;
    virtual ASIOError controlPanel() = 0;
    virtual ASIOError future(long selector, void* opt) = 0;
    virtual ASIOError outputReady() = 0;
};

// Mensagens do driver para o app (asioMessage).
enum : long {
    kAsioSelectorSupported = 1,
    kAsioEngineVersion = 2,
    kAsioResetRequest = 3,
    kAsioBufferSizeChange = 4,
    kAsioResyncRequest = 5,
    kAsioLatenciesChanged = 6,
    kAsioSupportsTimeInfo = 7,
};

// Formatos de amostra (só os little-endian, os únicos usados no Windows).
enum : long {
    kInt16LSB = 16,
    kInt24LSB = 17,
    kInt32LSB = 18,
    kFloat32LSB = 19,
    kFloat64LSB = 20,
    kInt32LSB16 = 24,
    kInt32LSB18 = 25,
    kInt32LSB20 = 26,
    kInt32LSB24 = 27,
};

bool supportedType(long type) {
    return (type >= kInt16LSB && type <= kFloat64LSB) || (type >= kInt32LSB16 && type <= kInt32LSB24);
}

std::string toUtf8(const wchar_t* text) {
    const int size = WideCharToMultiByte(CP_UTF8, 0, text, -1, nullptr, 0, nullptr, nullptr);
    if (size <= 1) return {};
    std::string out(static_cast<size_t>(size - 1), '\0');
    WideCharToMultiByte(CP_UTF8, 0, text, -1, out.data(), size, nullptr, nullptr);
    return out;
}

struct DriverEntry {
    std::string name;
    CLSID clsid;
};

std::vector<DriverEntry> readDrivers() {
    std::vector<DriverEntry> drivers;
    HKEY root = nullptr;
    if (RegOpenKeyExW(HKEY_LOCAL_MACHINE, L"SOFTWARE\\ASIO", 0, KEY_READ, &root) != ERROR_SUCCESS) return drivers;
    for (DWORD i = 0;; ++i) {
        wchar_t key[256];
        DWORD keyLength = 256;
        if (RegEnumKeyExW(root, i, key, &keyLength, nullptr, nullptr, nullptr, nullptr) != ERROR_SUCCESS) break;
        wchar_t clsidText[64] = {};
        DWORD size = sizeof(clsidText);
        if (RegGetValueW(root, key, L"CLSID", RRF_RT_REG_SZ, nullptr, clsidText, &size) != ERROR_SUCCESS) continue;
        DriverEntry entry;
        if (CLSIDFromString(clsidText, &entry.clsid) != NOERROR) continue;
        wchar_t description[256] = {};
        size = sizeof(description);
        const bool described =
            RegGetValueW(root, key, L"Description", RRF_RT_REG_SZ, nullptr, description, &size) == ERROR_SUCCESS &&
            description[0] != 0;
        entry.name = toUtf8(described ? description : key);
        drivers.push_back(std::move(entry));
    }
    RegCloseKey(root);
    return drivers;
}

// Thread COM (STA) dona do driver: abre, liga, desliga e fecha sempre nela, com as mensagens
// do Windows sendo atendidas (alguns drivers dependem disso).
class ComThread {
public:
    void run(const std::function<void()>& task) {
        ensureStarted();
        if (std::this_thread::get_id() == threadId_) {
            task();
            return;
        }
        std::promise<void> done;
        auto finished = done.get_future();
        {
            std::lock_guard<std::mutex> lock(mutex_);
            tasks_.emplace_back([&task, &done] {
                task();
                done.set_value();
            });
        }
        SetEvent(wake_);
        finished.wait();
    }

private:
    void ensureStarted() {
        std::call_once(started_, [this] {
            wake_ = CreateEventW(nullptr, FALSE, FALSE, nullptr);
            auto id = std::make_shared<std::promise<std::thread::id>>();
            auto ready = id->get_future();
            std::thread([this, id] {
                CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
                id->set_value(std::this_thread::get_id());
                loop();
            }).detach();
            threadId_ = ready.get();
        });
    }

    void loop() {
        while (true) {
            const DWORD woke = MsgWaitForMultipleObjects(1, &wake_, FALSE, INFINITE, QS_ALLINPUT);
            if (woke == WAIT_OBJECT_0) {
                std::deque<std::function<void()>> pending;
                {
                    std::lock_guard<std::mutex> lock(mutex_);
                    pending.swap(tasks_);
                }
                for (auto& task : pending) task();
            }
            MSG message;
            while (PeekMessageW(&message, nullptr, 0, 0, PM_REMOVE)) {
                TranslateMessage(&message);
                DispatchMessageW(&message);
            }
        }
    }

    std::once_flag started_;
    HANDLE wake_ = nullptr;
    std::thread::id threadId_;
    std::mutex mutex_;
    std::deque<std::function<void()>> tasks_;
};

ComThread& comThread() {
    static ComThread* thread = new ComThread();  // Vive até o fim do processo.
    return *thread;
}

// Conversão de taxa (só quando o app exige uma taxa que o driver recusou): interpolação de
// Hermite com 4 pontos sobre o som que o app renderiza na própria taxa.
class RateConverter {
public:
    void prepare(double step, int32_t maxOutput) {
        step_ = step;
        capacity_ = static_cast<int32_t>(std::ceil(maxOutput * step)) + 8;
        buffer_.assign(static_cast<size_t>(capacity_) * 2, 0.0f);
        have_ = 3;  // Três quadros de silêncio como passado.
        position_ = 1.0;
    }

    void process(RenderFn render, void* user, float* out, int32_t frames) {
        const double last = position_ + (frames - 1) * step_;
        const int32_t needed = std::min(capacity_, static_cast<int32_t>(last) + 3);
        if (needed > have_) {
            render(user, buffer_.data() + have_ * 2, needed - have_);
            have_ = needed;
        }
        for (int32_t i = 0; i < frames; ++i) {
            const double t = position_ + i * step_;
            const int32_t k = static_cast<int32_t>(t);
            const float x = static_cast<float>(t - k);
            for (int c = 0; c < 2; ++c) {
                const float y0 = buffer_[(k - 1) * 2 + c];
                const float y1 = buffer_[k * 2 + c];
                const float y2 = buffer_[(k + 1) * 2 + c];
                const float y3 = buffer_[(k + 2) * 2 + c];
                const float c1 = 0.5f * (y2 - y0);
                const float c2 = y0 - 2.5f * y1 + 2.0f * y2 - 0.5f * y3;
                const float c3 = 0.5f * (y3 - y0) + 1.5f * (y1 - y2);
                out[i * 2 + c] = ((c3 * x + c2) * x + c1) * x + y1;
            }
        }
        position_ += frames * step_;
        const int32_t drop = std::max(0, static_cast<int32_t>(position_) - 1);
        if (drop > 0) {
            std::memmove(buffer_.data(), buffer_.data() + drop * 2, static_cast<size_t>(have_ - drop) * 2 * sizeof(float));
            have_ -= drop;
            position_ -= drop;
        }
    }

private:
    std::vector<float> buffer_;
    int32_t capacity_ = 0;
    int32_t have_ = 0;
    double position_ = 1.0;
    double step_ = 1.0;
};

// Estado do driver aberto. As funções do driver (callbacks sem contexto) leem daqui.
struct Session {
    IASIO* driver = nullptr;
    ASIOBufferInfo buffers[2] = {};
    long types[2] = {};
    int channels = 0;           // 1 ou 2 saídas usadas.
    int32_t bufferFrames = 0;
    bool outputReady = false;
    bool running = false;
    RenderFn render = nullptr;
    ResetFn reset = nullptr;
    void* user = nullptr;
    bool convert = false;
    RateConverter converter;
    std::vector<float> stereo;  // Bloco renderizado (estéreo intercalado).
    ASIOCallbacks callbacks = {};
    Format format;
    int32_t driverIndex = -1;
    int32_t clientRate = 0;
    int32_t driverRate = 0;
};

Session g_session;
std::mutex g_api;  // Serializa open/start/stop/close vindos de threads diferentes.
std::atomic<bool> g_rendering{false};

template <typename T>
void writeInt(void* destination, const float* stereo, int channel, int32_t frames, double scale) {
    T* out = static_cast<T*>(destination);
    for (int32_t i = 0; i < frames; ++i) {
        const float value = std::clamp(stereo[i * 2 + channel], -1.0f, 1.0f);
        out[i] = static_cast<T>(std::lrint(value * scale));
    }
}

void writeChannel(void* destination, long type, const float* stereo, int channel, int32_t frames) {
    switch (type) {
        case kFloat32LSB: {
            float* out = static_cast<float*>(destination);
            for (int32_t i = 0; i < frames; ++i) out[i] = stereo[i * 2 + channel];
            break;
        }
        case kFloat64LSB: {
            double* out = static_cast<double*>(destination);
            for (int32_t i = 0; i < frames; ++i) out[i] = stereo[i * 2 + channel];
            break;
        }
        case kInt16LSB: writeInt<int16_t>(destination, stereo, channel, frames, 32767.0); break;
        case kInt32LSB: writeInt<int32_t>(destination, stereo, channel, frames, 2147483647.0); break;
        case kInt32LSB16: writeInt<int32_t>(destination, stereo, channel, frames, 32767.0); break;
        case kInt32LSB18: writeInt<int32_t>(destination, stereo, channel, frames, 131071.0); break;
        case kInt32LSB20: writeInt<int32_t>(destination, stereo, channel, frames, 524287.0); break;
        case kInt32LSB24: writeInt<int32_t>(destination, stereo, channel, frames, 8388607.0); break;
        case kInt24LSB: {
            uint8_t* out = static_cast<uint8_t*>(destination);
            for (int32_t i = 0; i < frames; ++i) {
                const float value = std::clamp(stereo[i * 2 + channel], -1.0f, 1.0f);
                const int32_t sample = static_cast<int32_t>(std::lrint(value * 8388607.0));
                out[i * 3] = static_cast<uint8_t>(sample);
                out[i * 3 + 1] = static_cast<uint8_t>(sample >> 8);
                out[i * 3 + 2] = static_cast<uint8_t>(sample >> 16);
            }
            break;
        }
        default: break;
    }
}

void onBufferSwitch(long index, ASIOBool /*directProcess*/) {
    Session& s = g_session;
    const int32_t frames = s.bufferFrames;
    float* stereo = s.stereo.data();
    if (s.running && s.render != nullptr) {
        g_rendering.store(true);
        if (s.convert) {
            s.converter.process(s.render, s.user, stereo, frames);
        } else {
            s.render(s.user, stereo, frames);
        }
        g_rendering.store(false);
    } else {
        std::fill(s.stereo.begin(), s.stereo.end(), 0.0f);
    }
    if (s.channels == 1) {
        for (int32_t i = 0; i < frames; ++i) stereo[i * 2] = 0.5f * (stereo[i * 2] + stereo[i * 2 + 1]);
    }
    for (int c = 0; c < s.channels; ++c) writeChannel(s.buffers[c].buffers[index & 1], s.types[c], stereo, c, frames);
    if (s.outputReady) s.driver->outputReady();
}

ASIOTime* onBufferSwitchTimeInfo(ASIOTime* params, long index, ASIOBool directProcess) {
    onBufferSwitch(index, directProcess);
    return params;
}

void onSampleRateChanged(ASIOSampleRate rate) {
    LOGA("o driver trocou a taxa para %.0f Hz", rate);
}

void requestReset() {
    ResetFn reset = g_session.reset;
    void* user = g_session.user;
    if (reset == nullptr) return;
    std::thread([reset, user] { reset(user); }).detach();
}

long onMessage(long selector, long value, void* /*message*/, double* /*opt*/) {
    switch (selector) {
        case kAsioSelectorSupported:
            return value == kAsioEngineVersion || value == kAsioResetRequest || value == kAsioBufferSizeChange ||
                   value == kAsioResyncRequest || value == kAsioLatenciesChanged;
        case kAsioEngineVersion: return 2;
        case kAsioResetRequest:
        case kAsioBufferSizeChange:
            LOGA("o driver pediu para reabrir (mensagem %ld)", selector);
            requestReset();
            return 1;
        case kAsioResyncRequest:
        case kAsioLatenciesChanged: return 1;
        default: return 0;
    }
}

// Escolhe o bloco válido mais perto do pedido (0 = o preferido do driver).
long chooseBuffer(long wanted, long minSize, long maxSize, long preferred, long granularity) {
    if (wanted <= 0 || minSize == maxSize) return preferred;
    const long clamped = std::clamp(wanted, minSize, maxSize);
    if (granularity == -1) {  // Só potências de 2.
        long best = minSize;
        for (long size = minSize; size <= maxSize; size *= 2) {
            if (std::labs(size - clamped) < std::labs(best - clamped)) best = size;
            if (size <= 0) break;
        }
        return best;
    }
    if (granularity > 0) return minSize + (clamped - minSize + granularity / 2) / granularity * granularity;
    return preferred;
}

IASIO* createDriver(int32_t driverIndex, std::string& name) {
    const auto drivers = readDrivers();
    if (driverIndex < 0 || driverIndex >= static_cast<int32_t>(drivers.size())) return nullptr;
    name = drivers[static_cast<size_t>(driverIndex)].name;
    IASIO* driver = nullptr;
    const CLSID& clsid = drivers[static_cast<size_t>(driverIndex)].clsid;
    const HRESULT hr = CoCreateInstance(clsid, nullptr, CLSCTX_INPROC_SERVER, clsid, reinterpret_cast<void**>(&driver));
    if (FAILED(hr) || driver == nullptr) {
        LOGA("%s: o driver não abriu (0x%08lx)", name.c_str(), static_cast<unsigned long>(hr));
        return nullptr;
    }
    if (!driver->init(GetDesktopWindow())) {
        char message[128] = {};
        driver->getErrorMessage(message);
        LOGA("%s: o driver recusou iniciar: %s", name.c_str(), message);
        driver->Release();
        return nullptr;
    }
    return driver;
}

// Cria os blocos do driver no tamanho pedido e anota formato e latência. Roda na thread COM.
bool createBuffersLocked(Session& s, long wantedBuffer) {
    long minSize = 0, maxSize = 0, preferred = 0, granularity = 0;
    if (s.driver->getBufferSize(&minSize, &maxSize, &preferred, &granularity) != ASE_OK || preferred <= 0) {
        LOGA("%s: tamanho de bloco indisponível", s.format.name.c_str());
        return false;
    }
    const long size = chooseBuffer(wantedBuffer, minSize, maxSize, preferred, granularity);
    for (int c = 0; c < s.channels; ++c) {
        s.buffers[c] = ASIOBufferInfo{};
        s.buffers[c].isInput = 0;
        s.buffers[c].channelNum = c;
    }
    s.bufferFrames = static_cast<int32_t>(size);
    s.stereo.assign(static_cast<size_t>(size) * 2, 0.0f);
    if (s.driver->createBuffers(s.buffers, s.channels, size, &s.callbacks) != ASE_OK) {
        LOGA("%s: createBuffers(%ld) falhou", s.format.name.c_str(), size);
        return false;
    }
    long inputLatency = 0, outputLatency = 0;
    s.driver->getLatencies(&inputLatency, &outputLatency);
    s.format.bufferFrames = static_cast<int32_t>(size);
    s.format.minBuffer = static_cast<int32_t>(minSize);
    s.format.maxBuffer = static_cast<int32_t>(maxSize);
    // Latência = bloco + o que o driver informa de saída, contada na taxa do app.
    int64_t latency = size + std::max<long>(0, outputLatency);
    if (s.convert) {
        latency = latency * s.clientRate / s.driverRate;
        s.converter.prepare(static_cast<double>(s.clientRate) / s.driverRate, s.bufferFrames);
    }
    s.format.latencyFrames = static_cast<int32_t>(latency);
    return true;
}

void closeLocked() {
    Session& s = g_session;
    if (s.driver == nullptr) return;
    if (s.running) {
        s.driver->stop();
        s.running = false;
    }
    s.driver->disposeBuffers();
    s.driver->Release();
    s.driver = nullptr;
    s.render = nullptr;
    s.reset = nullptr;
    s.user = nullptr;
    s.driverIndex = -1;
}

}  // namespace

std::vector<std::string> driverNames() {
    std::vector<std::string> names;
    for (auto& driver : readDrivers()) names.push_back(std::move(driver.name));
    return names;
}

bool open(int32_t driverIndex, int32_t wantedRate, bool fixedRate, int32_t wantedBuffer, RenderFn render,
          ResetFn reset, void* user, Format& out) {
    std::lock_guard<std::mutex> api(g_api);
    bool ok = false;
    comThread().run([&] {
        closeLocked();
        Session& s = g_session;
        std::string name;
        IASIO* driver = createDriver(driverIndex, name);
        if (driver == nullptr) return;
        s.driver = driver;
        s.format = Format{};
        s.format.name = name;

        long inputs = 0, outputs = 0;
        if (driver->getChannels(&inputs, &outputs) != ASE_OK || outputs < 1) {
            LOGA("%s: sem saídas", name.c_str());
            closeLocked();
            return;
        }
        s.channels = outputs >= 2 ? 2 : 1;

        // Taxa: a pedida, se o driver aceitar; senão a atual (e, se o app exige a dele, converte).
        ASIOSampleRate current = 0;
        driver->getSampleRate(&current);
        if (wantedRate > 0 && driver->canSampleRate(wantedRate) == ASE_OK) {
            if (std::lrint(current) != wantedRate) driver->setSampleRate(wantedRate);
            current = wantedRate;
        }
        if (current <= 0) {
            for (const double fallback : {48000.0, 44100.0}) {
                if (driver->canSampleRate(fallback) == ASE_OK && driver->setSampleRate(fallback) == ASE_OK) {
                    current = fallback;
                    break;
                }
            }
        }
        const int32_t driverRate = static_cast<int32_t>(std::lrint(current));
        if (driverRate <= 0) {
            LOGA("%s: taxa de amostragem indisponível", name.c_str());
            closeLocked();
            return;
        }
        s.convert = fixedRate && wantedRate > 0 && wantedRate != driverRate;
        s.clientRate = s.convert ? wantedRate : driverRate;
        s.driverRate = driverRate;

        s.callbacks.bufferSwitch = onBufferSwitch;
        s.callbacks.sampleRateDidChange = onSampleRateChanged;
        s.callbacks.asioMessage = onMessage;
        s.callbacks.bufferSwitchTimeInfo = onBufferSwitchTimeInfo;
        if (!createBuffersLocked(s, wantedBuffer)) {
            closeLocked();
            return;
        }
        for (int c = 0; c < s.channels; ++c) {
            ASIOChannelInfo info{};
            info.channel = c;
            info.isInput = 0;
            if (driver->getChannelInfo(&info) != ASE_OK || !supportedType(info.type)) {
                LOGA("%s: formato de amostra %ld não suportado", name.c_str(), info.type);
                closeLocked();
                return;
            }
            s.types[c] = info.type;
        }
        s.outputReady = driver->outputReady() == ASE_OK;
        s.format.sampleRate = s.clientRate;
        s.render = render;
        s.reset = reset;
        s.user = user;
        s.driverIndex = driverIndex;
        out = s.format;
        LOGA("%s aberto: %d Hz no driver%s, bloco %d, %d saída(s)", name.c_str(), driverRate,
             s.convert ? " (convertido)" : "", s.bufferFrames, s.channels);
        ok = true;
    });
    return ok;
}

bool start() {
    std::lock_guard<std::mutex> api(g_api);
    bool ok = false;
    comThread().run([&] {
        Session& s = g_session;
        if (s.driver == nullptr) return;
        if (s.running) {
            ok = true;
            return;
        }
        s.running = true;
        if (s.driver->start() != ASE_OK) {
            s.running = false;
            LOGA("%s: start falhou", s.format.name.c_str());
            return;
        }
        ok = true;
    });
    return ok;
}

void stop() {
    std::lock_guard<std::mutex> api(g_api);
    comThread().run([] {
        Session& s = g_session;
        if (s.driver == nullptr || !s.running) return;
        s.driver->stop();
        s.running = false;
        // Alguns drivers ainda terminam um bloco depois do stop: espera o render acabar.
        while (g_rendering.load()) std::this_thread::yield();
    });
}

void close() {
    std::lock_guard<std::mutex> api(g_api);
    comThread().run([] {
        closeLocked();
        while (g_rendering.load()) std::this_thread::yield();
    });
}

bool setBufferFrames(int32_t frames, Format& out) {
    std::lock_guard<std::mutex> api(g_api);
    bool ok = false;
    comThread().run([&] {
        Session& s = g_session;
        if (s.driver == nullptr || s.running) return;
        if (frames == s.bufferFrames) {
            out = s.format;
            ok = true;
            return;
        }
        s.driver->disposeBuffers();
        if (!createBuffersLocked(s, frames) && !createBuffersLocked(s, 0)) {
            closeLocked();
            return;
        }
        out = s.format;
        ok = true;
    });
    return ok;
}

void showControlPanel(int32_t driverIndex) {
    std::lock_guard<std::mutex> api(g_api);
    comThread().run([driverIndex] {
        Session& s = g_session;
        if (s.driver != nullptr && s.driverIndex == driverIndex) {
            s.driver->controlPanel();
            return;
        }
        std::string name;
        IASIO* driver = createDriver(driverIndex, name);
        if (driver == nullptr) return;
        driver->controlPanel();
        driver->Release();
    });
}

bool probe(int32_t driverIndex, int32_t& channels, int32_t& sampleRate) {
    std::lock_guard<std::mutex> api(g_api);
    bool ok = false;
    comThread().run([&] {
        Session& s = g_session;
        if (s.driver != nullptr && s.driverIndex == driverIndex) {  // Já aberto por este app.
            channels = s.channels;
            sampleRate = s.driverRate;
            ok = true;
            return;
        }
        std::string name;
        IASIO* driver = createDriver(driverIndex, name);
        if (driver == nullptr) return;
        long inputs = 0, outputs = 0;
        ASIOSampleRate rate = 0;
        if (driver->getChannels(&inputs, &outputs) == ASE_OK && outputs > 0 && driver->getSampleRate(&rate) == ASE_OK) {
            channels = outputs >= 2 ? 2 : 1;
            sampleRate = static_cast<int32_t>(std::lrint(rate));
            ok = true;
        }
        driver->Release();
    });
    return ok;
}

}  // namespace asiohost

#else  // Sem ASIO fora do Windows.

namespace asiohost {
std::vector<std::string> driverNames() { return {}; }
bool open(int32_t, int32_t, bool, int32_t, RenderFn, ResetFn, void*, Format&) { return false; }
bool start() { return false; }
void stop() {}
void close() {}
bool setBufferFrames(int32_t, Format&) { return false; }
void showControlPanel(int32_t) {}
bool probe(int32_t, int32_t&, int32_t&) { return false; }
}  // namespace asiohost

#endif
