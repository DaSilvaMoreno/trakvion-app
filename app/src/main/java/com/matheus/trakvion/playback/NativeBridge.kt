package com.matheus.trakvion.playback

/** Códigos de retorno do motor nativo (engine/TrackLoader.h e AudioEngine.h). */
object NativeStatus {
    const val OK = 0
    const val READ_ERROR = -1
    const val UNSUPPORTED = -2
    const val OUT_OF_MEMORY = -3
    const val INVALID = -4
    /** Tamanho calculado estoura a aritmética ou não cabe num buffer deste processo. */
    const val TOO_LARGE = -5
    /** A faixa ultrapassa o orçamento de memória restante da sessão. */
    const val OVER_BUDGET = -6
    /** O provedor entregou uma fonte sem leitura por posição (ex.: pipe de arquivo na nuvem). */
    const val NOT_SEEKABLE = -7
    /** A sessão passou do número máximo de faixas simultâneas. */
    const val TOO_MANY_TRACKS = -8
    const val NO_SESSION = -10
    const val OPEN_FAILED = -11
    const val FORMAT_MISMATCH = -12
    const val START_FAILED = -13
    /** Pedido que exige reprodução em andamento (ex.: fade de performance com o som parado). */
    const val NOT_PLAYING = -14
    /** Pedido recusado porque uma transição entre músicas está em andamento. */
    const val BUSY = -15
    /** Trecho de loop fora da música ou mais curto que o mínimo (1 s). */
    const val INVALID_RANGE = -16
    /** Os dados da posição atual não ficaram prontos no tempo pedido. */
    const val TIMEOUT = -20
}

/** Funções JNI de libtrakvion.so (src/main/cpp/jni_bridge.cpp). */
internal object NativeBridge {
    init {
        System.loadLibrary("trakvion")
    }

    @JvmStatic external fun nativeCreate(): Long
    @JvmStatic external fun nativeDestroy(engine: Long)

    @JvmStatic external fun nativeStagingCreate(sampleRate: Int, budgetBytes: Long): Long
    @JvmStatic external fun nativeStagingAddTrack(
        staging: Long,
        fd: Int,
        dataOffset: Long,
        dataBytes: Long,
        encoding: Int,
        channels: Int,
        sampleRate: Int,
    ): Int
    // Faixa em outro formato tocada sem cópia WAV: PCM de 16 bits decodificado na memória nativa.
    @JvmStatic external fun nativePcmBufferCreate(bytes: Long): Long
    @JvmStatic external fun nativePcmBufferWrite(buffer: Long, offset: Long, samples: ShortArray, count: Int): Boolean
    @JvmStatic external fun nativePcmBufferDestroy(buffer: Long)
    /** A sessão sempre assume o [buffer], mesmo quando recusa a faixa. */
    @JvmStatic external fun nativeStagingAddMemoryTrack(staging: Long, buffer: Long, dataBytes: Long, channels: Int, sampleRate: Int): Int
    // MP3 tocado direto em streaming (minimp3). Open devolve o handle ou um código (≤ 0); info: taxa, canais, quadros.
    @JvmStatic external fun nativeMp3Open(fd: Int, fileSize: Long): Long
    @JvmStatic external fun nativeMp3Info(mp3: Long, out: LongArray)
    @JvmStatic external fun nativeMp3Close(mp3: Long)
    /** A sessão sempre assume o [mp3], mesmo quando recusa a faixa. */
    @JvmStatic external fun nativeStagingAddMp3Track(staging: Long, mp3: Long): Int
    @JvmStatic external fun nativeStagingDestroy(staging: Long)
    @JvmStatic external fun nativeCommit(engine: Long, staging: Long): Int

