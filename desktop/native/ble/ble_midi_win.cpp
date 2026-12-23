// Bluetooth MIDI no Windows pelo Bluetooth do próprio Windows (WinRT, Windows 10 1703 ou mais novo).
// Busca: anúncios BLE (busca ativa, para vir o nome) mais os aparelhos já pareados. Conexão: a
// sequência do Android (serviço MIDI sem cache, ler o canal, ligar as notificações; se o aparelho
// recusar por falta de pareamento, pareia e tenta de novo). Tudo roda numa thread própria (MTA); os
// pacotes chegam numa thread do Windows e vão direto para o callback.

#include "ble_midi.h"

// Windows 10: o IBufferByteAccess (robuffer.h) só aparece a partir do Windows 8.
#undef _WIN32_WINNT
#define _WIN32_WINNT 0x0A00
#undef NTDDI_VERSION
#define NTDDI_VERSION 0x0A000000
// No MinGW, boolean e BYTE são o mesmo tipo: o windows.foundation.h declara IReference<boolean> e
// IReference<BYTE> e não compila em C++. A de BYTE já serve para as duas.
#define ____FIReference_1_boolean_INTERFACE_DEFINED__

#include <windows.h>
#include <initguid.h>  // os IIDs dos manipuladores de evento ficam definidos aqui
#include <roapi.h>
#include <wrl/client.h>
#include <wrl/wrappers/corewrappers.h>
#include <windows.foundation.h>
#include <windows.foundation.collections.h>
#include <windows.devices.bluetooth.h>
#include <windows.devices.bluetooth.advertisement.h>
#include <windows.devices.bluetooth.genericattributeprofile.h>
#include <windows.devices.enumeration.h>
#include <windows.devices.radios.h>
#include <windows.storage.streams.h>
#include <robuffer.h>

#include <atomic>
#include <condition_variable>
#include <cstdio>
#include <deque>
#include <functional>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

using Microsoft::WRL::ComPtr;
using Microsoft::WRL::Wrappers::HStringReference;
namespace wf = ABI::Windows::Foundation;
namespace wfc = ABI::Windows::Foundation::Collections;
namespace bt = ABI::Windows::Devices::Bluetooth;
namespace adv = ABI::Windows::Devices::Bluetooth::Advertisement;
namespace gatt = ABI::Windows::Devices::Bluetooth::GenericAttributeProfile;
namespace en = ABI::Windows::Devices::Enumeration;
namespace radios = ABI::Windows::Devices::Radios;

// ---- Interfaces que o LLVM-MinGW não traz. IIDs e ordem dos métodos conferidos nos metadados do
// Windows (Windows.Devices.Bluetooth.winmd e Windows.Devices.Enumeration.winmd); só os primeiros
// métodos de cada uma são declarados (os que o código usa e os anteriores a eles).

struct IBluetoothLEDevice3 : public IInspectable {
    virtual HRESULT STDMETHODCALLTYPE get_DeviceAccessInformation(IInspectable** value) = 0;
    virtual HRESULT STDMETHODCALLTYPE RequestAccessAsync(IInspectable** operation) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetGattServicesAsync(IInspectable** operation) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetGattServicesWithCacheModeAsync(bt::BluetoothCacheMode mode, IInspectable** operation) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetGattServicesForUuidAsync(GUID uuid, IInspectable** operation) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetGattServicesForUuidWithCacheModeAsync(GUID uuid, bt::BluetoothCacheMode mode,
                                                                               IInspectable** operation) = 0;
};
static const IID IID_IBluetoothLEDevice3 = {0xaee9e493, 0x44ac, 0x40dc, {0xaf, 0x33, 0xb2, 0xc1, 0x3c, 0x01, 0xca, 0x46}};

struct IBluetoothLEDeviceStatics2 : public IInspectable {
    virtual HRESULT STDMETHODCALLTYPE GetDeviceSelectorFromPairingState(boolean pairingState, HSTRING* selector) = 0;
};
static const IID IID_IBluetoothLEDeviceStatics2 = {0x5f12c06b, 0x3bac, 0x43e8, {0xad, 0x16, 0x56, 0x32, 0x71, 0xbd, 0x41, 0xc2}};

