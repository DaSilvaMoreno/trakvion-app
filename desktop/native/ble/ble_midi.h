#pragma once

// Bluetooth MIDI (BLE-MIDI) do PC: a mesma conexão direta do app Android (buscar, conectar, achar o
// serviço MIDI, ligar as notificações), feita pelo Bluetooth do sistema: WinRT no Windows
// (ble_midi_win.cpp) e CoreBluetooth no Mac (ble_midi_mac.mm). Os pacotes saem como chegam do
// aparelho (com o envelope BLE-MIDI); quem decodifica é o Kotlin, com o decodificador do Android.
// Arquivos iguais no SF2 Studio e no Trakvion (desktop/native/ble).

#include <cstdint>

namespace blemidi {

enum State {
    kConnecting = 1,   // detalhe: "" ou "pairing" (o aparelho pediu pareamento)
    kReady = 2,        // notificações ligadas: as notas já chegam
    kDisconnected = 3, // caiu depois de pronto
    kFailed = 4,       // detalhe: "unreachable", "noservice", "refused", "off", "denied"
    kScanStopped = 5,  // detalhe: "" (fim normal), "off", "noadapter", "denied", "error"
};

enum DeviceFlags {
    kFlagMidiService = 1, // anuncia o serviço MIDI
    kFlagPaired = 2,      // pareado ou já ligado ao sistema (pode não estar se anunciando)
};

struct Callbacks {
    // id: endereço no Windows ("AA:BB:CC:DD:EE:FF"), identificador do CoreBluetooth no Mac
    void (*device)(const char* id, const char* name, int flags, int rssi);
    void (*state)(int state, const char* detail);
    void (*packet)(const uint8_t* data, int length);
};

// Chamadas de qualquer thread; o trabalho acontece numa thread própria. Os avisos chegam em threads
// do sistema.
bool init(const Callbacks& callbacks);
void startScan();
void stopScan();
void connect(const char* id);
// Desconecta sem avisar (quem pediu já sabe).
void disconnect();

} // namespace blemidi
