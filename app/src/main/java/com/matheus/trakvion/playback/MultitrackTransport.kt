package com.matheus.trakvion.playback

import com.matheus.trakvion.audio.AudioFormat
import com.matheus.trakvion.audio.wav.WavInfo
import com.matheus.trakvion.metronome.MetronomeConfig
import com.matheus.trakvion.metronome.MetronomeMode
import com.matheus.trakvion.metronome.VoiceClip
import com.matheus.trakvion.audio.wav.WavParseResult
import com.matheus.trakvion.audio.wav.WavParser
import com.matheus.trakvion.session.MultitrackSession
import com.matheus.trakvion.session.SessionTrack
import com.matheus.trakvion.session.SongTrim
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Transporte ligado ao motor nativo em streaming. Comandos são serializados por um mutex e
 * executados numa única thread de controle; o áudio em si roda na thread do Oboe e a leitura
 * antecipada numa thread nativa de preparação.
 *
 * A posição exibida vem do relógio do mixer (frames processados), lido a cada [pollIntervalMs]
 * enquanto toca. O intervalo só define a frequência de atualização da tela, não o tempo do áudio.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class MultitrackTransport(
    private val backend: AudioEngineBackend,
    private val opener: AudioSourceOpener,
    private val memoryBudget: MemoryBudget,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val pollIntervalMs: Long = 50,
    private val autoPoll: Boolean = true,
    /** Onde a próxima música é aberta e conferida (crossfade), fora da thread dos comandos. */
    private val planningDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Faixas em outro formato tocadas sem cópia WAV. */
    private val directDecoder: DirectTrackDecoder = NoDirectTrackDecoder,
) : SessionTransport {

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val mutex = Mutex()
    private val _status = MutableStateFlow(TransportStatus())
    override val status: StateFlow<TransportStatus> = _status.asStateFlow()
    private val _meters = MutableStateFlow(MeterLevels.Silent)
    override val meters: StateFlow<MeterLevels> = _meters.asStateFlow()
    /** Leitura dos medidores: Master + uma posição por faixa que o mixer aceita. */
    private val meterBuffer = FloatArray(1 + MAX_METERED_TRACKS)

    private var pollJob: Job? = null
    private var released = false
    /** Faixas carregadas, na ordem em que foram entregues ao motor (índices de ReadFailure). */
    private var loadedTracks: List<SessionTrack> = emptyList()
    /** Mixagem pedida (por id de faixa) e Master; reaplicada a cada carga. */
    private var trackGains: Map<String, Float> = emptyMap()
    private var trackPans: Map<String, Float> = emptyMap()
    private var masterGain = 1f
    /** Avanço automático da música carregada (ver [setContinueAtEnd]). */
    private var continueAtEnd = false

    /** Próxima música armada no motor (crossfade): faixas na ordem do motor e o que vira status. */
    private class ArmedNext(
        val tracks: List<SessionTrack>,
        val signature: Set<String>,
        val excluded: List<ExcludedTrack>,
        val resampledCount: Int,
        val truncatedCount: Int,
        val gains: Map<String, Float>,
        val pans: Map<String, Float> = emptyMap(),
        val trim: SongTrim = SongTrim(),
        val transpose: Int = 0,
        val transposeFixed: Set<String> = emptySet(),
        val splitLeft: Set<String> = emptySet(),
    )
    private var armedNext: ArmedNext? = null
    /** Trecho tocado da música carregada (Etapa 4.13). */
    private var trim = SongTrim()
    /** Transpose da música carregada (Etapa 4.14): semitons e faixas que não mudam de tom. */
    private var transpose = 0
    private var transposeFixed: Set<String> = emptySet()
    /** Modo dividido (Etapa 4.16.3): faixas da carregada que vão para o L. */
    private var splitLeft: Set<String> = emptySet()

    override suspend fun load(session: MultitrackSession) = command {
        armedNext = null  // A carga substitui tudo no motor, inclusive uma próxima armada.
        loadLocked(session)
    }

    override suspend fun play() = command {
        syncTransitionLocked()
        val current = _status.value
        if (!current.isLoaded || current.state == TransportState.Playing) return@command
        val code = backend.play()
        if (code != NativeStatus.OK) {
            _status.value = current.copy(state = TransportState.Error, error = TransportError.OutputUnavailable(code))
            return@command
        }
        val position = backend.positionFrames()
        _status.value = current.copy(
            state = TransportState.Playing,
            positionFrames = position,
            presentedFrames = position,
            error = null,
        )
        startPolling()
    }

    override suspend fun pause() = command {
        // Na transição, a pausa congela as duas músicas e a curva juntas (o motor cuida disso).
        syncTransitionLocked()
        val current = _status.value
        if (current.state != TransportState.Playing) return@command
        stopPolling()
        backend.pause()
        _status.value = current.copy(state = TransportState.Paused, positionFrames = backend.positionFrames(), buffering = false, fadeRemainingMs = null)
    }

    override suspend fun stop() = command {
        syncTransitionLocked()
        val current = _status.value
        if (!current.isLoaded || current.state == TransportState.Loading) return@command
        stopPolling()
        // O motor descarta uma próxima armada; na transição, libera a anterior e a nova fica no início.
        backend.stop()
        // O stop também desliga o loop (no motor). Volta ao começo do trecho tocado.
        _status.value = current.copy(
            state = TransportState.Stopped, positionFrames = current.playStartFrames, buffering = false, error = null,
            fadeRemainingMs = null, loop = null, jump = null,
        )
        syncTransitionLocked()
    }

    override suspend fun seek(positionMs: Long) = command {
        syncTransitionLocked()
        seekLocked(positionMs)
        // Busca durante a transição encerra a anterior (no motor); o status acompanha.
        syncTransitionLocked()
    }

    private fun seekLocked(positionMs: Long) {
        if (_status.value.jump != null) {
            // Buscar desfaz um salto armado (a nova posição é a escolha mais recente).
            backend.clearLoop()
            _status.value = _status.value.copy(jump = null)
        }
        val current = _status.value
        if (!current.isLoaded || current.state == TransportState.Loading) return
        // Só dentro do trecho tocado (o motor também limita).
        val frame = (positionMs.coerceAtLeast(0) * current.sampleRate / 1000)
            .coerceIn(current.playStartFrames.coerceAtMost(current.endFrames), current.endFrames)
        val code = backend.seek(frame)
        if (code != NativeStatus.OK) {
            _status.value = current.copy(error = TransportError.LoadFailed(code))
            return
        }
        if (current.state == TransportState.Playing) {
            // O motor volta a tocar sozinho (com fade-in) quando a nova posição estiver pronta.
            _status.value = current.copy(positionFrames = frame, presentedFrames = frame, buffering = true, fadeRemainingMs = null)
            startPolling()
            return
        }
        // Pausado ou parado: espera os dados para que o play seguinte comece imediatamente.
        val ready = backend.awaitReady(SEEK_TIMEOUT_MS)
        backend.readFailure()?.let { return handleReadFailure(it) }
        // Pausado continua pausado; Pronto/Parado/Erro de saída numa posição > 0 passam a Pausado.
        val state = when {
            current.state == TransportState.Paused || frame > current.playStartFrames -> TransportState.Paused
            else -> current.state
        }
        _status.value = current.copy(
            state = state,
            positionFrames = backend.positionFrames(),
            buffering = ready != NativeStatus.OK,
            error = null,
        )
    }

    override suspend fun fadeOut(durationMs: Int) = command {
        // Na transição o fade abaixa a soma das duas músicas.
        syncTransitionLocked()
        val current = _status.value
        if (current.state != TransportState.Playing || current.fadeRemainingMs != null) return@command
        // Só inicia a rampa no motor; o polling acompanha e faz o stop quando o som zerar.
        if (backend.fadeOut(durationMs) == NativeStatus.OK) {
            _status.value = current.copy(fadeRemainingMs = durationMs)
        }
    }

    override suspend fun setMix(
        trackGains: Map<String, Float>,
        masterGain: Float,
        trackPans: Map<String, Float>,
    ) = command {
        this.trackGains = trackGains
        this.masterGain = masterGain
        this.trackPans = trackPans
        applyMixLocked()
    }

    override suspend fun setContinueAtEnd(enabled: Boolean) = command { continueAtEnd = enabled }

    override suspend fun setVolumeFade(level: Float, durationMs: Int) = command {
        backend.setVolumeFade(level.coerceIn(0f, 1f), durationMs.coerceAtLeast(0))
    }

    override suspend fun setMetronomeVoices(clips: Map<Int, VoiceClip>) = command {
        for (n in 1..METRONOME_VOICES) {
            val clip = clips[n]
            backend.setMetronomeVoice(n, clip?.samples, clip?.sampleRate ?: 0)
        }
    }

    override suspend fun setMetronome(config: MetronomeConfig) = command {
        backend.setMetronomeClickKit(config.clickKit)
        backend.setMetronomePan(config.pan)
        backend.setMetronome(
            config.enabled, config.bpm, config.beatsPerBar, config.subdivisions, config.originMs.toDouble(),
            if (config.mode == MetronomeMode.Count) 1 else 0, config.volume,
        )
        backend.setMetronomeFreeRunning(config.freeRunning)
        Unit
    }

    /** Índice no motor = posição em [loadedTracks] (faixas excluídas não entram). */
    private fun applyMixLocked() {
        loadedTracks.forEachIndexed { index, track ->
            backend.setTrackGain(index, trackGains[track.id] ?: 1f)
            backend.setTrackPan(index, trackPans[track.id] ?: 0f)
        }
        backend.setMasterGain(masterGain)
    }

    override suspend fun unload() = command {
        stopPolling()
        backend.unload()
        loadedTracks = emptyList()
        armedNext = null
        _status.value = TransportStatus()
    }

    // ---- Trecho tocado (Etapa 4.13) ----

    override suspend fun setTrim(trim: SongTrim) = command {
        syncTransitionLocked()
        this.trim = trim
        val current = _status.value
        if (!current.isLoaded || current.sampleRate <= 0) return@command
        val t = applyTrimLocked(current.sampleRate, current.totalFrames)
        // O motor busca para dentro do trecho se a posição ficou fora.
        _status.value = current.copy(playStartFrames = t[0], playEndFrames = t[1], positionFrames = backend.positionFrames())
    }

    // ---- Saída do som (Etapa 4.16.2) ----

    override suspend fun setOutputDevice(deviceId: Int) = command {
        backend.setOutputDevice(deviceId)
        Unit
    }

    // ---- Modo dividido (Etapa 4.16.3) ----

    override suspend fun setSplitMode(on: Boolean) = command { backend.setSplitMode(on) }

    override suspend fun setSplitTracks(leftTrackIds: Set<String>) = command {
        splitLeft = leftTrackIds
        if (_status.value.isLoaded) applySplitLocked()
    }

    private fun applySplitLocked() {
        loadedTracks.forEachIndexed { index, track -> backend.setTrackSplitLeft(index, track.id in splitLeft) }
    }

    // ---- Transpose (Etapa 4.14) ----

    override suspend fun setTranspose(semitones: Int, fixedTrackIds: Set<String>) = command {
        syncTransitionLocked()
        transpose = semitones
        transposeFixed = fixedTrackIds
        if (_status.value.isLoaded) applyTransposeLocked()
    }

    /** Tom e faixas fixas da música carregada, por índice na ordem em que entraram no motor. */
    private fun applyTransposeLocked() {
        loadedTracks.forEachIndexed { index, track -> backend.setTrackTransposeFixed(index, track.id in transposeFixed) }
        backend.setTranspose(transpose)
    }

    /** Entrega [trim] ao motor; devolve começo, fim, fade in e fade out em frames. */
    private fun applyTrimLocked(rate: Int, total: Long): LongArray {
        val t = trimFrames(trim, rate, total)
        backend.setTrim(t[0], if (t[1] >= total) 0 else t[1], t[2], t[3])
        return t
    }

    /** [trim] em frames na taxa [rate], limitado a [total]: começo, fim, fade in e fade out. */
    private fun trimFrames(trim: SongTrim, rate: Int, total: Long): LongArray {
        fun frames(ms: Long) = ms.coerceAtLeast(0) * rate / 1000
        val end = trim.endMs?.let(::frames)?.takeIf { it in 1 until total } ?: total
        val start = frames(trim.startMs).coerceIn(0, (end - 1).coerceAtLeast(0))
        return longArrayOf(start, end, frames(trim.fadeInMs), frames(trim.fadeOutMs))
    }

    // ---- Crossfade (Etapa 4.4) ----

    override suspend fun prepareNext(
        next: MultitrackSession,
        lengthMs: Int,
        trackGains: Map<String, Float>,
        trackPans: Map<String, Float>,
    ): PrepareNextResult {
        val before = _status.value
        if (!before.isLoaded) return PrepareNextResult.NoCurrent
        if (before.transition?.phase == TransitionPhase.Running) return PrepareNextResult.Busy
        val rate = before.sampleRate
        val signature = before.loadedSignature
        // Abre e confere os arquivos fora do mutex: pausa, stop e busca da atual continuam respondendo.
        val staged = withContext(planningDispatcher) { stageNext(next, rate) }
        if (staged is StagedNext.Failed) return PrepareNextResult.Failed(staged.error, staged.excluded)
        val ready = staged as StagedNext.Ready
        var result: PrepareNextResult = PrepareNextResult.NoCurrent
        var consumed = false
        command {
            syncTransitionLocked()
            val now = _status.value
            when {
                // A música carregada mudou (ou foi descarregada) enquanto a próxima era montada.
                !now.isLoaded || now.loadedSignature != signature || now.sampleRate != rate -> return@command
                now.transition?.phase == TransitionPhase.Running -> {
                    result = PrepareNextResult.Busy
                    return@command
                }
            }
            val lengthFrames = lengthMs.coerceAtLeast(0).toLong() * rate / 1000
            // A atual termina no fim do trecho dela: a próxima entra antes dele.
            val start = (now.endFrames - lengthFrames).coerceAtLeast(0)
            consumed = true  // O motor assume a sessão montada, mesmo se recusar.
            val code = backend.prepareNext(ready.session, start, lengthFrames)
            result = when (code) {
                NativeStatus.OK -> {
                    armedNext = ArmedNext(
                        ready.tracks, ready.signature, ready.excluded, ready.resampledCount, ready.truncatedCount, trackGains, trackPans,
                        next.trim,
                        next.transpose,
                        next.transposeFixedIds,
                        next.splitLeftIds,
                    )
                    ready.tracks.forEachIndexed { index, track ->
                        backend.setNextTrackSplitLeft(index, track.id in next.splitLeftIds)
                    }
                    // A próxima no tom dela, com as faixas dela que não transpõem.
                    ready.tracks.forEachIndexed { index, track ->
                        backend.setNextTrackTransposeFixed(index, track.id in next.transposeFixedIds)
                    }
                    backend.setNextTranspose(next.transpose)
                    // A próxima começa no começo do trecho dela (o motor limita à duração dela).
                    if (!next.trim.isDefault) {
                        val t = trimFrames(next.trim, rate, Long.MAX_VALUE)
                        backend.setNextTrim(t[0], if (next.trim.endMs == null) 0 else t[1], t[2], t[3])
                    }
                    // Mixagem da próxima, por índice na ordem em que as faixas entraram no motor.
                    ready.tracks.forEachIndexed { index, track ->
                        backend.setNextTrackGain(index, trackGains[track.id] ?: 1f)
                        backend.setNextTrackPan(index, trackPans[track.id] ?: 0f)
                    }
                    _status.value = now.copy(transition = TransitionStatus(TransitionPhase.Armed, ready.signature))
                    PrepareNextResult.Armed
                }
                NativeStatus.BUSY -> PrepareNextResult.Busy
                NativeStatus.NO_SESSION -> PrepareNextResult.NoCurrent
                NativeStatus.OUT_OF_MEMORY, NativeStatus.OVER_BUDGET ->
                    PrepareNextResult.Failed(TransportError.InsufficientMemory(ready.requiredBytes, ready.availableBytes), ready.excluded)
                else -> PrepareNextResult.Failed(TransportError.LoadFailed(code), ready.excluded)
            }
        }
        if (!consumed) ready.session.discard()
        return result
    }

    override suspend fun cancelNext() = command {
        syncTransitionLocked()
        if (_status.value.transition?.phase != TransitionPhase.Armed) return@command
        backend.cancelNext()
        syncTransitionLocked()
    }

    // ---- Loop de seção (Etapa 4.6) ----

    override suspend fun setLoop(startMs: Long, endMs: Long): Boolean {
        var accepted = false
        command {
            syncTransitionLocked()
            val current = _status.value
            if (!current.isLoaded || current.sampleRate <= 0) return@command
            val start = (startMs.coerceAtLeast(0) * current.sampleRate / 1000).coerceAtMost(current.totalFrames)
            // Fim na duração (ou além): até o último frame, sem perder o arredondamento dos ms. Nunca
            // depois do fim do trecho tocado (lá a música termina).
            val end = if (endMs >= current.durationMs) current.endFrames
            else (endMs * current.sampleRate / 1000).coerceAtMost(current.endFrames)
            if (backend.setLoop(start, end) == NativeStatus.OK) {
                accepted = true
                // O loop ocupa o lugar de um salto armado (no motor também).
                _status.value = current.copy(loop = LoopStatus(startMs, endMs.coerceAtMost(current.durationMs)), jump = null)
            }
        }
        return accepted
    }

    override suspend fun clearLoop() = command {
        val current = _status.value
        val loop = current.loop ?: return@command
        backend.clearLoop()
        // Se a volta desta passagem já estava decidida, ainda volta uma vez ("saindo").
        _status.value = current.copy(loop = if (backend.loopExiting()) loop.copy(exiting = true) else null)
    }

    override suspend fun armJump(fromMs: Long, toMs: Long): Boolean {
        var accepted = false
        command {
            syncTransitionLocked()
            val current = _status.value
            if (!current.isLoaded || current.sampleRate <= 0) return@command
            val from = if (fromMs >= current.durationMs) current.endFrames
            else (fromMs.coerceAtLeast(0) * current.sampleRate / 1000).coerceAtMost(current.endFrames)
            val to = (toMs.coerceAtLeast(0) * current.sampleRate / 1000).coerceAtMost(current.totalFrames - 1)
            if (backend.armJump(from, to) == NativeStatus.OK) {
                accepted = true
                // O salto ocupa o lugar do loop (no motor também).
                _status.value = current.copy(jump = JumpStatus(fromMs.coerceAtMost(current.durationMs), toMs), loop = null)
            }
        }
        return accepted
    }

    override suspend fun cancelJump() = command {
        val current = _status.value
        val jump = current.jump ?: return@command
        backend.clearLoop()
        // Já decidido (a menos de ≈ 1 s do ponto de saída): o salto acontece mesmo assim.
        _status.value = current.copy(jump = if (backend.jumpPending()) jump.copy(decided = true) else null)
    }

    /** Polling: a última volta depois de desligar terminou, ou o motor desligou o loop; o salto foi feito. */
    private fun syncLoopLocked() {
        val current = _status.value
        if (current.jump != null && !backend.jumpPending()) _status.value = current.copy(jump = null)
        val now = _status.value
        val loop = now.loop ?: return
        val stillOn = if (loop.exiting) backend.loopExiting() else backend.loopEnabled()
        if (!stillOn) _status.value = now.copy(loop = null)
    }

    /**
     * Acompanha a transição no motor (no início dos comandos e a cada polling): a próxima virou a
     * principal → as faixas, a duração e a assinatura dela passam a ser as carregadas; a anterior
     * zerou → é liberada; a transição foi desfeita (stop, busca, carga) → o status é limpo. Uma
     * próxima armada que falhou na leitura é descartada (no fim, vale a troca da Etapa 4.2).
     */
    private fun syncTransitionLocked() {
        var current = _status.value
        val next = armedNext
        if (backend.consumeTransitionStarted() && next != null) {
            loadedTracks = next.tracks
            trackGains = next.gains
            trim = next.trim
            transpose = next.transpose
            transposeFixed = next.transposeFixed
            splitLeft = next.splitLeft
            val trimNow = trimFrames(next.trim, current.sampleRate, backend.totalFrames())
            current = current.copy(
                totalFrames = backend.totalFrames(),
                loadedSignature = next.signature,
                excluded = next.excluded,
                resampledCount = next.resampledCount,
                truncatedCount = next.truncatedCount,
                positionFrames = backend.positionFrames(),
                // Música nova: a suavização da posição exibida recomeça do zero.
                presentedFrames = 0,
                transition = TransitionStatus(TransitionPhase.Running, next.signature),
                loop = null,  // O loop era da música que saiu.
                jump = null,
                playStartFrames = trimNow[0],
                playEndFrames = trimNow[1],
            )
            armedNext = null
        }
        current = when (backend.transitionState()) {
            TransitionState.Finished -> {
                backend.retireOutgoing()
                current.copy(transition = null)
            }
            TransitionState.Running -> current.copy(
                transition = current.transition?.copy(remainingMs = framesToMs(backend.transitionRemainingFrames(), current.sampleRate)),
            )
            TransitionState.Armed -> {
                val code = backend.nextStatus()
                if (code == NativeStatus.OK || code == NativeStatus.TIMEOUT) {
                    current.copy(transition = current.transition?.copy(nextReady = code == NativeStatus.OK))
                } else {
                    backend.cancelNext()
                    armedNext = null
                    current.copy(transition = null)
                }
            }
            TransitionState.None -> {
                armedNext = null
                if (current.transition != null) current.copy(transition = null) else current
            }
        }
        if (current != _status.value) _status.value = current
    }

    private fun framesToMs(frames: Long, rate: Int): Int? =
        if (frames < 0 || rate <= 0) null else (frames * 1000 / rate).toInt()

    private sealed interface StagedNext {
        class Ready(
            val session: StagedSession,
            val tracks: List<SessionTrack>,
            val signature: Set<String>,
            val excluded: List<ExcludedTrack>,
            val resampledCount: Int,
            val truncatedCount: Int,
            val requiredBytes: Long,
            val availableBytes: Long,
        ) : StagedNext
        class Failed(val error: TransportError, val excluded: List<ExcludedTrack>) : StagedNext
    }

    /**
     * Monta a próxima na taxa [rate] da atual, com as mesmas regras da carga (formato, canais, limite
     * de faixas, orçamento medido agora, com a atual já ocupando memória). Não toca no motor.
     */
    private suspend fun stageNext(session: MultitrackSession, rate: Int): StagedNext {
        val excluded = mutableListOf<ExcludedTrack>()
        val planned = mutableListOf<PlannedTrack>()
        var staged: StagedSession? = null
        fun fail(error: TransportError): StagedNext {
            staged?.discard()
            return StagedNext.Failed(error, excluded.toList())
        }
        try {
            for (track in session.tracks) planTrack(track, excluded)?.let(planned::add)
            if (planned.isEmpty()) return fail(TransportError.NoPlayableTracks)
            if (planned.size > PlaybackPlanning.MAX_TRACKS) return fail(TransportError.TooManyTracks(PlaybackPlanning.MAX_TRACKS))
            val required = PlaybackPlanning.requiredBytes(planned.map { it.wav }, rate)
            val available = memoryBudget.availableBytes()
            if (required > available) return fail(TransportError.InsufficientMemory(required, available))
            staged = backend.stageSession(rate, available) ?: return fail(TransportError.InsufficientMemory(required, available))
            val loaded = mutableListOf<PlannedTrack>()
            for (item in planned) {
                when (val code = staged.addTrack(item.source, item.wav)) {
                    NativeStatus.OK -> loaded += item
                    NativeStatus.OUT_OF_MEMORY, NativeStatus.OVER_BUDGET ->
                        return fail(TransportError.InsufficientMemory(required, available))
                    NativeStatus.TOO_MANY_TRACKS -> return fail(TransportError.TooManyTracks(PlaybackPlanning.MAX_TRACKS))
                    NativeStatus.TOO_LARGE ->
                        excluded += ExcludedTrack(item.track.id, item.track.displayName, ExclusionReason.TooLarge)
                    NativeStatus.NOT_SEEKABLE ->
                        excluded += ExcludedTrack(item.track.id, item.track.displayName, ExclusionReason.NotSeekable)
                    else -> excluded += ExcludedTrack(item.track.id, item.track.displayName, ExclusionReason.DecodeFailed(code))
                }
            }
            if (loaded.isEmpty()) return fail(TransportError.NoPlayableTracks)
            return StagedNext.Ready(
                session = staged,
                tracks = loaded.map { it.track },
                signature = session.tracks.mapTo(mutableSetOf()) { it.sourceUri },
                excluded = excluded.toList(),
                resampledCount = loaded.count { it.wav.sampleRate != rate },
                truncatedCount = loaded.count { it.wav.truncated },
                requiredBytes = required,
                availableBytes = available,
            )
        } catch (unexpected: RuntimeException) {
            return fail(TransportError.LoadFailed(NativeStatus.INVALID))
        } finally {
            // O motor ficou com cópias próprias dos descritores; os originais podem ser fechados.
            planned.forEach { it.source.close() }
        }
    }

    override fun release() {
        pollJob?.cancel()
        scope.launch {
            mutex.withLock {
                if (!released) {
                    released = true
                    backend.release()
                    loadedTracks = emptyList()
                    _status.value = TransportStatus()
                }
            }
        }
    }

    /** Lê o relógio do mixer e trata fim da sessão, falhas e queda da saída. Chamado pelo polling. */
    internal suspend fun refresh() = command {
        if (_status.value.state != TransportState.Playing) return@command
        syncTransitionLocked()
        syncLoopLocked()
        val current = _status.value
        backend.readFailure()?.let { return@command handleReadFailure(it) }
        if (backend.consumeStreamError() != 0) {
            backend.pause()
            _status.value = current.copy(
                state = TransportState.Paused,
                positionFrames = backend.positionFrames(),
                buffering = false,
                error = TransportError.OutputDisconnected,
                fadeRemainingMs = null,
            )
            return@command
        }
        if (backend.consumeFadeCompleted()) {
            // Fade de performance chegou ao silêncio: para e volta ao início (som já zerado, sem espera).
            backend.stop()
            _status.value = current.copy(state = TransportState.Stopped, positionFrames = 0, buffering = false, fadeRemainingMs = null)
            return@command
        }
        if (backend.consumeFinished()) {
            backend.stop()
            // Com avanço automático, "Finished" (e não "Stopped") mantém foco e serviço durante a troca.
            val state = if (continueAtEnd) TransportState.Finished else TransportState.Stopped
            _status.value = current.copy(state = state, positionFrames = 0, buffering = false, fadeRemainingMs = null)
            return@command
        }
        val logical = backend.positionFrames()
        // Suavização: tocando, a posição exibida só anda para frente e nunca passa da lógica.
        // Busca e play reiniciam a referência (presentedFrames = posição pedida).
        val presented = maxOf(current.presentedFrames, backend.presentedPositionFrames()).coerceAtMost(logical)
        _status.value = current.copy(
            positionFrames = logical,
            presentedFrames = presented,
            outputLatency = backend.outputLatency(),
            buffering = backend.isBuffering(),
            underruns = backend.underrunCount(),
            fadeRemainingMs = current.fadeRemainingMs?.let { backend.fadeRemainingMs().takeIf { it >= 0 } },
        )
        readMetersLocked()
    }

    /** Picos desde a leitura anterior, com o índice do motor traduzido para o id da faixa. */
    private fun readMetersLocked() {
        meterBuffer.fill(0f)
        val count = backend.readMeters(meterBuffer).coerceAtMost(MAX_METERED_TRACKS)
        val tracks = HashMap<String, Float>(count)
        for (index in 0 until count) {
            loadedTracks.getOrNull(index)?.let { tracks[it.id] = meterBuffer[1 + index] }
        }
        _meters.value = MeterLevels(master = meterBuffer[0], tracks = tracks)
    }

    /**
     * Uma faixa deixou de poder ser lida (arquivo removido, falha de E/S). Em vez de seguir com essa
     * faixa em silêncio, para tudo e descarrega: o próximo play recarrega a sessão e mostra o motivo.
     */
    private fun handleReadFailure(failure: ReadFailure) {
        stopPolling()
        val name = loadedTracks.getOrNull(failure.trackIndex)?.displayName
        backend.pause()
        backend.unload()  // Na transição, libera as duas músicas (mesmo tratamento de hoje).
        val signature = _status.value.loadedSignature
        loadedTracks = emptyList()
        armedNext = null
        _status.value = TransportStatus(
            state = TransportState.Error,
            loadedSignature = signature,
            error = TransportError.ReadFailed(name),
        )
    }

    private suspend fun command(block: suspend () -> Unit) {
        mutex.withLock {
            withContext(dispatcher) {
                if (!released) block()
            }
        }
    }

    private fun startPolling() {
        if (!autoPoll) return
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive) {
                delay(pollIntervalMs)
                refresh()
                if (_status.value.state != TransportState.Playing) break
            }
            _meters.value = MeterLevels.Silent
        }
    }

    private fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
        _meters.value = MeterLevels.Silent
    }

    private class PlannedTrack(val track: SessionTrack, val source: OpenedAudioSource, val wav: WavInfo)

    private suspend fun loadLocked(session: MultitrackSession) {
        stopPolling()
        backend.stop()
        loadedTracks = emptyList()
        val signature = session.tracks.mapTo(mutableSetOf()) { it.sourceUri }
        _status.value = TransportStatus(state = TransportState.Loading, loadedSignature = signature)

        val excluded = mutableListOf<ExcludedTrack>()
        val planned = mutableListOf<PlannedTrack>()
        var staged: StagedSession? = null

        fun fail(error: TransportError) {
            staged?.discard()
            staged = null
            backend.unload()
            loadedTracks = emptyList()
            _status.value = TransportStatus(
                state = TransportState.Error,
                loadedSignature = signature,
                excluded = excluded.toList(),
                error = error,
            )
        }

        try {
            for (track in session.tracks) {
                currentCoroutineContext().ensureActive()
                planTrack(track, excluded)?.let(planned::add)
            }
            if (planned.isEmpty()) return fail(TransportError.NoPlayableTracks)
            if (planned.size > PlaybackPlanning.MAX_TRACKS) return fail(TransportError.TooManyTracks(PlaybackPlanning.MAX_TRACKS))

            val sampleRate = PlaybackPlanning.sessionSampleRate(planned.map { it.wav.sampleRate })
            val required = PlaybackPlanning.requiredBytes(planned.map { it.wav }, sampleRate)
            // Libera a sessão anterior antes de medir e alocar a nova.
            backend.unload()
            val available = memoryBudget.availableBytes()
            if (required > available) return fail(TransportError.InsufficientMemory(required, available))

            // O motor confere de novo, faixa a faixa, contra o mesmo orçamento agregado.
            staged = backend.stageSession(sampleRate, available)
                ?: return fail(TransportError.InsufficientMemory(required, available))

            val loaded = mutableListOf<PlannedTrack>()
            for (item in planned) {
                currentCoroutineContext().ensureActive()
                when (val code = staged!!.addTrack(item.source, item.wav)) {
                    NativeStatus.OK -> loaded += item
                    NativeStatus.OUT_OF_MEMORY, NativeStatus.OVER_BUDGET ->
                        return fail(TransportError.InsufficientMemory(required, available))
                    NativeStatus.TOO_MANY_TRACKS -> return fail(TransportError.TooManyTracks(PlaybackPlanning.MAX_TRACKS))
                    NativeStatus.TOO_LARGE ->
                        excluded += ExcludedTrack(item.track.id, item.track.displayName, ExclusionReason.TooLarge)
                    NativeStatus.NOT_SEEKABLE ->
                        excluded += ExcludedTrack(item.track.id, item.track.displayName, ExclusionReason.NotSeekable)
                    else -> excluded += ExcludedTrack(item.track.id, item.track.displayName, ExclusionReason.DecodeFailed(code))
                }
            }
            if (loaded.isEmpty()) return fail(TransportError.NoPlayableTracks)

            val commitCode = backend.commit(staged!!)
            staged = null
            when (commitCode) {
                NativeStatus.OK -> Unit
                NativeStatus.OUT_OF_MEMORY, NativeStatus.OVER_BUDGET ->
                    return fail(TransportError.InsufficientMemory(required, available))
                else -> return fail(TransportError.LoadFailed(commitCode))
            }
            loadedTracks = loaded.map { it.track }
            // A sessão nova começa sem mixagem nem trecho no motor: aplica os da música antes do play.
            applyMixLocked()
            trim = session.trim
            val trimNow = applyTrimLocked(sampleRate, backend.totalFrames())
            transpose = session.transpose
            transposeFixed = session.transposeFixedIds
            applyTransposeLocked()
            splitLeft = session.splitLeftIds
            applySplitLocked()

            // Só fica "Pronto" quando o começo de todas as faixas já foi lido.
            val ready = backend.awaitReady(LOAD_TIMEOUT_MS)
            if (ready != NativeStatus.OK) {
                val failure = backend.readFailure()
                val name = failure?.let { loadedTracks.getOrNull(it.trackIndex)?.displayName }
                return fail(if (failure != null) TransportError.ReadFailed(name) else TransportError.LoadFailed(ready))
            }

            _status.value = TransportStatus(
                state = TransportState.Ready,
                totalFrames = backend.totalFrames(),
                sampleRate = sampleRate,
                positionFrames = backend.positionFrames(),
                playStartFrames = trimNow[0],
                playEndFrames = trimNow[1],
                loadedSignature = signature,
                excluded = excluded.toList(),
                resampledCount = loaded.count { it.wav.sampleRate != sampleRate },
                truncatedCount = loaded.count { it.wav.truncated },
            )
        } catch (cancelled: CancellationException) {
            staged?.discard()
            backend.unload()
            loadedTracks = emptyList()
            _status.value = TransportStatus()
            throw cancelled
        } catch (unexpected: RuntimeException) {
            // Falha inesperada (ex.: erro de JNI): libera a sessão montada e informa, sem derrubar o app.
            fail(TransportError.LoadFailed(NativeStatus.INVALID))
        } finally {
            // O motor ficou com cópias próprias dos descritores; os originais podem ser fechados.
            planned.forEach { it.source.close() }
        }
    }

    private suspend fun planTrack(track: SessionTrack, excluded: MutableList<ExcludedTrack>): PlannedTrack? {
        fun exclude(reason: ExclusionReason): PlannedTrack? {
            excluded += ExcludedTrack(track.id, track.displayName, reason)
            return null
        }

        // Tocada direto (sem cópia WAV): MP3 em streaming; outros formatos, decodificados na memória.
        if (track.decodesDirect) {
            return when (val decoded = directDecoder.decode(track.sourceUri, track.format, memoryBudget)) {
                is DirectDecode.Ready -> if (decoded.wav.channels > PlaybackPlanning.MAX_CHANNELS) {
                    decoded.source.close()
                    exclude(ExclusionReason.UnsupportedChannels(decoded.wav.channels))
                } else {
                    PlannedTrack(track, decoded.source, decoded.wav)
                }
                is DirectDecode.Failed -> exclude(ExclusionReason.DirectFailed(decoded.reason))
                is DirectDecode.NoMemory -> exclude(ExclusionReason.DirectNoMemory(decoded.neededBytes))
            }
        }

        // Outro formato: toca a cópia WAV (Etapa 4.19); sem cópia ainda, fica de fora.
        val uri = track.playUri ?: return exclude(ExclusionReason.NotWav(track.format.label))
        val source = opener.open(uri) ?: return exclude(ExclusionReason.Unreadable)
        return when (val parsed = WavParser.parse(source.reader, source.sizeBytes)) {
            is WavParseResult.Failure -> {
                source.close()
                exclude(ExclusionReason.InvalidWav(parsed.error))
            }
            is WavParseResult.Success -> {
                if (parsed.info.channels > PlaybackPlanning.MAX_CHANNELS) {
                    source.close()
                    exclude(ExclusionReason.UnsupportedChannels(parsed.info.channels))
                } else {
                    PlannedTrack(track, source, parsed.info)
                }
            }
        }
    }

    private companion object {
        /** Ler 0,5 s de até 32 faixas pelo armazenamento do aparelho. */
        const val LOAD_TIMEOUT_MS = 15_000
        const val SEEK_TIMEOUT_MS = 10_000
        /** Faixas com medidor (o mixer nativo acompanha até 64; MixerCore::kMaxMixTracks). */
        const val MAX_METERED_TRACKS = 64
        /** Vozes da contagem que o motor guarda (MetronomeBank::kMaxVoices). */
        const val METRONOME_VOICES = 12
    }
}