    // Crossfade (Etapa 4.4): próxima música armada no mesmo stream.
    @JvmStatic external fun nativePrepareNext(engine: Long, staging: Long, startFrame: Long, lengthFrames: Long): Int
    @JvmStatic external fun nativeNextStatus(engine: Long): Int
    @JvmStatic external fun nativeCancelNext(engine: Long)
    @JvmStatic external fun nativeRetireOutgoing(engine: Long): Boolean
    @JvmStatic external fun nativeTransitionState(engine: Long): Int
    @JvmStatic external fun nativeTransitionRemainingFrames(engine: Long): Long
    @JvmStatic external fun nativeConsumeTransitionStarted(engine: Long): Boolean
    @JvmStatic external fun nativeSetNextTrackGain(engine: Long, index: Int, gain: Float)
    @JvmStatic external fun nativeSetNextTrackPan(engine: Long, index: Int, pan: Float)

    // Loop de seção (Etapa 4.6).
    @JvmStatic external fun nativeSetLoop(engine: Long, startFrame: Long, endFrame: Long): Int
    @JvmStatic external fun nativeClearLoop(engine: Long)
    @JvmStatic external fun nativeLoopEnabled(engine: Long): Boolean
    @JvmStatic external fun nativeLoopExiting(engine: Long): Boolean
    @JvmStatic external fun nativeLoopWraps(engine: Long): Int

    // Salto natural de seção (Etapa 4.9).
    @JvmStatic external fun nativeArmJump(engine: Long, fromFrame: Long, toFrame: Long): Int
    @JvmStatic external fun nativeJumpPending(engine: Long): Boolean

    // Medidores de sinal (Etapa 4.8): out[0] = Master, out[1 + i] = faixa i; devolve o nº de faixas.
    @JvmStatic external fun nativeReadMeters(engine: Long, out: FloatArray): Int

    @JvmStatic external fun nativePlay(engine: Long): Int
    @JvmStatic external fun nativePause(engine: Long): Int
    @JvmStatic external fun nativeStop(engine: Long): Int
    @JvmStatic external fun nativeSeek(engine: Long, frame: Long): Int
    @JvmStatic external fun nativeFadeOut(engine: Long, ms: Int): Int
    @JvmStatic external fun nativeFadeRemainingMs(engine: Long): Int
    @JvmStatic external fun nativeConsumeFadeCompleted(engine: Long): Boolean
    @JvmStatic external fun nativeAwaitReady(engine: Long, timeoutMs: Int): Int
    @JvmStatic external fun nativeUnload(engine: Long)

    @JvmStatic external fun nativePositionFrames(engine: Long): Long
    @JvmStatic external fun nativePresentedPositionFrames(engine: Long): Long
    @JvmStatic external fun nativeOutputLatencyMs(engine: Long): Float
    @JvmStatic external fun nativeLatencyFromTimestamp(engine: Long): Boolean
    @JvmStatic external fun nativeTotalFrames(engine: Long): Long
    @JvmStatic external fun nativeSampleRate(engine: Long): Int
    @JvmStatic external fun nativeConsumeFinished(engine: Long): Boolean
    @JvmStatic external fun nativeConsumeStreamError(engine: Long): Int
    @JvmStatic external fun nativeIsBuffering(engine: Long): Boolean
    @JvmStatic external fun nativeUnderrunCount(engine: Long): Int
    @JvmStatic external fun nativeReadError(engine: Long): Int
    @JvmStatic external fun nativeReadErrorTrack(engine: Long): Int
    @JvmStatic external fun nativeXRunCount(engine: Long): Int
    @JvmStatic external fun nativeSetFadeDurationMs(engine: Long, ms: Int)
    @JvmStatic external fun nativeSetTrackGain(engine: Long, index: Int, gain: Float)
    @JvmStatic external fun nativeSetTrackPan(engine: Long, index: Int, pan: Float)
    @JvmStatic external fun nativeSetMasterGain(engine: Long, gain: Float)

    // Fade de volume: abaixa ou volta o volume de tudo sem parar.
    @JvmStatic external fun nativeSetVolumeFade(engine: Long, level: Float, ms: Int)
    @JvmStatic external fun nativeVolumeFadeLevel(engine: Long): Float

