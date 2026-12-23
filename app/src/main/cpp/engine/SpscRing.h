#pragma once

#include <algorithm>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <memory>
#include <new>

namespace trakvion {

// Fila circular de floats com exatamente UM produtor e UM consumidor (SPSC).
//
// Garantias de concorrência:
//  - O produtor só escreve no espaço livre e publica o novo índice de escrita com `release`.
//    O consumidor lê esse índice com `acquire`, então enxerga os floats já gravados.
//  - O consumidor só lê o que está disponível e publica o índice de leitura com `release`.
//    O produtor lê esse índice com `acquire` antes de reutilizar o espaço.
//  - Não há locks nem alocação em write/peek/consume: seguro no callback de áudio.
//  - Os índices crescem sem voltar a zero (64 bits): nunca há ambiguidade entre cheio e vazio.
//  - reset() e allocate() exigem os DOIS lados parados; quem garante isso é o protocolo de busca
//    de StreamingSession/MixerCore.
class SpscRing {
public:
    // Fora do caminho de tempo real. Retorna falso se faltar memória.
    bool allocate(size_t capacity) {
        try {
            data_.reset(new float[capacity]);
        } catch (const std::bad_alloc&) {
            return false;
        }
        capacity_ = capacity;
        reset();
        return true;
    }

    size_t capacity() const { return capacity_; }
    size_t bytes() const { return capacity_ * sizeof(float); }

    // Produtor: espaço livre.
    size_t writable() const {
        return capacity_ - static_cast<size_t>(write_.load(std::memory_order_relaxed) -
                                               read_.load(std::memory_order_acquire));
    }

    // Produtor: grava até `count` floats; retorna quantos couberam.
    size_t write(const float* src, size_t count) {
        const uint64_t w = write_.load(std::memory_order_relaxed);
        const uint64_t r = read_.load(std::memory_order_acquire);
        const size_t n = std::min(count, capacity_ - static_cast<size_t>(w - r));
        const size_t start = static_cast<size_t>(w % capacity_);
        const size_t first = std::min(n, capacity_ - start);
        std::memcpy(data_.get() + start, src, first * sizeof(float));
        std::memcpy(data_.get(), src + first, (n - first) * sizeof(float));
        write_.store(w + n, std::memory_order_release);
        return n;
    }

    // Consumidor: floats disponíveis.
    size_t readable() const {
        return static_cast<size_t>(write_.load(std::memory_order_acquire) - read_.load(std::memory_order_relaxed));
    }

    // Consumidor: acesso aos próximos `count` floats (count <= readable()) em até dois trechos.
    void peek(size_t count, const float*& a, size_t& countA, const float*& b, size_t& countB) const {
        const size_t start = static_cast<size_t>(read_.load(std::memory_order_relaxed) % capacity_);
        countA = std::min(count, capacity_ - start);
        a = data_.get() + start;
        b = data_.get();
        countB = count - countA;
    }

    // Consumidor: libera `count` floats já usados.
    void consume(size_t count) {
        read_.store(read_.load(std::memory_order_relaxed) + count, std::memory_order_release);
    }

    // Esvazia a fila. Só com produtor e consumidor parados.
    void reset() {
        write_.store(0);
        read_.store(0);
    }

private:
    std::unique_ptr<float[]> data_;
    size_t capacity_ = 0;
    alignas(64) std::atomic<uint64_t> write_{0};
    alignas(64) std::atomic<uint64_t> read_{0};
};

// O Galaxy Tab A é ARMv7 (32 bits): os índices de 64 bits precisam ser atômicos sem lock.
static_assert(std::atomic<uint64_t>::is_always_lock_free, "índices de 64 bits precisam ser lock-free");
static_assert(std::atomic<int64_t>::is_always_lock_free, "relógio de 64 bits precisa ser lock-free");

}  // namespace trakvion
