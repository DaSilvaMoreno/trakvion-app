package com.matheus.trakvion.playback

import com.matheus.trakvion.audio.wav.WavInfo

/**
 * Motor de áudio usado pelo transporte. A implementação real é [OboeEngineBackend]; os testes
 * usam uma implementação falsa. Todos os métodos são chamados numa única thread de controle.
 */
interface AudioEngineBackend {
    /**
     * Cria uma sessão vazia na taxa indicada, ainda fora do motor. O motor recusa faixas que
     * ultrapassem [budgetBytes] somados. Nulo se faltar memória.
     */
    fun stageSession(sampleRate: Int, budgetBytes: Long): StagedSession?

    /**
     * Substitui a sessão do motor pela sessão montada e inicia a leitura antecipada. A sessão
     * montada não pode mais ser usada.
     */
    fun commit(staged: StagedSession): Int

    fun play(): Int
    fun pause(): Int
    fun stop(): Int

    /** Reposiciona todas as faixas. Tocando: fade-out, prepara a nova posição e volta com fade-in. */
    fun seek(frame: Long): Int

    /**
     * Fade de performance de [ms] milissegundos (curva quadrática). Só inicia a rampa e retorna;
     * NOT_PLAYING se nada está tocando. Ao zerar o som, [consumeFadeCompleted] fica verdadeiro.
     */
    fun fadeOut(ms: Int): Int

    /** Tempo que falta no fade de performance, ou -1 sem fade ativo. */
    fun fadeRemainingMs(): Int

    fun consumeFadeCompleted(): Boolean

    /** Ganho linear da faixa [index] (ordem de addTrack); a rampa acontece no motor. */
    fun setTrackGain(index: Int, gain: Float)
    fun setTrackPan(index: Int, pan: Float)
    fun setMasterGain(gain: Float)

    /**
     * Fade de volume: leva o volume de tudo a [level] (0 a 1) em [ms] por percurso inteiro, sem
     * parar a reprodução. ms = 0: na hora.
     */
    fun setVolumeFade(level: Float, ms: Int) {}

    // ---- Metrônomo (Etapa 4.12) ----

    /**
     * Grade do metrônomo: [bpm], tempos por compasso e [originMs] (posição da música do 1º tempo).
     * [mode] 0 = Click, 1 = Contagem. Vale no próximo bloco de áudio, sem parar nada.
     */
    fun setMetronome(enabled: Boolean, bpm: Double, beatsPerBar: Int, subdivisions: Int, originMs: Double, mode: Int, gain: Float)

    /** Som do click: 0 Clássico, 1 Madeira, 2 Baqueta, 3 Cowbell. */
    fun setMetronomeClickKit(kit: Int)

    /** Panorama do metrônomo: -1 esquerda, 0 centro, 1 direita. */
    fun setMetronomePan(pan: Float)

    /**
     * Transpose (Etapa 4.14): semitons (-6 a 6) da música atual ou da próxima armada, e faixas
     * que não mudam de tom (índice na ordem em que entraram no motor). Valem na hora.
     */
    fun setTranspose(semitones: Int)

    /** Saída escolhida (Etapa 4.16.2): id do aparelho; 0 = automático. Tocando, troca sem parar. */
    fun setOutputDevice(deviceId: Int): Int
    /** Aparelho em que o som está saindo agora (0 sem stream aberto). */
    fun outputDeviceId(): Int

    /** Modo dividido (Etapa 4.16.3): L = banda (faixas marcadas e metrônomo), R = mesa. */
    fun setSplitMode(on: Boolean)
    fun setTrackSplitLeft(index: Int, left: Boolean)
    fun setNextTrackSplitLeft(index: Int, left: Boolean)
    fun setNextTranspose(semitones: Int): Int
    fun setTrackTransposeFixed(index: Int, fixed: Boolean)
    fun setNextTrackTransposeFixed(index: Int, fixed: Boolean)

    /** Voz que conta o tempo [number] (1 a 12), mono em [sampleRate] Hz; nulo apaga. */
    fun setMetronomeVoice(number: Int, samples: FloatArray?, sampleRate: Int)

    /** Metrônomo sozinho: mantém a saída ligada com a música parada. OK ou erro ao abrir a saída. */
    fun setMetronomeFreeRunning(on: Boolean): Int

    /**
     * Trecho tocado (Etapa 4.13), em frames: começo, fim (<= 0 = fim do arquivo), fade in e fade out.
     * Da música atual (o motor busca para dentro do trecho se a posição ficar fora) ou da próxima
     * armada (que passa a começar no começo do trecho).
     */
    fun setTrim(startFrame: Long, endFrame: Long, fadeInFrames: Long, fadeOutFrames: Long): Int
    fun setNextTrim(startFrame: Long, endFrame: Long, fadeInFrames: Long, fadeOutFrames: Long): Int

