#pragma once

// Saída de áudio por driver ASIO (Windows): placas de som profissionais e o ASIO4ALL. Arquivos
// iguais no SF2 Studio e no Trakvion (desktop/native/asio). No Mac não há ASIO: a lista vem vazia.
//
// Um driver aberto por vez no processo. Todas as chamadas ao driver acontecem numa thread COM
// própria; o áudio é pedido ao app pela função de render, na thread do driver.

#include <cstdint>
#include <string>
#include <vector>

namespace asiohost {

// Nas listas de saídas dos apps, o driver ASIO de índice i tem id kFirstId + i.
constexpr int32_t kFirstId = 1000;

inline bool isAsioId(int32_t id) { return id >= kFirstId; }

// Drivers ASIO instalados (nomes do registro do Windows), na ordem dos ids.
std::vector<std::string> driverNames();

struct Format {
    int32_t sampleRate = 0;      // Taxa em que o app renderiza.
    int32_t bufferFrames = 0;    // Tamanho do bloco do driver.
    int32_t latencyFrames = 0;   // Bloco + latência de saída informada pelo driver.
    int32_t minBuffer = 0;
    int32_t maxBuffer = 0;
    std::string name;
};

// Preenche frames estéreo intercalados em float (-1..1).
using RenderFn = void (*)(void* user, float* stereo, int32_t frames);
// O driver pediu para ser reaberto (buffer trocado no painel, placa desligada...). Chamada numa
// thread própria: pode fechar e abrir de novo.
using ResetFn = void (*)(void* user);

// wantedRate 0 = a taxa atual do driver. fixedRate: o app só renderiza em wantedRate; se o
// driver não aceitar essa taxa, o som é convertido aqui. wantedBuffer 0 = o preferido do driver.
bool open(int32_t driverIndex, int32_t wantedRate, bool fixedRate, int32_t wantedBuffer, RenderFn render,
          ResetFn reset, void* user, Format& out);
bool start();
void stop();
void close();
// Troca o tamanho do bloco (só com a saída parada). Falso se não deu.
bool setBufferFrames(int32_t frames, Format& out);
// Painel do driver (no ASIO4ALL, escolha da placa e do buffer).
void showControlPanel(int32_t driverIndex);
// Saídas (até 2, as que o app usa) e taxa atual do driver, sem tocar. Falso se não abriu.
bool probe(int32_t driverIndex, int32_t& channels, int32_t& sampleRate);

}  // namespace asiohost