struct IDevicePairingResult : public IInspectable {
    virtual HRESULT STDMETHODCALLTYPE get_Status(INT32* status) = 0;
};

struct IDeviceInformationPairing : public IInspectable {
    virtual HRESULT STDMETHODCALLTYPE get_IsPaired(boolean* value) = 0;
    virtual HRESULT STDMETHODCALLTYPE get_CanPair(boolean* value) = 0;
    virtual HRESULT STDMETHODCALLTYPE PairAsync(IInspectable** operation) = 0;
};

struct IDeviceInformation2 : public IInspectable {
    virtual HRESULT STDMETHODCALLTYPE get_Kind(INT32* value) = 0;
    virtual HRESULT STDMETHODCALLTYPE get_Pairing(IDeviceInformationPairing** value) = 0;
};
static const IID IID_IDeviceInformation2 = {0xf156a638, 0x7997, 0x48d9, {0xa1, 0x0c, 0x26, 0x9d, 0x46, 0x53, 0x3f, 0x48}};

// Toda IAsyncOperation<T> tem esta forma: IInspectable, put_Completed, get_Completed, GetResults.
struct IAsyncOperationRaw : public IInspectable {
    virtual HRESULT STDMETHODCALLTYPE put_Completed(IUnknown* handler) = 0;
    virtual HRESULT STDMETHODCALLTYPE get_Completed(IUnknown** handler) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetResults(void* results) = 0;
};

namespace {

const GUID kMidiService = {0x03b80e5a, 0xede8, 0x4b33, {0xa7, 0x51, 0x6c, 0xe3, 0x4e, 0xc4, 0xc7, 0x00}};
const GUID kMidiCharacteristic = {0x7772e5db, 0x3868, 0x4112, {0xa1, 0xa9, 0xf2, 0x66, 0x9d, 0x10, 0x6b, 0xf3}};
const IID kIID_IAgileObject = {0x94ea2b94, 0xe9cc, 0x49e0, {0xc0, 0xff, 0xee, 0x64, 0xca, 0x8f, 0x5b, 0x90}};

blemidi::Callbacks g_callbacks{};

// Espera uma operação assíncrona terminar (a thread de trabalho pode esperar) e pega o resultado.
HRESULT awaitOp(IUnknown* op, void* result, DWORD timeoutMs = 15000) {
    if (!op) return E_POINTER;
    ComPtr<::IAsyncInfo> info;
    HRESULT hr = op->QueryInterface(__uuidof(::IAsyncInfo), reinterpret_cast<void**>(info.GetAddressOf()));
    if (FAILED(hr)) return hr;
    AsyncStatus status = AsyncStatus::Started;
    for (DWORD waited = 0; waited <= timeoutMs; waited += 5) {
        info->get_Status(&status);
        if (status != AsyncStatus::Started) break;
        Sleep(5);
    }
    if (status == AsyncStatus::Started) {
        info->Cancel();
        return HRESULT_FROM_WIN32(ERROR_TIMEOUT);
    }
    if (status != AsyncStatus::Completed) {
        HRESULT error = E_FAIL;
        info->get_ErrorCode(&error);
        return FAILED(error) ? error : E_FAIL;
    }
    return reinterpret_cast<IAsyncOperationRaw*>(op)->GetResults(result);
}

template <class T>
HRESULT awaitOp(const ComPtr<T>& op, void* result, DWORD timeoutMs = 15000) {
    return awaitOp(static_cast<IUnknown*>(op.Get()), result, timeoutMs);
}

template <class T>
HRESULT factory(const WCHAR* className, const IID& iid, T** out) {
    return RoGetActivationFactory(HStringReference(className).Get(), iid, reinterpret_cast<void**>(out));
}

std::string utf8(HSTRING text) {
    UINT32 length = 0;
    const wchar_t* raw = WindowsGetStringRawBuffer(text, &length);
    if (!raw || length == 0) return std::string();
    int size = WideCharToMultiByte(CP_UTF8, 0, raw, static_cast<int>(length), nullptr, 0, nullptr, nullptr);
    std::string out(size, '\0');
    WideCharToMultiByte(CP_UTF8, 0, raw, static_cast<int>(length), &out[0], size, nullptr, nullptr);
    return out;
}

std::string addressText(UINT64 address) {
    char text[18];
    snprintf(text, sizeof text, "%02X:%02X:%02X:%02X:%02X:%02X", static_cast<unsigned>((address >> 40) & 0xFF),
             static_cast<unsigned>((address >> 32) & 0xFF), static_cast<unsigned>((address >> 24) & 0xFF),
             static_cast<unsigned>((address >> 16) & 0xFF), static_cast<unsigned>((address >> 8) & 0xFF),
             static_cast<unsigned>(address & 0xFF));
    return text;
}

bool parseAddress(const std::string& text, UINT64* address) {
    UINT64 value = 0;
    int digits = 0;
    for (char c : text) {
        int nibble;
        if (c >= '0' && c <= '9') nibble = c - '0';
        else if (c >= 'a' && c <= 'f') nibble = c - 'a' + 10;
        else if (c >= 'A' && c <= 'F') nibble = c - 'A' + 10;
        else if (c == ':' || c == '-') continue;
        else return false;
        value = (value << 4) | static_cast<UINT64>(nibble);
        ++digits;
    }
    if (digits != 12) return false;
    *address = value;
    return true;
}

void emitState(int state, const char* detail) {
    if (g_callbacks.state) g_callbacks.state(state, detail);
}

// Manipulador de evento COM (o MinGW não traz o Callback() do WRL). Iface é o ITypedEventHandler
// já especializado; o Invoke recebe os dois argumentos dele.
template <class Iface, class Sender, class Args>
class EventHandler : public Iface {
public:
    EventHandler(const IID& iid, std::function<void(Sender, Args)> fn) : iid_(iid), fn_(std::move(fn)) {}

    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void** object) override {
        if (riid == IID_IUnknown || riid == iid_ || riid == kIID_IAgileObject) {
            *object = static_cast<Iface*>(this);
            AddRef();
            return S_OK;
        }
        *object = nullptr;
        return E_NOINTERFACE;
    }
    ULONG STDMETHODCALLTYPE AddRef() override { return ++refs_; }
    ULONG STDMETHODCALLTYPE Release() override {
        ULONG left = --refs_;
        if (left == 0) delete this;
        return left;
    }
    HRESULT STDMETHODCALLTYPE Invoke(Sender sender, Args args) override {
        fn_(sender, args);
        return S_OK;
    }

private:
    std::atomic<ULONG> refs_{1};
    IID iid_;
    std::function<void(Sender, Args)> fn_;
};

