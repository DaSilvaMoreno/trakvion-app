// Versão Windows de engine/FdSource.cpp: o descritor é um descritor da CRT (aberto por
// DesktopNative.openFile) e a leitura posicional usa ReadFile com deslocamento, como o pread().

#include "engine/FdSource.h"

#include <io.h>
#include <windows.h>

#include <algorithm>
#include <atomic>
#include <memory>

namespace trakvion {

namespace {
int64_t readAtHandle(HANDLE handle, int64_t offset, uint8_t* buffer, int64_t length) {
    int64_t total = 0;
    while (total < length) {
        OVERLAPPED position{};
        const uint64_t at = static_cast<uint64_t>(offset + total);
        position.Offset = static_cast<DWORD>(at & 0xFFFFFFFFu);
        position.OffsetHigh = static_cast<DWORD>(at >> 32);
        const DWORD chunk = static_cast<DWORD>(std::min<int64_t>(length - total, 1 << 30));
        DWORD got = 0;
        if (!ReadFile(handle, buffer + total, chunk, &got, &position)) {
            if (GetLastError() == ERROR_HANDLE_EOF) break;
            return total > 0 ? total : -1;
        }
        if (got == 0) break;
        total += got;
    }
    return total;
}
}  // namespace

int32_t openFdSource(int borrowedFd, int64_t probeOffset, FdSource& out) {
    if (borrowedFd < 0) return kLoadInvalid;
    const int fd = _dup(borrowedFd);
    if (fd < 0) return kLoadReadError;
    const HANDLE handle = reinterpret_cast<HANDLE>(_get_osfhandle(fd));
    if (handle == INVALID_HANDLE_VALUE || GetFileType(handle) != FILE_TYPE_DISK) {
        _close(fd);
        return kLoadNotSeekable;
    }
    uint8_t probe = 0;
    if (readAtHandle(handle, probeOffset, &probe, 1) < 0) {
        _close(fd);
        return kLoadReadError;
    }

    auto closed = std::make_shared<std::atomic<bool>>(false);
    out.readAt = [handle](int64_t offset, uint8_t* buffer, int64_t length) -> int64_t {
        return readAtHandle(handle, offset, buffer, length);
    };
    out.close = [fd, closed] {
        if (!closed->exchange(true)) _close(fd);
    };
    return kLoadOk;
}

}  // namespace trakvion
