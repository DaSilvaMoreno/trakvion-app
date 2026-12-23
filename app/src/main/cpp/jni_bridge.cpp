// Ponte JNI para com.matheus.trakvion.playback.NativeBridge.

#include <jni.h>

#include <algorithm>
#include <cstdint>
#include <cstring>
#include <memory>
#include <new>

#include "AudioEngine.h"
#include "engine/FdSource.h"
#include "engine/Mp3Stream.h"
#include "engine/PeakExtractor.h"
#include "engine/StreamingSession.h"

using namespace trakvion;

namespace {

AudioEngine* engine(jlong handle) { return reinterpret_cast<AudioEngine*>(handle); }
// Sessão em montagem: as faixas são registradas (sem decodificar) antes de entrar no motor.
StreamingSession* staged(jlong handle) { return reinterpret_cast<StreamingSession*>(handle); }

// Extração de picos em andamento: dona da cópia do descritor.
struct PeakJob {
    FdSource source;
    std::unique_ptr<PeakExtractor> extractor;
    ~PeakJob() {
        extractor.reset();
        if (source.close) source.close();
    }
};
PeakJob* peakJob(jlong handle) { return reinterpret_cast<PeakJob*>(handle); }

// Faixa em outro formato tocada sem cópia WAV: o Kotlin decodifica para PCM de 16 bits aqui dentro
// e a sessão lê da memória como leria do arquivo.
struct PcmBuffer {
    std::unique_ptr<uint8_t[]> data;
    int64_t size = 0;
};
PcmBuffer* pcmBuffer(jlong handle) { return reinterpret_cast<PcmBuffer*>(handle); }

// MP3 tocado direto (streaming): dono da cópia do descritor até ir para a sessão ou fechar.
struct Mp3Handle {
    FdSource source;
    std::shared_ptr<Mp3Stream> stream;
    ~Mp3Handle() {
        stream.reset();
        if (source.close) source.close();
    }
};
Mp3Handle* mp3Handle(jlong handle) { return reinterpret_cast<Mp3Handle*>(handle); }

// Abre o MP3 do descritor (o índice dos quadros é montado aqui). Handle ou código de erro (≤ 0).
jlong openMp3(jint fd, jlong fileSize, std::unique_ptr<Mp3Handle>& out) {
    FdSource source;
    const int32_t opened = openFdSource(fd, 0, source);
    if (opened != kLoadOk) return opened;
    std::shared_ptr<Mp3Stream> stream;
    const int32_t status = Mp3Stream::open(source.readAt, fileSize, stream);
    if (status != kLoadOk) {
        source.close();
        return status;
    }
    out.reset(new (std::nothrow) Mp3Handle{source, stream});
    if (!out) {
        stream.reset();
        source.close();
        return kLoadOutOfMemory;
    }
    return kLoadOk;
}

// O PCM de 16 bits que o MP3 vira, no formato que a sessão e o extrator de picos leem.
PcmSourceFormat mp3Format(const Mp3Stream& stream) {
    return PcmSourceFormat{0, stream.frames() * stream.channels() * 2, PcmEncoding::S16, stream.channels(),
                           stream.sampleRate()};
}

ReadAtFn mp3ReadAt(std::shared_ptr<Mp3Stream> stream) {
    return [stream](int64_t offset, uint8_t* buffer, int64_t length) { return stream->readPcm(offset, buffer, length); };
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeCreate(JNIEnv*, jclass) {
    return reinterpret_cast<jlong>(new (std::nothrow) AudioEngine());
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeDestroy(JNIEnv*, jclass, jlong handle) {
    delete engine(handle);
}

JNIEXPORT jlong JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeStagingCreate(JNIEnv*, jclass, jint sampleRate,
                                                                    jlong budgetBytes) {
    return reinterpret_cast<jlong>(new (std::nothrow) StreamingSession(sampleRate, budgetBytes));
}

// Registra uma faixa a partir de um descritor aberto pelo ContentResolver. O motor duplica o
// descritor e passa a ser dono da cópia; o Kotlin continua dono do original e pode fechá-lo.
JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeStagingAddTrack(
        JNIEnv*, jclass, jlong handle, jint fd, jlong dataOffset, jlong dataBytes, jint encoding,
        jint channels, jint sampleRate) {
    StreamingSession* session = staged(handle);
    if (session == nullptr || !isValidEncoding(encoding)) return kLoadInvalid;

    FdSource source;
    const int32_t opened = openFdSource(fd, dataOffset, source);
    if (opened != kLoadOk) return opened;

    const PcmSourceFormat format{dataOffset, dataBytes, static_cast<PcmEncoding>(encoding), channels, sampleRate};
    const int32_t status = session->addTrack(source.readAt, format, source.close);
    if (status != kLoadOk) source.close();  // Recusada: a cópia do descritor continua sendo nossa.
    return status;
}

JNIEXPORT jlong JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativePcmBufferCreate(JNIEnv*, jclass, jlong bytes) {
    if (bytes <= 0 || static_cast<uint64_t>(bytes) > SIZE_MAX) return 0;
    auto buffer = std::unique_ptr<PcmBuffer>(new (std::nothrow) PcmBuffer());
    if (!buffer) return 0;
    buffer->data.reset(new (std::nothrow) uint8_t[static_cast<size_t>(bytes)]);
    if (!buffer->data) return 0;
    buffer->size = bytes;
    return reinterpret_cast<jlong>(buffer.release());
}

// Copia `count` amostras de 16 bits a partir do byte `offset`. Falso se não couber.
JNIEXPORT jboolean JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativePcmBufferWrite(JNIEnv* env, jclass, jlong handle, jlong offset,
                                                                     jshortArray samples, jint count) {
    PcmBuffer* buffer = pcmBuffer(handle);
    const int64_t bytes = static_cast<int64_t>(count) * 2;
    if (buffer == nullptr || offset < 0 || count < 0 || offset + bytes > buffer->size) return JNI_FALSE;
    env->GetShortArrayRegion(samples, 0, count, reinterpret_cast<jshort*>(buffer->data.get() + offset));
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativePcmBufferDestroy(JNIEnv*, jclass, jlong handle) {
    delete pcmBuffer(handle);
}

// Registra uma faixa já decodificada na memória. A sessão SEMPRE assume o buffer (também quando
// recusa a faixa, caso em que ele é liberado aqui).
JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeStagingAddMemoryTrack(
        JNIEnv*, jclass, jlong handle, jlong bufferHandle, jlong dataBytes, jint channels, jint sampleRate) {
    std::shared_ptr<PcmBuffer> buffer(pcmBuffer(bufferHandle));
    StreamingSession* session = staged(handle);
    if (session == nullptr || !buffer || dataBytes <= 0 || dataBytes > buffer->size) return kLoadInvalid;

    const uint8_t* data = buffer->data.get();
    const int64_t size = dataBytes;
    ReadAtFn readAt = [buffer, data, size](int64_t offset, uint8_t* out, int64_t length) -> int64_t {
        if (offset < 0 || offset >= size) return 0;
        const int64_t got = std::min(length, size - offset);
        std::memcpy(out, data + offset, static_cast<size_t>(got));
        return got;
    };
    const PcmSourceFormat format{0, dataBytes, PcmEncoding::S16, channels, sampleRate};
    // O buffer vive enquanto o leitor da faixa existir (cópia do shared_ptr no readAt).
    return session->addTrack(std::move(readAt), format, nullptr);
}

JNIEXPORT jlong JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeMp3Open(JNIEnv*, jclass, jint fd, jlong fileSize) {
    std::unique_ptr<Mp3Handle> handle;
    const jlong status = openMp3(fd, fileSize, handle);
    return status == kLoadOk ? reinterpret_cast<jlong>(handle.release()) : status;
}

// out: taxa, canais e quadros.
JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeMp3Info(JNIEnv* env, jclass, jlong handle, jlongArray out) {
    const Mp3Stream& stream = *mp3Handle(handle)->stream;
    const jlong values[3] = {stream.sampleRate(), stream.channels(), stream.frames()};
    env->SetLongArrayRegion(out, 0, 3, values);
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeMp3Close(JNIEnv*, jclass, jlong handle) {
    delete mp3Handle(handle);
}

// Registra um MP3 aberto por nativeMp3Open para streaming. A sessão SEMPRE assume o handle.
JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeStagingAddMp3Track(JNIEnv*, jclass, jlong handle, jlong mp3) {
    std::unique_ptr<Mp3Handle> owned(mp3Handle(mp3));
    StreamingSession* session = staged(handle);
    if (session == nullptr || !owned) return kLoadInvalid;
    // A sessão fecha o descritor (onClose); o stream vive com o leitor da faixa.
    auto close = owned->source.close;
    owned->source.close = nullptr;
    const int32_t status = session->addTrack(mp3ReadAt(owned->stream), mp3Format(*owned->stream), close);
    if (status != kLoadOk) {
        owned.reset();
        close();
    }
    return status;
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeStagingDestroy(JNIEnv*, jclass, jlong handle) {
    delete staged(handle);
}

// Entrega a sessão montada ao motor, que inicia a preparação. A sessão montada é sempre consumida.
JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeCommit(JNIEnv*, jclass, jlong engineHandle,
                                                             jlong stagedHandle) {
    std::unique_ptr<StreamingSession> session(staged(stagedHandle));
    if (engine(engineHandle) == nullptr || !session) return kEngineNoSession;
    return engine(engineHandle)->commitSession(std::move(session));
}

// ---- Crossfade (Etapa 4.4) ----

// Entrega a próxima música montada (na taxa da atual) ao motor, armada para entrar em `startFrame`
// da atual com `lengthFrames` de transição. A sessão montada é sempre consumida.
JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativePrepareNext(JNIEnv*, jclass, jlong engineHandle,
                                                                  jlong stagedHandle, jlong startFrame,
                                                                  jlong lengthFrames) {
    std::unique_ptr<StreamingSession> session(staged(stagedHandle));
    if (engine(engineHandle) == nullptr || !session) return kEngineNoSession;
    return engine(engineHandle)->prepareNext(std::move(session), startFrame, lengthFrames);
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeSetSplitMode(JNIEnv*, jclass, jlong handle, jboolean on) {
    engine(handle)->setSplitMode(on == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeSetTrackSplitLeft(JNIEnv*, jclass, jlong handle, jint index,
                                                                        jboolean left) {
    engine(handle)->setTrackSplitLeft(index, left == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeSetNextTrackSplitLeft(JNIEnv*, jclass, jlong handle, jint index,
                                                                            jboolean left) {
    engine(handle)->setNextTrackSplitLeft(index, left == JNI_TRUE);
}

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeSetOutputDevice(JNIEnv*, jclass, jlong handle, jint deviceId) {
    return engine(handle)->setOutputDevice(deviceId);
}

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeOutputDeviceId(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->outputDeviceId();
}

JNIEXPORT jintArray JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeProbeOutput(JNIEnv* env, jclass, jint deviceId, jint channels) {
    int32_t openedChannels = 0;
    int32_t openedRate = 0;
    const int32_t status = AudioEngine::probeOutput(deviceId, channels, openedChannels, openedRate);
    const jint values[3] = {status, openedChannels, openedRate};
    jintArray result = env->NewIntArray(3);
    if (result != nullptr) env->SetIntArrayRegion(result, 0, 3, values);
    return result;
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeSetTranspose(JNIEnv*, jclass, jlong handle, jint semitones) {
    engine(handle)->setTranspose(semitones);
}

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeSetNextTranspose(JNIEnv*, jclass, jlong handle, jint semitones) {
    return engine(handle)->setNextTranspose(semitones);
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeSetTrackTransposeFixed(JNIEnv*, jclass, jlong handle, jint index,
                                                                             jboolean fixed) {
    engine(handle)->setTrackTransposeFixed(index, fixed == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeSetNextTrackTransposeFixed(JNIEnv*, jclass, jlong handle,
                                                                                 jint index, jboolean fixed) {
    engine(handle)->setNextTrackTransposeFixed(index, fixed == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeSetMetronomePan(JNIEnv*, jclass, jlong handle, jfloat pan) {
    engine(handle)->setMetronomePan(pan);
}

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeSetTrim(JNIEnv*, jclass, jlong handle, jlong startFrame,
                                                              jlong endFrame, jlong fadeInFrames, jlong fadeOutFrames) {
    return engine(handle)->setTrim(startFrame, endFrame, fadeInFrames, fadeOutFrames);
}

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeSetNextTrim(JNIEnv*, jclass, jlong handle, jlong startFrame,
                                                                  jlong endFrame, jlong fadeInFrames, jlong fadeOutFrames) {
    return engine(handle)->setNextTrim(startFrame, endFrame, fadeInFrames, fadeOutFrames);
}

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeNextStatus(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->nextStatus();
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeCancelNext(JNIEnv*, jclass, jlong handle) {
    engine(handle)->cancelNext();
}

JNIEXPORT jboolean JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeRetireOutgoing(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->retireOutgoing() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeTransitionState(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->transitionState();
}

JNIEXPORT jlong JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeTransitionRemainingFrames(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->transitionRemainingFrames();
}

JNIEXPORT jboolean JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeConsumeTransitionStarted(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->consumeTransitionStarted() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeSetNextTrackGain(JNIEnv*, jclass, jlong handle, jint index,
                                                                       jfloat gain) {
    engine(handle)->setNextTrackGain(index, gain);
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeSetNextTrackPan(JNIEnv*, jclass, jlong handle, jint index,
                                                                      jfloat pan) {
    engine(handle)->setNextTrackPan(index, pan);
}

// ---- Loop de seção (Etapa 4.6) ----

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeSetLoop(JNIEnv*, jclass, jlong handle, jlong startFrame,
                                                              jlong endFrame) {
    return engine(handle)->setLoop(startFrame, endFrame);
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeClearLoop(JNIEnv*, jclass, jlong handle) {
    engine(handle)->clearLoop();
}

JNIEXPORT jboolean JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeLoopEnabled(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->loopEnabled() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeLoopExiting(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->loopExiting() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeLoopWraps(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->loopWraps();
}

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeArmJump(JNIEnv*, jclass, jlong handle, jlong fromFrame, jlong toFrame) {
    return engine(handle)->armJump(fromFrame, toFrame);
}

JNIEXPORT jboolean JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeJumpPending(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->jumpPending() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeReadMeters(JNIEnv* env, jclass, jlong handle, jfloatArray out) {
    const jsize capacity = env->GetArrayLength(out);
    if (capacity <= 0) return 0;
    jfloat* levels = env->GetFloatArrayElements(out, nullptr);
    if (levels == nullptr) return 0;
    const int32_t count = engine(handle)->readMeters(levels, capacity);
    env->ReleaseFloatArrayElements(out, levels, 0);
    return count;
}

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativePlay(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->play();
}

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativePause(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->pause();
}

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeStop(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->stop();
}

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeSeek(JNIEnv*, jclass, jlong handle, jlong frame) {
    return engine(handle)->seek(frame);
}

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeAwaitReady(JNIEnv*, jclass, jlong handle, jint timeoutMs) {
    return engine(handle)->awaitReady(timeoutMs);
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeUnload(JNIEnv*, jclass, jlong handle) {
    engine(handle)->unload();
}

JNIEXPORT jlong JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativePositionFrames(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->positionFrames();
}

JNIEXPORT jlong JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativePresentedPositionFrames(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->presentedPositionFrames();
}

JNIEXPORT jfloat JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeOutputLatencyMs(JNIEnv*, jclass, jlong handle) {
    return static_cast<jfloat>(engine(handle)->outputLatencyMs());
}

JNIEXPORT jboolean JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeLatencyFromTimestamp(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->latencyFromTimestamp() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeTotalFrames(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->totalFrames();
}

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeSampleRate(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->sampleRate();
}

JNIEXPORT jboolean JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeConsumeFinished(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->consumeFinished() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeFadeOut(JNIEnv*, jclass, jlong handle, jint ms) {
    return engine(handle)->fadeOut(ms);
}

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeFadeRemainingMs(JNIEnv*, jclass, jlong handle) {
    AudioEngine* e = engine(handle);
    const int64_t frames = e->fadeRemainingFrames();
    const int32_t rate = e->sampleRate();
    if (frames < 0 || rate <= 0) return -1;
    return static_cast<jint>(frames * 1000 / rate);
}

JNIEXPORT jboolean JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeConsumeFadeCompleted(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->consumeFadeCompleted() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeConsumeStreamError(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->consumeStreamError();
}

JNIEXPORT jboolean JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeIsBuffering(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->isBuffering() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeUnderrunCount(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->underrunCount();
}

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeReadError(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->streamReadError();
}

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeReadErrorTrack(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->streamReadErrorTrack();
}

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeXRunCount(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->xRunCount();
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeSetFadeDurationMs(JNIEnv*, jclass, jlong handle, jint ms) {
    engine(handle)->setFadeDurationMs(ms);
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeSetTrackGain(JNIEnv*, jclass, jlong handle, jint index, jfloat gain) {
    engine(handle)->setTrackGain(index, gain);
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeSetTrackPan(JNIEnv*, jclass, jlong handle, jint index, jfloat pan) {
    engine(handle)->setTrackPan(index, pan);
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeSetMasterGain(JNIEnv*, jclass, jlong handle, jfloat gain) {
    engine(handle)->setMasterGain(gain);
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeSetMetronome(JNIEnv*, jclass, jlong handle, jboolean enabled,
                                                                   jdouble bpm, jint beatsPerBar, jint subdivisions,
                                                                   jdouble originMs, jint mode, jfloat gain) {
    engine(handle)->setMetronome(enabled == JNI_TRUE, bpm, beatsPerBar, subdivisions, originMs, mode, gain);
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeSetVolumeFade(JNIEnv*, jclass, jlong handle, jfloat level, jint ms) {
    engine(handle)->setVolumeFade(level, ms);
}

JNIEXPORT jfloat JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeVolumeFadeLevel(JNIEnv*, jclass, jlong handle) {
    return engine(handle)->volumeFadeLevel();
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeSetMetronomeClickKit(JNIEnv*, jclass, jlong handle, jint kit) {
    engine(handle)->setMetronomeClickKit(kit);
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeSetMetronomeVoice(JNIEnv* env, jclass, jlong handle, jint number,
                                                                        jfloatArray samples, jint rate) {
    std::vector<float> copy;
    if (samples != nullptr) {
        const jsize count = env->GetArrayLength(samples);
        copy.resize(static_cast<size_t>(count));
        if (count > 0) env->GetFloatArrayRegion(samples, 0, count, copy.data());
    }
    engine(handle)->setMetronomeVoice(number, std::move(copy), rate);
}

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativeSetMetronomeFreeRunning(JNIEnv*, jclass, jlong handle, jboolean on) {
    return engine(handle)->setMetronomeFreeRunning(on == JNI_TRUE);
}

// ---- Forma de onda (fora do motor de reprodução) ----

// Abre a extração de picos de uma faixa WAV. Retorna o handle (> 0) ou um código de erro (≤ 0).
JNIEXPORT jlong JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativePeaksOpen(
        JNIEnv*, jclass, jint fd, jlong dataOffset, jlong dataBytes, jint encoding, jint channels, jint sampleRate) {
    if (!isValidEncoding(encoding)) return kLoadUnsupported;
    FdSource source;
    const int32_t opened = openFdSource(fd, dataOffset, source);
    if (opened != kLoadOk) return opened;
    const PcmSourceFormat format{dataOffset, dataBytes, static_cast<PcmEncoding>(encoding), channels, sampleRate};
    auto* job = new (std::nothrow) PeakJob{source, nullptr};
    if (job == nullptr) {
        source.close();
        return kLoadOutOfMemory;
    }
    const int32_t status = PeakExtractor::create(source.readAt, format, job->extractor);
    if (status != kLoadOk) {
        delete job;  // Fecha a cópia do descritor.
        return status;
    }
    return reinterpret_cast<jlong>(job);
}

// Picos de um MP3 (faixa tocada direto), com o mesmo decodificador da reprodução.
JNIEXPORT jlong JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativePeaksOpenMp3(JNIEnv*, jclass, jint fd, jlong fileSize) {
    std::unique_ptr<Mp3Handle> mp3;
    const jlong opened = openMp3(fd, fileSize, mp3);
    if (opened != kLoadOk) return opened;
    auto* job = new (std::nothrow) PeakJob{mp3->source, nullptr};
    if (job == nullptr) return kLoadOutOfMemory;  // mp3 fecha o descritor.
    mp3->source.close = nullptr;  // Agora é do job.
    const int32_t status = PeakExtractor::create(mp3ReadAt(mp3->stream), mp3Format(*mp3->stream), job->extractor);
    if (status != kLoadOk) {
        delete job;
        return status;
    }
    return reinterpret_cast<jlong>(job);
}

JNIEXPORT jint JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativePeaksStep(JNIEnv*, jclass, jlong handle, jint maxBuckets) {
    return peakJob(handle)->extractor->step(maxBuckets);
}

JNIEXPORT jlong JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativePeaksDone(JNIEnv*, jclass, jlong handle) {
    return peakJob(handle)->extractor->bucketsDone();
}

JNIEXPORT jlong JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativePeaksTotal(JNIEnv*, jclass, jlong handle) {
    return peakJob(handle)->extractor->bucketCount();
}

JNIEXPORT jbyteArray JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativePeaksResult(JNIEnv* env, jclass, jlong handle) {
    const std::vector<uint8_t>& peaks = peakJob(handle)->extractor->peaks();
    jbyteArray array = env->NewByteArray(static_cast<jsize>(peaks.size()));
    if (array != nullptr && !peaks.empty()) {
        env->SetByteArrayRegion(array, 0, static_cast<jsize>(peaks.size()), reinterpret_cast<const jbyte*>(peaks.data()));
    }
    return array;
}

JNIEXPORT void JNICALL
Java_com_matheus_trakvion_playback_NativeBridge_nativePeaksClose(JNIEnv*, jclass, jlong handle) {
    delete peakJob(handle);
}

}  // extern "C"