using ReceivedHandler = EventHandler<
    wf::ITypedEventHandler<adv::BluetoothLEAdvertisementWatcher*, adv::BluetoothLEAdvertisementReceivedEventArgs*>,
    adv::IBluetoothLEAdvertisementWatcher*, adv::IBluetoothLEAdvertisementReceivedEventArgs*>;
using StoppedHandler = EventHandler<
    wf::ITypedEventHandler<adv::BluetoothLEAdvertisementWatcher*, adv::BluetoothLEAdvertisementWatcherStoppedEventArgs*>,
    adv::IBluetoothLEAdvertisementWatcher*, adv::IBluetoothLEAdvertisementWatcherStoppedEventArgs*>;
using ValueChangedHandler = EventHandler<
    wf::ITypedEventHandler<gatt::GattCharacteristic*, gatt::GattValueChangedEventArgs*>, gatt::IGattCharacteristic*,
    gatt::IGattValueChangedEventArgs*>;
using StatusChangedHandler =
    EventHandler<wf::ITypedEventHandler<bt::BluetoothLEDevice*, IInspectable*>, bt::IBluetoothLEDevice*, IInspectable*>;

// Thread de trabalho: as chamadas do Kotlin só entram na fila.
class Worker {
public:
    void post(std::function<void()> task) {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!started_) {
            // Solta: a thread vive até o app fechar (o Windows encerra junto com o processo).
            std::thread([this] { run(); }).detach();
            started_ = true;
        }
        tasks_.push_back(std::move(task));
        cv_.notify_one();
    }

