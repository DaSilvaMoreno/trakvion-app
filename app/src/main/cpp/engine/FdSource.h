#pragma once

#include <cstdint>
#include <functional>

#include "engine/TrackLoader.h"

namespace trakvion {

// Fonte de leitura posicional a partir de um descritor de arquivo.
struct FdSource {
    ReadAtFn readAt;
    // Fecha o descritor duplicado. Pode ser chamado mais de uma vez.
    std::function<void()> close;
};

// Duplica `borrowedFd` (quem chamou continua dono do original e pode fechá-lo) e verifica que a
// fonte permite leitura por posição: precisa ser um arquivo regular e aceitar pread() em
// `probeOffset`. Pipes e sockets entregues por alguns provedores (ex.: nuvem) são recusados com
// kLoadNotSeekable em vez de copiados para a memória.
int32_t openFdSource(int borrowedFd, int64_t probeOffset, FdSource& out);

}  // namespace trakvion
