#include "engine/FdSource.h"

#include <sys/stat.h>
#include <unistd.h>

#include <atomic>
#include <cerrno>
#include <memory>

namespace trakvion {

int32_t openFdSource(int borrowedFd, int64_t probeOffset, FdSource& out) {
    if (borrowedFd < 0) return kLoadInvalid;
    const int fd = dup(borrowedFd);
    if (fd < 0) return kLoadReadError;

    struct stat info {};
    if (fstat(fd, &info) != 0) {
        ::close(fd);
        return kLoadReadError;
    }
    if (!S_ISREG(info.st_mode)) {
        ::close(fd);
        return kLoadNotSeekable;
    }
    uint8_t probe = 0;
    if (pread64(fd, &probe, 1, probeOffset) < 0) {
        const int error = errno;
        ::close(fd);
        return error == ESPIPE ? kLoadNotSeekable : kLoadReadError;
    }

    auto closed = std::make_shared<std::atomic<bool>>(false);
    out.readAt = [fd](int64_t offset, uint8_t* buffer, int64_t length) -> int64_t {
        ssize_t got;
        do {
            got = pread64(fd, buffer, static_cast<size_t>(length), offset);
        } while (got < 0 && errno == EINTR);
        return got;
    };
    out.close = [fd, closed] {
        if (!closed->exchange(true)) ::close(fd);
    };
    return kLoadOk;
}

}  // namespace trakvion