private:
    void run() {
        RoInitialize(RO_INIT_MULTITHREADED);
        for (;;) {
            std::function<void()> task;
            {
                std::unique_lock<std::mutex> lock(mutex_);
                cv_.wait(lock, [this] { return !tasks_.empty(); });
                task = std::move(tasks_.front());
                tasks_.pop_front();
            }
            task();
        }
    }

    std::mutex mutex_;
    std::condition_variable cv_;
    std::deque<std::function<void()>> tasks_;
    bool started_ = false;
};

Worker g_worker;

// ---- Busca (só na thread de trabalho, menos os eventos)

ComPtr<adv::IBluetoothLEAdvertisementWatcher> g_watcher;
EventRegistrationToken g_receivedToken{}, g_stoppedToken{};
std::atomic<unsigned> g_scanGeneration{0};

void reportDevice(UINT64 address, const std::string& name, int flags, int rssi) {
    if (g_callbacks.device) g_callbacks.device(addressText(address).c_str(), name.c_str(), flags, rssi);
}

void endWatcher() {
    if (!g_watcher) return;
    g_watcher->remove_Received(g_receivedToken);
    g_watcher->remove_Stopped(g_stoppedToken);
    g_watcher->Stop();
    g_watcher.Reset();
}

// "" se o Bluetooth está pronto; senão o motivo ("noadapter", "off").
const char* adapterProblem() {
    ComPtr<bt::IBluetoothAdapterStatics> statics;
    if (FAILED(factory(RuntimeClass_Windows_Devices_Bluetooth_BluetoothAdapter, __uuidof(bt::IBluetoothAdapterStatics),
                       statics.GetAddressOf())))
        return "noadapter";
    ComPtr<wf::IAsyncOperation<bt::BluetoothAdapter*>> op;
    ComPtr<bt::IBluetoothAdapter> adapter;
    if (FAILED(statics->GetDefaultAsync(&op)) || FAILED(awaitOp(op, adapter.GetAddressOf())) || !adapter)
        return "noadapter";
    boolean lowEnergy = false;
    adapter->get_IsLowEnergySupported(&lowEnergy);
    if (!lowEnergy) return "noadapter";
    ComPtr<wf::IAsyncOperation<radios::Radio*>> radioOp;
    ComPtr<radios::IRadio> radio;
    if (SUCCEEDED(adapter->GetRadioAsync(&radioOp)) && SUCCEEDED(awaitOp(radioOp, radio.GetAddressOf())) && radio) {
        radios::RadioState state = radios::RadioState_Unknown;
        // O cabeçalho do MinGW declara o parâmetro como RadioState**; no Windows é RadioState*.
        radio->get_State(reinterpret_cast<radios::RadioState**>(&state));
        if (state != radios::RadioState_On) return "off";
    }
    return "";
}

// Aparelhos já pareados no Windows: um aparelho ligado a outro programa para de se anunciar.
void listPaired(unsigned generation) {
    ComPtr<bt::IBluetoothLEDeviceStatics> statics;
    if (FAILED(factory(RuntimeClass_Windows_Devices_Bluetooth_BluetoothLEDevice, __uuidof(bt::IBluetoothLEDeviceStatics),
                       statics.GetAddressOf())))
        return;
    ComPtr<IBluetoothLEDeviceStatics2> statics2;
    if (FAILED(statics->QueryInterface(IID_IBluetoothLEDeviceStatics2, reinterpret_cast<void**>(statics2.GetAddressOf()))))
        return;
    HSTRING selector = nullptr;
    if (FAILED(statics2->GetDeviceSelectorFromPairingState(true, &selector))) return;
    ComPtr<en::IDeviceInformationStatics> infoStatics;
    ComPtr<wf::IAsyncOperation<en::DeviceInformationCollection*>> findOp;
    ComPtr<wfc::IVectorView<en::DeviceInformation*>> list;
    bool found = SUCCEEDED(factory(RuntimeClass_Windows_Devices_Enumeration_DeviceInformation,
                                   __uuidof(en::IDeviceInformationStatics), infoStatics.GetAddressOf())) &&
                 SUCCEEDED(infoStatics->FindAllAsyncAqsFilter(selector, &findOp)) &&
                 SUCCEEDED(awaitOp(findOp, list.GetAddressOf())) && list;
    WindowsDeleteString(selector);
    if (!found) return;
    unsigned count = 0;
    list->get_Size(&count);
    for (unsigned i = 0; i < count && generation == g_scanGeneration; ++i) {
        ComPtr<en::IDeviceInformation> info;
        if (FAILED(list->GetAt(i, info.GetAddressOf())) || !info) continue;
        HSTRING id = nullptr, name = nullptr;
        info->get_Id(&id);
        info->get_Name(&name);
        ComPtr<wf::IAsyncOperation<bt::BluetoothLEDevice*>> deviceOp;
        ComPtr<bt::IBluetoothLEDevice> device;
        if (SUCCEEDED(statics->FromIdAsync(id, &deviceOp)) && SUCCEEDED(awaitOp(deviceOp, device.GetAddressOf(), 5000)) && device) {
            UINT64 address = 0;
            device->get_BluetoothAddress(&address);
            reportDevice(address, utf8(name), blemidi::kFlagPaired, 0);
            ComPtr<wf::IClosable> closable;
            if (SUCCEEDED(device.As(&closable))) closable->Close();
        }
        WindowsDeleteString(id);
        WindowsDeleteString(name);
    }
}