    /** Bloqueia até os dados da posição atual estarem prontos: OK, erro de leitura ou TIMEOUT. */
    fun awaitReady(timeoutMs: Int): Int

    fun unload()

    /** Posição lógica: frames já processados pelo mixer. */
    fun positionFrames(): Long

    /** Posição estimada do áudio que está saindo agora (descontada a latência da saída). */
    fun presentedPositionFrames(): Long

    /** Última latência de saída estimada, em ms, e se veio de um timestamp válido. */
    fun outputLatency(): OutputLatency

    fun totalFrames(): Long
    fun consumeFinished(): Boolean
    fun consumeStreamError(): Int

    /** Esperando dados: preparando após carga/busca ou recuperando de falta de dados. */
    fun isBuffering(): Boolean
    fun underrunCount(): Int

    /** Primeira falha de leitura da sessão carregada, ou nulo. */
    fun readFailure(): ReadFailure?

    // ---- Crossfade (Etapa 4.4) ----

    /**
     * Arma a próxima música, montada na taxa da atual, para entrar quando a atual chegar a
     * [startFrame], com [lengthFrames] de transição. Não fecha o stream nem mexe na atual; substitui
     * uma próxima já armada. A sessão montada não pode mais ser usada. NO_SESSION sem música atual,
     * FORMAT_MISMATCH com taxa diferente, BUSY durante uma transição.
     */
    fun prepareNext(staged: StagedSession, startFrame: Long, lengthFrames: Long): Int

    /** Próxima armada: OK = pronta; TIMEOUT = ainda preparando; erro de leitura; NO_SESSION = nada armado. */
    fun nextStatus(): Int

    /** Descarta a próxima armada (antes de a transição começar). */
    fun cancelNext()

    /** Libera a música que saiu depois da transição. Falso se não havia. */
    fun retireOutgoing(): Boolean

    fun transitionState(): TransitionState

    /** Frames que faltam para a música que sai zerar, ou -1 sem transição em andamento. */
    fun transitionRemainingFrames(): Long

    /** Verdadeiro uma única vez depois que a próxima virou a atual. */
    fun consumeTransitionStarted(): Boolean

    /** Ganho linear da faixa [index] da próxima armada. */
    fun setNextTrackGain(index: Int, gain: Float)
    fun setNextTrackPan(index: Int, pan: Float)

    // ---- Loop de seção (Etapa 4.6) ----

    /** Liga o loop em [startFrame, endFrame) da música atual. OK, NO_SESSION, BUSY ou INVALID_RANGE. */
    fun setLoop(startFrame: Long, endFrame: Long): Int

    /** Desliga: a passagem atual termina (se a volta já estava decidida, ainda volta uma vez). */
    fun clearLoop()

    fun loopEnabled(): Boolean

    /** Loop desligado, mas a volta desta passagem já tinha sido decidida. */
    fun loopExiting(): Boolean

    fun loopWraps(): Int

    // ---- Salto natural de seção (Etapa 4.9) ----

    /**
     * Ao chegar a [fromFrame], a música atual continua em [toFrame] (antes ou depois), uma vez, com
     * a junção do loop. Substitui o loop; [clearLoop] cancela antes da decisão (≈ 1 s antes).
     * OK, NO_SESSION, BUSY ou INVALID_RANGE.
     */
    fun armJump(fromFrame: Long, toFrame: Long): Int

    /** Salto armado (ou já decidido) e ainda não feito. */
    fun jumpPending(): Boolean

    // ---- Medidores de sinal (Etapa 4.8) ----

    /**
     * Picos lineares desde a leitura anterior (zera ao ler): [out] recebe o Master em 0 e a faixa i
     * (ordem de addTrack) em 1 + i, depois do fader dela. Devolve quantas faixas a música atual tem.
     */
    fun readMeters(out: FloatArray): Int = 0

    fun release()
}

/** Transição entre músicas no motor (MixerCore::Transition). */
enum class TransitionState {
    /** Só a música atual. */
    None,
    /** Próxima armada, esperando o ponto de entrada. */
    Armed,
    /** As duas soando; a próxima já é a atual. */
    Running,
    /** A anterior chegou a zero; falta liberá-la ([AudioEngineBackend.retireOutgoing]). */
    Finished;

    companion object {
        fun fromNative(code: Int): TransitionState = entries.getOrElse(code) { None }
    }
}

/** Latência da saída de áudio. Sem timestamp válido, [millis] é o tamanho do buffer (estimativa mínima). */
data class OutputLatency(val millis: Float, val fromTimestamp: Boolean)