    // Metrônomo (Etapa 4.12): grade e modo, som do click, vozes da contagem e o modo sozinho.
    @JvmStatic external fun nativeSetMetronome(engine: Long, enabled: Boolean, bpm: Double, beatsPerBar: Int, subdivisions: Int, originMs: Double, mode: Int, gain: Float)
    @JvmStatic external fun nativeSetMetronomeClickKit(engine: Long, kit: Int)
    @JvmStatic external fun nativeSetMetronomePan(engine: Long, pan: Float)
    @JvmStatic external fun nativeSetTranspose(engine: Long, semitones: Int)
    @JvmStatic external fun nativeSetOutputDevice(engine: Long, deviceId: Int): Int
    @JvmStatic external fun nativeSetSplitMode(engine: Long, on: Boolean)
    @JvmStatic external fun nativeSetTrackSplitLeft(engine: Long, index: Int, left: Boolean)
    @JvmStatic external fun nativeSetNextTrackSplitLeft(engine: Long, index: Int, left: Boolean)
    @JvmStatic external fun nativeOutputDeviceId(engine: Long): Int
    /** Teste de saídas (Etapa 4.16): [status, canais abertos, taxa]. Não precisa do motor. */
    @JvmStatic external fun nativeProbeOutput(deviceId: Int, channels: Int): IntArray
    @JvmStatic external fun nativeSetNextTranspose(engine: Long, semitones: Int): Int
    @JvmStatic external fun nativeSetTrackTransposeFixed(engine: Long, index: Int, fixed: Boolean)
    @JvmStatic external fun nativeSetNextTrackTransposeFixed(engine: Long, index: Int, fixed: Boolean)
    @JvmStatic external fun nativeSetMetronomeVoice(engine: Long, number: Int, samples: FloatArray?, sampleRate: Int)
    @JvmStatic external fun nativeSetMetronomeFreeRunning(engine: Long, on: Boolean): Int
    @JvmStatic external fun nativeSetTrim(engine: Long, startFrame: Long, endFrame: Long, fadeInFrames: Long, fadeOutFrames: Long): Int
    @JvmStatic external fun nativeSetNextTrim(engine: Long, startFrame: Long, endFrame: Long, fadeInFrames: Long, fadeOutFrames: Long): Int

    // Forma de onda (fora do motor de reprodução). Open devolve o handle (> 0) ou um código (≤ 0).
    @JvmStatic external fun nativePeaksOpen(fd: Int, dataOffset: Long, dataBytes: Long, encoding: Int, channels: Int, sampleRate: Int): Long
    @JvmStatic external fun nativePeaksOpenMp3(fd: Int, fileSize: Long): Long
    @JvmStatic external fun nativePeaksStep(job: Long, maxBuckets: Int): Int
    @JvmStatic external fun nativePeaksDone(job: Long): Long
    @JvmStatic external fun nativePeaksTotal(job: Long): Long
    @JvmStatic external fun nativePeaksResult(job: Long): ByteArray
    @JvmStatic external fun nativePeaksClose(job: Long)
}

/**
 * Teste de saídas (Etapa 4.16): tenta abrir [output] com cada número de canais de
 * [com.matheus.trakvion.audio.output.AudioOutputMath.probeOrder], do maior para o menor, e devolve o
 * primeiro que o Android aceitar sem converter. Bloqueia um pouco: chamar fora da thread principal.
 */
fun probeAudioOutput(output: com.matheus.trakvion.audio.output.AudioOutputInfo): com.matheus.trakvion.audio.output.OutputProbe {
    var lastCode = NativeStatus.OPEN_FAILED
    for (channels in com.matheus.trakvion.audio.output.AudioOutputMath.probeOrder(output)) {
        val result = NativeBridge.nativeProbeOutput(output.id, channels)
        if (result[0] == NativeStatus.OK && result[1] > 0) {
            return com.matheus.trakvion.audio.output.OutputProbe.Opened(result[1], result[2])
        }
        lastCode = result[0]
    }
    return com.matheus.trakvion.audio.output.OutputProbe.Failed(lastCode)
}