void doStartScan() {
    endWatcher();
    unsigned generation = ++g_scanGeneration;
    const char* problem = adapterProblem();
    if (*problem) {
        emitState(blemidi::kScanStopped, problem);
        return;
    }

    ComPtr<IInspectable> instance;
    if (FAILED(RoActivateInstance(HStringReference(RuntimeClass_Windows_Devices_Bluetooth_Advertisement_BluetoothLEAdvertisementWatcher).Get(),
                                  instance.GetAddressOf())) ||
        FAILED(instance.As(&g_watcher))) {
        emitState(blemidi::kScanStopped, "error");
        return;
    }
    g_watcher->put_ScanningMode(adv::BluetoothLEScanningMode_Active);

    auto received = new ReceivedHandler(
        IID___FITypedEventHandler_2_Windows__CDevices__CBluetooth__CAdvertisement__CBluetoothLEAdvertisementWatcher_Windows__CDevices__CBluetooth__CAdvertisement__CBluetoothLEAdvertisementReceivedEventArgs,
        [generation](adv::IBluetoothLEAdvertisementWatcher*, adv::IBluetoothLEAdvertisementReceivedEventArgs* args) {
            if (generation != g_scanGeneration || !args) return;
            UINT64 address = 0;
            INT16 rssi = 0;
            args->get_BluetoothAddress(&address);
            args->get_RawSignalStrengthInDBm(&rssi);
            std::string name;
            int flags = 0;
            ComPtr<adv::IBluetoothLEAdvertisement> advertisement;
            if (SUCCEEDED(args->get_Advertisement(advertisement.GetAddressOf())) && advertisement) {
                HSTRING localName = nullptr;
                if (SUCCEEDED(advertisement->get_LocalName(&localName))) {
                    name = utf8(localName);
                    WindowsDeleteString(localName);
                }
                ComPtr<wfc::IVector<GUID>> uuids;
                if (SUCCEEDED(advertisement->get_ServiceUuids(uuids.GetAddressOf())) && uuids) {
                    unsigned count = 0;
                    uuids->get_Size(&count);
                    for (unsigned i = 0; i < count; ++i) {
                        GUID uuid;
                        if (SUCCEEDED(uuids->GetAt(i, &uuid)) && IsEqualGUID(uuid, kMidiService)) flags |= blemidi::kFlagMidiService;
                    }
                }
            }
            reportDevice(address, name, flags, rssi);
        });
    g_watcher->add_Received(received, &g_receivedToken);
    received->Release();

    auto stopped = new StoppedHandler(
        IID___FITypedEventHandler_2_Windows__CDevices__CBluetooth__CAdvertisement__CBluetoothLEAdvertisementWatcher_Windows__CDevices__CBluetooth__CAdvertisement__CBluetoothLEAdvertisementWatcherStoppedEventArgs,
        [generation](adv::IBluetoothLEAdvertisementWatcher*, adv::IBluetoothLEAdvertisementWatcherStoppedEventArgs* args) {
            if (generation != g_scanGeneration) return;
            bt::BluetoothError error = bt::BluetoothError_Success;
            if (args) args->get_Error(&error);
            if (error == bt::BluetoothError_Success) return;
            emitState(blemidi::kScanStopped, error == bt::BluetoothError_RadioNotAvailable ? "off"
                                             : error == bt::BluetoothError_DisabledByPolicy ||
                                                       error == bt::BluetoothError_DisabledByUser
                                                 ? "denied"
                                                 : "error");
        });
    g_watcher->add_Stopped(stopped, &g_stoppedToken);
    stopped->Release();

    if (FAILED(g_watcher->Start())) {
        endWatcher();
        emitState(blemidi::kScanStopped, "error");
        return;
    }
    listPaired(generation);
}