/** Falha de leitura de uma faixa durante o streaming; [trackIndex] segue a ordem de addTrack. */
data class ReadFailure(val code: Int, val trackIndex: Int)

interface StagedSession {
    /**
     * Registra uma faixa para streaming: o motor duplica o descritor e valida a fonte, sem
     * decodificar o áudio inteiro.
     */
    fun addTrack(source: OpenedAudioSource, wav: WavInfo): Int

    fun discard()
}

/**
 * @param fadeDurationMs duração da rampa de volume ao pausar, retomar e parar. Curta o bastante
 * para não atrasar o comando e longa o bastante para não gerar clique.
 */
class OboeEngineBackend(fadeDurationMs: Int = DEFAULT_FADE_MS) : AudioEngineBackend {

    private var handle: Long = NativeBridge.nativeCreate().also {
        check(it != 0L) { "Não foi possível criar o motor de áudio" }
        NativeBridge.nativeSetFadeDurationMs(it, fadeDurationMs)
    }

    override fun stageSession(sampleRate: Int, budgetBytes: Long): StagedSession? {
        val staging = NativeBridge.nativeStagingCreate(sampleRate, budgetBytes)
        return if (staging == 0L) null else NativeStagedSession(staging)
    }

    override fun commit(staged: StagedSession): Int {
        val native = staged as NativeStagedSession
        return NativeBridge.nativeCommit(handle, native.takeHandle())
    }

    override fun play() = NativeBridge.nativePlay(handle)
    override fun pause() = NativeBridge.nativePause(handle)
    override fun stop() = NativeBridge.nativeStop(handle)
    override fun seek(frame: Long) = NativeBridge.nativeSeek(handle, frame)
    override fun fadeOut(ms: Int) = NativeBridge.nativeFadeOut(handle, ms)
    override fun fadeRemainingMs() = NativeBridge.nativeFadeRemainingMs(handle)
    override fun consumeFadeCompleted() = NativeBridge.nativeConsumeFadeCompleted(handle)
    override fun setTrackGain(index: Int, gain: Float) = NativeBridge.nativeSetTrackGain(handle, index, gain)
    override fun setTrackPan(index: Int, pan: Float) = NativeBridge.nativeSetTrackPan(handle, index, pan)
    override fun setMasterGain(gain: Float) = NativeBridge.nativeSetMasterGain(handle, gain)
    override fun setMetronome(enabled: Boolean, bpm: Double, beatsPerBar: Int, subdivisions: Int, originMs: Double, mode: Int, gain: Float) =
        NativeBridge.nativeSetMetronome(handle, enabled, bpm, beatsPerBar, subdivisions, originMs, mode, gain)
    override fun setVolumeFade(level: Float, ms: Int) = NativeBridge.nativeSetVolumeFade(handle, level, ms)
    override fun setMetronomeClickKit(kit: Int) = NativeBridge.nativeSetMetronomeClickKit(handle, kit)
    override fun setMetronomePan(pan: Float) = NativeBridge.nativeSetMetronomePan(handle, pan)
    override fun setTranspose(semitones: Int) = NativeBridge.nativeSetTranspose(handle, semitones)
    override fun setOutputDevice(deviceId: Int) = NativeBridge.nativeSetOutputDevice(handle, deviceId)
    override fun outputDeviceId() = NativeBridge.nativeOutputDeviceId(handle)
    override fun setSplitMode(on: Boolean) = NativeBridge.nativeSetSplitMode(handle, on)
    override fun setTrackSplitLeft(index: Int, left: Boolean) = NativeBridge.nativeSetTrackSplitLeft(handle, index, left)
    override fun setNextTrackSplitLeft(index: Int, left: Boolean) = NativeBridge.nativeSetNextTrackSplitLeft(handle, index, left)
    override fun setNextTranspose(semitones: Int) = NativeBridge.nativeSetNextTranspose(handle, semitones)
    override fun setTrackTransposeFixed(index: Int, fixed: Boolean) =
        NativeBridge.nativeSetTrackTransposeFixed(handle, index, fixed)
    override fun setNextTrackTransposeFixed(index: Int, fixed: Boolean) =
        NativeBridge.nativeSetNextTrackTransposeFixed(handle, index, fixed)
    override fun setMetronomeVoice(number: Int, samples: FloatArray?, sampleRate: Int) =
        NativeBridge.nativeSetMetronomeVoice(handle, number, samples, sampleRate)
    override fun setMetronomeFreeRunning(on: Boolean) = NativeBridge.nativeSetMetronomeFreeRunning(handle, on)
    override fun setTrim(startFrame: Long, endFrame: Long, fadeInFrames: Long, fadeOutFrames: Long) =
        NativeBridge.nativeSetTrim(handle, startFrame, endFrame, fadeInFrames, fadeOutFrames)
    override fun setNextTrim(startFrame: Long, endFrame: Long, fadeInFrames: Long, fadeOutFrames: Long) =
        NativeBridge.nativeSetNextTrim(handle, startFrame, endFrame, fadeInFrames, fadeOutFrames)
    override fun awaitReady(timeoutMs: Int) = NativeBridge.nativeAwaitReady(handle, timeoutMs)
    override fun unload() = NativeBridge.nativeUnload(handle)
    override fun positionFrames() = NativeBridge.nativePositionFrames(handle)
    override fun presentedPositionFrames() = NativeBridge.nativePresentedPositionFrames(handle)
    override fun outputLatency() =
        OutputLatency(NativeBridge.nativeOutputLatencyMs(handle), NativeBridge.nativeLatencyFromTimestamp(handle))
    override fun totalFrames() = NativeBridge.nativeTotalFrames(handle)
    override fun consumeFinished() = NativeBridge.nativeConsumeFinished(handle)
    override fun consumeStreamError() = NativeBridge.nativeConsumeStreamError(handle)
    override fun isBuffering() = NativeBridge.nativeIsBuffering(handle)
    override fun underrunCount() = NativeBridge.nativeUnderrunCount(handle)

