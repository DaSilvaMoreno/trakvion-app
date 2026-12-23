#pragma once

#include <array>
#include <atomic>
#include <cstdint>
#include <memory>
#include <vector>

namespace trakvion {

// Sons do metrônomo já na taxa do stream (mono). Montado pela thread de controle e trocado inteiro;
// a thread de áudio só lê. Posições: 0 = click forte (1º tempo), 1 = click fraco, 2 = click baixo
// da subdivisão, 3 + n = voz que conta n + 1 ("um", "dois", … / "one", "two", …).
struct MetronomeBank {
    static constexpr int32_t kAccent = 0;
    static constexpr int32_t kBeat = 1;
    static constexpr int32_t kSub = 2;
    static constexpr int32_t kFirstVoice = 3;
    static constexpr int32_t kMaxVoices = 12;
    static constexpr int32_t kSlots = kFirstVoice + kMaxVoices;

    int32_t sampleRate = 0;
    std::array<std::vector<float>, kSlots> sounds;
};

// Metrônomo da Etapa 4.12 (refeito do zero). Toca um som em cada tempo de uma grade
// (BPM, compasso, origem = 1º tempo), somado à saída:
//  - com a música: a grade segue a posição da música (busca, loop e salto incluídos), então o
//    clique fica no mesmo frame do áudio, sem relógio à parte;
//  - sozinho: um relógio próprio, contado nos frames entregues, começa num 1º tempo.
// Modo Click: som forte no 1º tempo do compasso e fraco nos outros. Modo Contagem: a voz do número
// do tempo no compasso (sem a voz, cai no click). Compasso composto (6/8, 12/8): o tempo é a
// semínima pontuada, dividido em 3 colcheias; no Click elas tocam o click baixo e, na Contagem, cada
// colcheia diz o seu número no compasso (6/8: "1, 2, 3, 4, 5, 6"). Um som novo corta o anterior com
// um fade curto.
//
// Threads: set*/installBank na thread de controle; mixSong/mixFree/resetFree/tail só no render().
// installBank devolve o banco anterior: quem chama só o libera quando nenhum render() o usa mais.
class Metronome {
public:
    enum Mode : int32_t { kClick = 0, kCount = 1 };
    // Fade ao cortar um som pelo seguinte (sem estalo).
    static constexpr int32_t kCutFadeFrames = 96;

    // Grade. bpm <= 0 desliga. originMs é a posição da música do 1º tempo (pode ser > 0: os tempos
    // antes dela seguem a mesma grade para trás). subdivisions: partes de cada tempo (1 ou 3).
    void setGrid(double bpm, int32_t beatsPerBar, double originMs, int32_t subdivisions = 1);
    void setMode(int32_t mode) { mode_.store(mode == kCount ? kCount : kClick, std::memory_order_relaxed); }
    void setGain(float gain) { gain_.store(gain < 0.0f ? 0.0f : (gain > 2.0f ? 2.0f : gain), std::memory_order_relaxed); }
    // Panorama (-1 esquerda, 0 centro, 1 direita), com a mesma lei das faixas: o lado oposto desce.
    void setPan(float pan) { pan_.store(pan < -1.0f ? -1.0f : (pan > 1.0f ? 1.0f : pan), std::memory_order_relaxed); }
    // Modo dividido (Etapa 4.16.3): o metrônomo só no L (a banda), ignorando o pan.
    void setForceLeft(bool left) { forceLeft_.store(left, std::memory_order_relaxed); }
    void setEnabled(bool enabled) { enabled_.store(enabled, std::memory_order_relaxed); }
    bool enabled() const { return enabled_.load(std::memory_order_relaxed); }
    std::unique_ptr<MetronomeBank> installBank(std::unique_ptr<MetronomeBank> bank);

    // Thread de áudio. Soma em `out` (estéreo intercalado) `count` frames da música a partir do
    // frame `firstFrame` (na taxa `rate`).
    void mixSong(int64_t firstFrame, int32_t count, int32_t rate, float* out);
    // Thread de áudio. Relógio próprio: soma `count` frames e avança o relógio.
    void mixFree(int32_t count, int32_t rate, float* out, float extraGain);
    // Thread de áudio. O próximo mixFree começa num 1º tempo.
    void resetFree() { freeFrame_ = 0; }
    // Thread de áudio. Deixa os sons que estão soando terminarem, sem tempo novo (ex.: pausa).
    void tail(int32_t count, float* out, float extraGain);

    // Frame (na taxa `rate`) do tempo `beat` da grade; o tempo 0 é a origem. Arredondado para
    // cima: o som começa no primeiro frame que não é anterior ao tempo.
    int64_t beatFrame(int64_t beat, int32_t rate) const;

private:
    // Som tocando: posição no banco (não ponteiro: o banco pode ser trocado entre blocos).
    struct Voice {
        int32_t slot = -1;  // -1 = parado.
        int32_t position = 0;
        int32_t fade = -1;  // > 0: frames que faltam do fade de corte; -1 sem fade.
    };

    // songOrigin: a grade parte da origem da música; senão, do frame 0 (relógio próprio).
    void mixWithClock(int64_t firstFrame, int32_t count, int32_t rate, float* out, float extraGain, bool songOrigin);
    int64_t gridFrame(int64_t beat, double framesPerBeat, double origin) const;
    // tick: subdivisão `tick` da grade (tempo = tick / subdivisões).
    void trigger(int64_t tick, int32_t subdivisions);
    void renderVoices(float* out, int32_t from, int32_t to, float gain);

    std::atomic<bool> enabled_{false};
    // bpm × 1000 (sem atômico de double, que pode não ser livre de trava no ARMv7).
    std::atomic<int64_t> bpmMilli_{0};
    std::atomic<int32_t> beatsPerBar_{4};
    std::atomic<int32_t> subdivisions_{1};
    // Origem em microssegundos.
    std::atomic<int64_t> originMicros_{0};
    std::atomic<int32_t> mode_{kClick};
    std::atomic<float> gain_{0.8f};
    std::atomic<float> pan_{0.0f};
    std::atomic<bool> forceLeft_{false};
    std::atomic<MetronomeBank*> bank_{nullptr};

    // Só o render().
    std::array<Voice, 2> voices_{};
    int64_t freeFrame_ = 0;
};

// Sons de click gerados no app (Etapa 4.12): 0 Clássico, 1 Madeira, 2 Baqueta, 3 Cowbell.
constexpr int32_t kMetronomeClickKits = 4;
std::vector<float> synthesizeMetronomeClick(int32_t kit, bool accent, int32_t sampleRate);
// Reamostragem linear simples para as vozes (geradas em outra taxa).
std::vector<float> resampleLinear(const std::vector<float>& input, int32_t fromRate, int32_t toRate);

}  // namespace trakvion