// ---- Conexão (só na thread de trabalho, menos os eventos)

struct Connection {
    ComPtr<bt::IBluetoothLEDevice> device;
    ComPtr<gatt::IGattDeviceService> service;
    ComPtr<gatt::IGattCharacteristic> characteristic;
    EventRegistrationToken valueToken{};
    EventRegistrationToken statusToken{};
    bool ready = false;
};

Connection g_connection;
std::atomic<unsigned> g_connectGeneration{0};

template <class T>
void closeObject(ComPtr<T>& object) {
    if (!object) return;
    ComPtr<wf::IClosable> closable;
    if (SUCCEEDED(object.As(&closable))) closable->Close();
    object.Reset();
}

void teardown() {
    if (g_connection.characteristic) g_connection.characteristic->remove_ValueChanged(g_connection.valueToken);
    if (g_connection.device) g_connection.device->remove_ConnectionStatusChanged(g_connection.statusToken);
    g_connection.characteristic.Reset();
    closeObject(g_connection.service);
    closeObject(g_connection.device);
    g_connection.ready = false;
}

void fail(const char* detail) {
    teardown();
    emitState(blemidi::kFailed, detail);
}

gatt::GattCommunicationStatus enableNotifications() {
    ComPtr<wf::IAsyncOperation<gatt::GattCommunicationStatus>> op;
    gatt::GattCommunicationStatus status = gatt::GattCommunicationStatus_Unreachable;
    if (FAILED(g_connection.characteristic->WriteClientCharacteristicConfigurationDescriptorAsync(
            gatt::GattClientCharacteristicConfigurationDescriptorValue_Notify, &op)) ||
        FAILED(awaitOp(op, &status)))
        return gatt::GattCommunicationStatus_Unreachable;
    return status;
}

// Pareamento pedido pelo app (o Windows mostra a confirmação dele). Verdadeiro se ficou pareado.
bool pair() {
    HSTRING id = nullptr;
    if (FAILED(g_connection.device->get_DeviceId(&id))) return false;
    ComPtr<en::IDeviceInformationStatics> statics;
    ComPtr<wf::IAsyncOperation<en::DeviceInformation*>> infoOp;
    ComPtr<en::IDeviceInformation> info;
    bool ok = SUCCEEDED(factory(RuntimeClass_Windows_Devices_Enumeration_DeviceInformation,
                                __uuidof(en::IDeviceInformationStatics), statics.GetAddressOf())) &&
              SUCCEEDED(statics->CreateFromIdAsync(id, &infoOp)) && SUCCEEDED(awaitOp(infoOp, info.GetAddressOf())) && info;
    WindowsDeleteString(id);
    if (!ok) return false;
    ComPtr<IDeviceInformation2> info2;
    ComPtr<IDeviceInformationPairing> pairing;
    if (FAILED(info->QueryInterface(IID_IDeviceInformation2, reinterpret_cast<void**>(info2.GetAddressOf()))) ||
        FAILED(info2->get_Pairing(pairing.GetAddressOf())) || !pairing)
        return false;
    boolean paired = false, canPair = false;
    pairing->get_IsPaired(&paired);
    if (paired) return true;
    pairing->get_CanPair(&canPair);
    if (!canPair) return false;
    ComPtr<IInspectable> pairOp;
    ComPtr<IDevicePairingResult> result;
    if (FAILED(pairing->PairAsync(pairOp.GetAddressOf())) || FAILED(awaitOp(pairOp, result.GetAddressOf(), 60000)) || !result)
        return false;
    INT32 status = -1;
    result->get_Status(&status);
    return status == 0 /* Paired */ || status == 3 /* AlreadyPaired */;
}