    override fun readFailure(): ReadFailure? {
        val code = NativeBridge.nativeReadError(handle)
        return if (code == 0) null else ReadFailure(code, NativeBridge.nativeReadErrorTrack(handle))
    }

    override fun prepareNext(staged: StagedSession, startFrame: Long, lengthFrames: Long): Int {
        val native = staged as NativeStagedSession
        return NativeBridge.nativePrepareNext(handle, native.takeHandle(), startFrame, lengthFrames)
    }
    override fun nextStatus() = NativeBridge.nativeNextStatus(handle)
    override fun cancelNext() = NativeBridge.nativeCancelNext(handle)
    override fun retireOutgoing() = NativeBridge.nativeRetireOutgoing(handle)
    override fun transitionState() = TransitionState.fromNative(NativeBridge.nativeTransitionState(handle))
    override fun transitionRemainingFrames() = NativeBridge.nativeTransitionRemainingFrames(handle)
    override fun consumeTransitionStarted() = NativeBridge.nativeConsumeTransitionStarted(handle)
    override fun setNextTrackGain(index: Int, gain: Float) = NativeBridge.nativeSetNextTrackGain(handle, index, gain)
    override fun setNextTrackPan(index: Int, pan: Float) = NativeBridge.nativeSetNextTrackPan(handle, index, pan)
    override fun setLoop(startFrame: Long, endFrame: Long) = NativeBridge.nativeSetLoop(handle, startFrame, endFrame)
    override fun clearLoop() = NativeBridge.nativeClearLoop(handle)
    override fun loopEnabled() = NativeBridge.nativeLoopEnabled(handle)
    override fun loopExiting() = NativeBridge.nativeLoopExiting(handle)
    override fun loopWraps() = NativeBridge.nativeLoopWraps(handle)
    override fun armJump(fromFrame: Long, toFrame: Long) = NativeBridge.nativeArmJump(handle, fromFrame, toFrame)
    override fun jumpPending() = NativeBridge.nativeJumpPending(handle)
    override fun readMeters(out: FloatArray) = NativeBridge.nativeReadMeters(handle, out)

    override fun release() {
        if (handle != 0L) {
            NativeBridge.nativeDestroy(handle)
            handle = 0L
        }
    }

    companion object {
        const val DEFAULT_FADE_MS = 25
    }

    private class NativeStagedSession(private var handle: Long) : StagedSession {
        override fun addTrack(source: OpenedAudioSource, wav: WavInfo): Int =
            // Tocada direto: MP3 em streaming, ou o PCM já decodificado na memória (outros formatos).
            if (source is Mp3AudioSource) NativeBridge.nativeStagingAddMp3Track(handle, source.takeHandle())
            else if (source is MemoryAudioSource) NativeBridge.nativeStagingAddMemoryTrack(
                handle,
                source.takeBuffer(),
                wav.dataBytes,
                wav.channels,
                wav.sampleRate,
            ) else NativeBridge.nativeStagingAddTrack(
                handle,
                source.nativeFd,
                wav.dataOffset,
                wav.dataBytes,
                wav.encoding.nativeCode,
                wav.channels,
                wav.sampleRate,
            )

        /** O commit nativo assume a sessão montada e a libera. */
        fun takeHandle(): Long = handle.also { handle = 0L }

        override fun discard() {
            if (handle != 0L) {
                NativeBridge.nativeStagingDestroy(handle)
                handle = 0L
            }
        }
    }
}
