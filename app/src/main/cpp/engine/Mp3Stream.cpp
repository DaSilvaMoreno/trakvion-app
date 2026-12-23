#include "engine/Mp3Stream.h"

#include <algorithm>
#include <cstring>
#include <new>
#include <vector>

#define MINIMP3_IMPLEMENTATION
#define MINIMP3_NO_STDIO
#include "third_party/minimp3/minimp3_ex.h"

namespace trakvion {

namespace {
// Bloco decodificado de cada vez (8 quadros de MP3) e cauda guardada do bloco anterior: o conversor
// de taxa relê no máximo uns poucos quadros para trás em cada bloco.
constexpr size_t kBlockSamples = MINIMP3_MAX_SAMPLES_PER_FRAME * 8;
constexpr size_t kKeepSamples = 4096;
}  // namespace

struct Mp3Stream::Impl {
    ReadAtFn file;
    int64_t fileSize = 0;
    int64_t filePos = 0;
    mp3dec_io_t io{};
    mp3dec_ex_t dec{};
    bool opened = false;
    std::vector<mp3d_sample_t> block;
    // Amostras já decodificadas, contíguas e terminando em decodePos.
    std::vector<mp3d_sample_t> history;
    int64_t historyStart = 0;
    int64_t decodePos = 0;

    ~Impl() {
        if (opened) mp3dec_ex_close(&dec);
    }

    static size_t read(void* buffer, size_t size, void* user) {
        auto* self = static_cast<Impl*>(user);
        const int64_t want = std::min<int64_t>(static_cast<int64_t>(size), self->fileSize - self->filePos);
        int64_t total = 0;
        while (total < want) {
            const int64_t got = self->file(self->filePos + total, static_cast<uint8_t*>(buffer) + total, want - total);
            if (got <= 0) break;
            total += got;
        }
        self->filePos += total;
        return static_cast<size_t>(total);
    }

    static int seek(uint64_t position, void* user) {
        auto* self = static_cast<Impl*>(user);
        if (position > static_cast<uint64_t>(self->fileSize)) return -1;
        self->filePos = static_cast<int64_t>(position);
        return 0;
    }
};

Mp3Stream::Mp3Stream(std::unique_ptr<Impl> impl) : impl_(std::move(impl)) {}

Mp3Stream::~Mp3Stream() = default;

int32_t Mp3Stream::open(ReadAtFn fileReadAt, int64_t fileSize, std::shared_ptr<Mp3Stream>& out) {
    if (fileSize <= 0) return kLoadInvalid;
    std::unique_ptr<Impl> impl(new (std::nothrow) Impl());
    if (!impl) return kLoadOutOfMemory;
    impl->file = std::move(fileReadAt);
    impl->fileSize = fileSize;
    // O decodificador guarda ponteiros para io e para o próprio Impl: ele não muda de lugar depois daqui.
    impl->io.read = &Impl::read;
    impl->io.read_data = impl.get();
    impl->io.seek = &Impl::seek;
    impl->io.seek_data = impl.get();
    const int result = mp3dec_ex_open_cb(&impl->dec, &impl->io, MP3D_SEEK_TO_SAMPLE);
    if (result != 0) {
        return result == MP3D_E_MEMORY ? kLoadOutOfMemory : result == MP3D_E_IOERROR ? kLoadReadError : kLoadUnsupported;
    }
    impl->opened = true;
    const int channels = impl->dec.info.channels;
    if (channels < 1 || channels > 2 || impl->dec.info.hz <= 0 || impl->dec.samples < static_cast<uint64_t>(channels)) {
        return kLoadUnsupported;
    }
    try {
        impl->block.resize(kBlockSamples);
        impl->history.reserve(kKeepSamples + kBlockSamples);
    } catch (const std::bad_alloc&) {
        return kLoadOutOfMemory;
    }
    out.reset(new (std::nothrow) Mp3Stream(std::move(impl)));
    return out ? kLoadOk : kLoadOutOfMemory;
}

int32_t Mp3Stream::channels() const { return impl_->dec.info.channels; }

int32_t Mp3Stream::sampleRate() const { return impl_->dec.info.hz; }

int64_t Mp3Stream::frames() const {
    return static_cast<int64_t>(impl_->dec.samples / static_cast<uint64_t>(impl_->dec.info.channels));
}

int64_t Mp3Stream::readPcm(int64_t offset, uint8_t* buffer, int64_t length) {
    Impl& s = *impl_;
    const int64_t total = static_cast<int64_t>(s.dec.samples);
    const int64_t bytesPerSample = static_cast<int64_t>(sizeof(mp3d_sample_t));
    int64_t sample = offset / bytesPerSample;
    const int64_t want = length / bytesPerSample;
    int64_t done = 0;
    while (done < want && sample < total) {
        const int64_t historyEnd = s.historyStart + static_cast<int64_t>(s.history.size());
        if (sample >= s.historyStart && sample < historyEnd) {
            const int64_t n = std::min(want - done, historyEnd - sample);
            std::memcpy(buffer + done * bytesPerSample, s.history.data() + (sample - s.historyStart),
                        static_cast<size_t>(n * bytesPerSample));
            done += n;
            sample += n;
            continue;
        }
        if (sample != s.decodePos) {
            // Fora do que já foi decodificado: busca exata (o índice dos quadros acha o ponto).
            if (mp3dec_ex_seek(&s.dec, static_cast<uint64_t>(sample)) != 0) return kLoadReadError;
            s.decodePos = sample;
            s.history.clear();
            s.historyStart = sample;
        }
        const size_t got = mp3dec_ex_read(&s.dec, s.block.data(), s.block.size());
        if (got == 0) {
            if (s.dec.last_error != 0 && done == 0) return kLoadReadError;
            // Fim do arquivo antes da duração prevista: o que falta é silêncio (o leitor não para no meio).
            const int64_t rest = std::min(want - done, total - sample);
            std::memset(buffer + done * bytesPerSample, 0, static_cast<size_t>(rest * bytesPerSample));
            done += rest;
            break;
        }
        if (s.history.size() > kKeepSamples) {
            const size_t drop = s.history.size() - kKeepSamples;
            s.history.erase(s.history.begin(), s.history.begin() + static_cast<std::ptrdiff_t>(drop));
            s.historyStart += static_cast<int64_t>(drop);
        }
        s.history.insert(s.history.end(), s.block.begin(), s.block.begin() + static_cast<std::ptrdiff_t>(got));
        s.decodePos += static_cast<int64_t>(got);
    }
    return done * bytesPerSample;
}

}  // namespace trakvion