void doConnect(const std::string& id, unsigned generation) {
    teardown();
    auto current = [generation] { return generation == g_connectGeneration; };
    UINT64 address = 0;
    if (!parseAddress(id, &address)) {
        fail("unreachable");
        return;
    }
    const char* problem = adapterProblem();
    if (*problem) {
        fail(*problem == 'o' ? "off" : "unreachable");
        return;
    }
    emitState(blemidi::kConnecting, "");

    // 1/5 o aparelho
    ComPtr<bt::IBluetoothLEDeviceStatics> statics;
    ComPtr<wf::IAsyncOperation<bt::BluetoothLEDevice*>> deviceOp;
    if (FAILED(factory(RuntimeClass_Windows_Devices_Bluetooth_BluetoothLEDevice, __uuidof(bt::IBluetoothLEDeviceStatics),
                       statics.GetAddressOf())) ||
        FAILED(statics->FromBluetoothAddressAsync(address, &deviceOp)) ||
        FAILED(awaitOp(deviceOp, g_connection.device.GetAddressOf())) || !g_connection.device) {
        if (current()) fail("unreachable");
        return;
    }
    if (!current()) return teardown();

    // 2/5 serviço MIDI, sem cache: é isso que faz o Windows conectar
    ComPtr<IBluetoothLEDevice3> device3;
    if (FAILED(g_connection.device->QueryInterface(IID_IBluetoothLEDevice3, reinterpret_cast<void**>(device3.GetAddressOf())))) {
        fail("unreachable");
        return;
    }
    ComPtr<gatt::IGattDeviceServicesResult> servicesResult;
    for (int attempt = 0; attempt < 2 && !servicesResult; ++attempt) {
        ComPtr<IInspectable> op;
        if (FAILED(device3->GetGattServicesForUuidWithCacheModeAsync(kMidiService, bt::BluetoothCacheMode_Uncached,
                                                                     op.GetAddressOf())) ||
            FAILED(awaitOp(op, servicesResult.GetAddressOf())))
            servicesResult.Reset();
        if (servicesResult) {
            gatt::GattCommunicationStatus status = gatt::GattCommunicationStatus_Unreachable;
            servicesResult->get_Status(&status);
            if (status != gatt::GattCommunicationStatus_Success) servicesResult.Reset();
        }
        if (!current()) return teardown();
    }
    if (!servicesResult) {
        fail("unreachable");
        return;
    }
    ComPtr<wfc::IVectorView<gatt::GattDeviceService*>> services;
    unsigned serviceCount = 0;
    if (SUCCEEDED(servicesResult->get_Services(services.GetAddressOf())) && services) services->get_Size(&serviceCount);
    if (serviceCount == 0 || FAILED(services->GetAt(0, g_connection.service.GetAddressOf())) || !g_connection.service) {
        fail("noservice");
        return;
    }

    // 3/5 o canal MIDI
    ComPtr<gatt::IGattDeviceService3> service3;
    ComPtr<wf::IAsyncOperation<gatt::GattCharacteristicsResult*>> charOp;
    ComPtr<gatt::IGattCharacteristicsResult> charResult;
    if (FAILED(g_connection.service.As(&service3)) ||
        FAILED(service3->GetCharacteristicsForUuidWithCacheModeAsync(kMidiCharacteristic, bt::BluetoothCacheMode_Uncached, &charOp)) ||
        FAILED(awaitOp(charOp, charResult.GetAddressOf())) || !charResult) {
        if (current()) fail("unreachable");
        return;
    }
    ComPtr<wfc::IVectorView<gatt::GattCharacteristic*>> characteristics;
    unsigned charCount = 0;
    if (SUCCEEDED(charResult->get_Characteristics(characteristics.GetAddressOf())) && characteristics)
        characteristics->get_Size(&charCount);
    if (charCount == 0 || FAILED(characteristics->GetAt(0, g_connection.characteristic.GetAddressOf())) ||
        !g_connection.characteristic) {
        fail("noservice");
        return;
    }
    if (!current()) return teardown();

    // 4/5 ler o canal (alguns teclados só mandam notas depois de uma leitura)
    {
        ComPtr<wf::IAsyncOperation<gatt::GattReadResult*>> readOp;
        ComPtr<gatt::IGattReadResult> readResult;
        if (SUCCEEDED(g_connection.characteristic->ReadValueWithCacheModeAsync(bt::BluetoothCacheMode_Uncached, &readOp)))
            awaitOp(readOp, readResult.GetAddressOf(), 5000);
    }

    // Avisos: pacotes e queda da conexão
    auto onValue = new ValueChangedHandler(
        IID___FITypedEventHandler_2_Windows__CDevices__CBluetooth__CGenericAttributeProfile__CGattCharacteristic_Windows__CDevices__CBluetooth__CGenericAttributeProfile__CGattValueChangedEventArgs,
        [generation](gatt::IGattCharacteristic*, gatt::IGattValueChangedEventArgs* args) {
            if (generation != g_connectGeneration || !args || !g_callbacks.packet) return;
            ComPtr<ABI::Windows::Storage::Streams::IBuffer> buffer;
            if (FAILED(args->get_CharacteristicValue(buffer.GetAddressOf())) || !buffer) return;
            UINT32 length = 0;
            buffer->get_Length(&length);
            ComPtr<Windows::Storage::Streams::IBufferByteAccess> bytes;
            byte* data = nullptr;
            if (length == 0 || FAILED(buffer.As(&bytes)) || FAILED(bytes->Buffer(&data)) || !data) return;
            g_callbacks.packet(data, static_cast<int>(length));
        });
    g_connection.characteristic->add_ValueChanged(onValue, &g_connection.valueToken);
    onValue->Release();

    auto onStatus = new StatusChangedHandler(IID___FITypedEventHandler_2_Windows__CDevices__CBluetooth__CBluetoothLEDevice_IInspectable,
                                             [generation](bt::IBluetoothLEDevice* device, IInspectable*) {
                                                 if (generation != g_connectGeneration || !device) return;
                                                 bt::BluetoothConnectionStatus status = bt::BluetoothConnectionStatus_Connected;
                                                 device->get_ConnectionStatus(&status);
                                                 if (status != bt::BluetoothConnectionStatus_Disconnected) return;
                                                 g_worker.post([generation] {
                                                     if (generation != g_connectGeneration || !g_connection.ready) return;
                                                     teardown();
                                                     emitState(blemidi::kDisconnected, "");
                                                 });
                                             });
    g_connection.device->add_ConnectionStatusChanged(onStatus, &g_connection.statusToken);
    onStatus->Release();

    // 5/5 ligar as notificações; recusou: pareia e tenta mais uma vez
    gatt::GattCommunicationStatus status = enableNotifications();
    if (status != gatt::GattCommunicationStatus_Success && current()) {
        emitState(blemidi::kConnecting, "pairing");
        if (pair() && current()) {
            Sleep(1000);
            status = enableNotifications();
        }
    }
    if (!current()) return teardown();
    if (status != gatt::GattCommunicationStatus_Success) {
        fail(status == gatt::GattCommunicationStatus_Unreachable ? "unreachable" : "refused");
        return;
    }
    g_connection.ready = true;
    emitState(blemidi::kReady, "");
}

} // namespace

namespace blemidi {

bool init(const Callbacks& callbacks) {
    g_callbacks = callbacks;
    return true;
}

void startScan() {
    g_worker.post(doStartScan);
}

void stopScan() {
    ++g_scanGeneration;
    g_worker.post(endWatcher);
}

void connect(const char* id) {
    unsigned generation = ++g_connectGeneration;
    std::string target = id ? id : "";
    g_worker.post([target, generation] {
        if (generation == g_connectGeneration) doConnect(target, generation);
    });
}

void disconnect() {
    ++g_connectGeneration;
    g_worker.post(teardown);
}

} // namespace blemidi
