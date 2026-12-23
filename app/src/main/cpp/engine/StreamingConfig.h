#pragma once

#include <cstdint>

namespace trakvion {

// Parâmetros do streaming, centralizados para ajuste. Os mesmos valores estão em
// PlaybackPlanning.kt (estimativa de memória) e devem mudar juntos.
//
// Justificativa (Galaxy Tab A, armazenamento interno via FUSE no Android 11):
//  - O callback consome ~192 frames (~4,4 ms) por vez. Leituras pelo FUSE podem ter picos de
//    dezenas a centenas de ms; uma fila de 2 s por faixa absorve esses picos com folga.
//  - Reabastecer abaixo de 1 s deixa 1 s inteiro para a thread de preparação alcançar.
//  - O pré-preenchimento de 0,5 s define o tempo de resposta ao tocar e após uma busca.
//  - Após um underrun, só retoma com 0,25 s em todas as faixas, para não cair de novo logo.
struct StreamingConfig {
    int32_t ringMs = 2000;
    int32_t refillBelowMs = 1000;
    int32_t prefillMs = 500;
    int32_t resumeAfterUnderrunMs = 250;
    // Frames de saída produzidos por leitura. Um bloco de 4096 frames estéreo 16 bits = 16 KB lidos.
    int32_t chunkFrames = 4096;
    // Pausa da thread de preparação quando todas as filas estão cheias.
    int32_t idleSleepMs = 5;
    // Limita descritores abertos e o custo de CPU da mistura.
    int32_t maxTracks = 32;
    // Estruturas fixas de cada faixa (leitor, fila, fonte) contabilizadas no orçamento.
    int32_t trackOverheadBytes = 1024;
};

}  // namespace trakvion
