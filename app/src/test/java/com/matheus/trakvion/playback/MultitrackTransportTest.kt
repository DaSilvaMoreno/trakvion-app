package com.matheus.trakvion.playback

import com.matheus.trakvion.audio.AudioFormat
import com.matheus.trakvion.audio.wav.ByteReader
import com.matheus.trakvion.audio.wav.WavError
import com.matheus.trakvion.audio.wav.WavInfo
import com.matheus.trakvion.session.MultitrackSession
import com.matheus.trakvion.session.SessionTrack
import com.matheus.trakvion.testing.pcmWav
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultitrackTransportTest {

    /** Motor falso: guarda o que foi carregado e permite simular posição, fim e erros de saída. */
    private class FakeBackend : AudioEngineBackend {
        val stagedTracks = mutableListOf<WavInfo>()
        var stagedRate = 0
        var addTrackCodes = ArrayDeque<Int>()
        var playCodes = ArrayDeque<Int>()
        var commitCode = NativeStatus.OK
        var stagingAvailable = true
        var discarded = 0
        var released = false
        var playCalls = 0
        var stopCalls = 0
        var playing = false
        var position = 0L
        var total = 0L
        var finished = false
        var streamError = 0
        var stagedBudget = 0L
        var addTrackFailure: RuntimeException? = null

        override fun stageSession(sampleRate: Int, budgetBytes: Long): StagedSession? {
            if (!stagingAvailable) return null
            stagedRate = sampleRate
            stagedBudget = budgetBytes
            stagedTracks.clear()
            return object : StagedSession {
                override fun addTrack(source: OpenedAudioSource, wav: WavInfo): Int {
                    addTrackFailure?.let { throw it }
                    val code = addTrackCodes.removeFirstOrNull() ?: NativeStatus.OK
                    if (code == NativeStatus.OK) stagedTracks += wav
                    return code
                }
                override fun discard() { discarded++ }
            }
        }

        override fun commit(staged: StagedSession): Int {
            if (commitCode == NativeStatus.OK) {
                total = stagedTracks.maxOf { PlaybackPlanning.resampledFrames(it.frameCount, it.sampleRate, stagedRate) }
                position = 0
            }
            return commitCode
        }

        override fun play(): Int {
            playCalls++
            val code = playCodes.removeFirstOrNull() ?: NativeStatus.OK
            playing = code == NativeStatus.OK
            return code
        }
        override fun pause(): Int { playing = false; return NativeStatus.OK }
        override fun stop(): Int {
            endTransitionFor(stopping = true)
            loopOn = false  // Stop desliga o loop (e o salto, que usa o mesmo lugar).
            jumpOn = false
            loopExitingNow = false
            playing = false; position = 0; stopCalls++; return NativeStatus.OK
        }
        override fun unload() { transition = TransitionState.None; playing = false; total = 0; position = 0; unloadCalls++ }
        override fun positionFrames() = position
        override fun totalFrames() = total
        override fun consumeFinished() = finished.also { finished = false }
        override fun consumeStreamError() = streamError.also { streamError = 0 }
        override fun release() { released = true }

        // Streaming
        var seeks = mutableListOf<Long>()
        var seekCode = NativeStatus.OK
        var readyCodes = ArrayDeque<Int>()
        var awaitCalls = 0
        var buffering = false
        var underruns = 0
        var failure: ReadFailure? = null
        var unloadCalls = 0

        override fun seek(frame: Long): Int {
            endTransitionFor(stopping = false)
            if (seekCode == NativeStatus.OK) {
                seeks += frame
                position = frame.coerceIn(0, total)
            }
            return seekCode
        }
        override fun awaitReady(timeoutMs: Int): Int {
            awaitCalls++
            return readyCodes.removeFirstOrNull() ?: if (failure != null) failure!!.code else NativeStatus.OK
        }
        var presented: Long? = null  // Nulo: igual à posição lógica.
        var latency = OutputLatency(40f, fromTimestamp = true)
        override fun presentedPositionFrames() = presented ?: position
        override fun outputLatency() = latency
        override fun isBuffering() = buffering
        override fun underrunCount() = underruns
        override fun readFailure() = failure

        // Crossfade (Etapa 4.4): imita o motor (armar, entrar, zerar a anterior, liberar).
        var preparedNext: Pair<Long, Long>? = null
        var preparedTracks: List<WavInfo> = emptyList()
        var prepareCode = NativeStatus.OK
        var transition = TransitionState.None
        var nextCode = NativeStatus.TIMEOUT
        val nextTrackGains = mutableMapOf<Int, Float>()
        var nextTotal = 0L
        var started = false
        var remaining = -1L
        var retired = 0

        // Loop de seção (Etapa 4.6): imita as recusas do motor.
        var loopRegion: Pair<Long, Long>? = null
        var loopOn = false
        var loopExitingNow = false
        override fun setLoop(startFrame: Long, endFrame: Long): Int {
            if (total <= 0) return NativeStatus.NO_SESSION
            if (transition == TransitionState.Running || transition == TransitionState.Finished) return NativeStatus.BUSY
            if (startFrame < 0 || endFrame > total || endFrame - startFrame < stagedRate) return NativeStatus.INVALID_RANGE
            loopRegion = startFrame to endFrame
            loopOn = true
            return NativeStatus.OK
        }
        override fun clearLoop() { loopOn = false; if (!jumpDecidedNow) jumpOn = false }
        override fun loopEnabled() = loopOn
        override fun loopExiting() = !loopOn && loopExitingNow
        override fun loopWraps() = 0

        var jumpRequest: Pair<Long, Long>? = null
        var jumpOn = false
        /** Salto já decidido: cancelar não desarma. */
        var jumpDecidedNow = false
        override fun armJump(fromFrame: Long, toFrame: Long): Int {
            if (total <= 0) return NativeStatus.NO_SESSION
            if (transition == TransitionState.Running || transition == TransitionState.Finished) return NativeStatus.BUSY
            if (fromFrame <= 0 || fromFrame > total || toFrame < 0 || toFrame >= total) return NativeStatus.INVALID_RANGE
            jumpRequest = fromFrame to toFrame
            jumpOn = true
            loopOn = false  // Mesmo lugar do loop.
            return NativeStatus.OK
        }
        override fun jumpPending() = jumpOn

        /** Picos devolvidos pela próxima leitura dos medidores: Master e depois uma faixa por índice. */
        var meterPeaks = floatArrayOf()
        override fun readMeters(out: FloatArray): Int {
            meterPeaks.copyInto(out, endIndex = minOf(meterPeaks.size, out.size))
            return (meterPeaks.size - 1).coerceAtLeast(0)
        }

        override fun prepareNext(staged: StagedSession, startFrame: Long, lengthFrames: Long): Int {
            if (prepareCode != NativeStatus.OK) return prepareCode
            if (total <= 0) return NativeStatus.NO_SESSION
            if (transition == TransitionState.Running || transition == TransitionState.Finished) return NativeStatus.BUSY
            preparedNext = startFrame to lengthFrames
            preparedTracks = stagedTracks.toList()
            nextTotal = preparedTracks.maxOf { PlaybackPlanning.resampledFrames(it.frameCount, it.sampleRate, stagedRate) }
            nextTrackGains.clear()
            transition = TransitionState.Armed
            return NativeStatus.OK
        }
        /** O que o motor faz no frame de entrada: a próxima vira a principal. */
        fun startTransition() {
            check(transition == TransitionState.Armed)
            transition = TransitionState.Running
            started = true
            total = nextTotal
            position = 0
            remaining = preparedNext!!.second
        }
        /** A anterior chegou a zero. */
        fun finishTransition() {
            transition = TransitionState.Finished
            remaining = 0
        }
        override fun nextStatus() = if (transition == TransitionState.Armed) nextCode else NativeStatus.NO_SESSION
        override fun cancelNext() {
            if (transition == TransitionState.Armed) { transition = TransitionState.None; preparedNext = null }
        }
        override fun retireOutgoing(): Boolean {
            val outgoing = transition == TransitionState.Running || transition == TransitionState.Finished
            if (outgoing) { transition = TransitionState.None; retired++ }
            return outgoing
        }
        override fun transitionState() = transition
        override fun transitionRemainingFrames() = if (transition == TransitionState.Running) remaining else -1L
        override fun consumeTransitionStarted() = started.also { started = false }
        override fun setNextTrackGain(index: Int, gain: Float) { nextTrackGains[index] = gain }
        override fun setNextTrackPan(index: Int, pan: Float) { nextTrackPans[index] = pan }
        /** Stop e busca no motor: próxima armada descartada (stop) e anterior liberada (os dois). */
        fun endTransitionFor(stopping: Boolean) {
            when (transition) {
                TransitionState.Armed -> if (stopping) { transition = TransitionState.None; preparedNext = null }
                TransitionState.Running, TransitionState.Finished -> { transition = TransitionState.None; retired++ }
                TransitionState.None -> Unit
            }
        }

        // Mixer
        val trackGains = mutableMapOf<Int, Float>()
        val trackPans = mutableMapOf<Int, Float>()
        val nextTrackPans = mutableMapOf<Int, Float>()
        var appliedMaster = 1f
        var isMetronomeOn = false
        var currentMetronomeBpm = 120
        var currentMetronomeBeatsPerMeasure = 4
        var currentMetronomeGain = 0.8f
        var currentMetronomeAccent = true
        var currentMetronomeSoundType = 0
        override fun setTrackGain(index: Int, gain: Float) { trackGains[index] = gain }
        override fun setTrackPan(index: Int, pan: Float) { trackPans[index] = pan }
        override fun setMasterGain(gain: Float) { appliedMaster = gain }
        var metronomeOriginMs = 0.0
        var metronomeMode = 0
        var metronomeFreeRunning = false
        val metronomeVoices = mutableMapOf<Int, Int>()
        var metronomeSubdivisions = 1
        override fun setMetronome(enabled: Boolean, bpm: Double, beatsPerBar: Int, subdivisions: Int, originMs: Double, mode: Int, gain: Float) {
            isMetronomeOn = enabled
            metronomeSubdivisions = subdivisions
            currentMetronomeBpm = bpm.toInt()
            currentMetronomeBeatsPerMeasure = beatsPerBar
            metronomeOriginMs = originMs
            metronomeMode = mode
            currentMetronomeGain = gain
        }
        override fun setMetronomeClickKit(kit: Int) { currentMetronomeSoundType = kit }
        var appliedMetronomePan = 0f
        override fun setMetronomePan(pan: Float) { appliedMetronomePan = pan }
        var appliedTranspose = 0
        var appliedNextTranspose = 0
        val fixedTracks = mutableMapOf<Int, Boolean>()
        val nextFixedTracks = mutableMapOf<Int, Boolean>()
        override fun setTranspose(semitones: Int) { appliedTranspose = semitones }
        val outputDevices = mutableListOf<Int>()
        override fun setOutputDevice(deviceId: Int): Int { outputDevices += deviceId; return NativeStatus.OK }
        override fun outputDeviceId(): Int = outputDevices.lastOrNull() ?: 0
        var appliedSplitMode = false
        val splitTracks = mutableMapOf<Int, Boolean>()
        val nextSplitTracks = mutableMapOf<Int, Boolean>()
        override fun setSplitMode(on: Boolean) { appliedSplitMode = on }
        override fun setTrackSplitLeft(index: Int, left: Boolean) { splitTracks[index] = left }
        override fun setNextTrackSplitLeft(index: Int, left: Boolean) { nextSplitTracks[index] = left }
        override fun setNextTranspose(semitones: Int): Int { appliedNextTranspose = semitones; return NativeStatus.OK }
        override fun setTrackTransposeFixed(index: Int, fixed: Boolean) { fixedTracks[index] = fixed }
        override fun setNextTrackTransposeFixed(index: Int, fixed: Boolean) { nextFixedTracks[index] = fixed }
        val volumeFades = mutableListOf<Pair<Float, Int>>()
        override fun setVolumeFade(level: Float, ms: Int) { volumeFades += level to ms }
        override fun setMetronomeVoice(number: Int, samples: FloatArray?, sampleRate: Int) {
            if (samples == null) metronomeVoices.remove(number) else metronomeVoices[number] = samples.size
        }
        override fun setMetronomeFreeRunning(on: Boolean): Int { metronomeFreeRunning = on; return NativeStatus.OK }
        val trims = mutableListOf<List<Long>>()
        val nextTrims = mutableListOf<List<Long>>()
        override fun setTrim(startFrame: Long, endFrame: Long, fadeInFrames: Long, fadeOutFrames: Long): Int {
            trims += listOf(startFrame, endFrame, fadeInFrames, fadeOutFrames)
            return NativeStatus.OK
        }
        override fun setNextTrim(startFrame: Long, endFrame: Long, fadeInFrames: Long, fadeOutFrames: Long): Int {
            nextTrims += listOf(startFrame, endFrame, fadeInFrames, fadeOutFrames)
            return NativeStatus.OK
        }

        // Fade de performance
        var fadeRequests = mutableListOf<Int>()
        var fadeRemaining = -1
        var fadeCompleted = false
        override fun fadeOut(ms: Int): Int {
            if (!playing) return NativeStatus.NOT_PLAYING
            fadeRequests += ms
            fadeRemaining = ms
            return NativeStatus.OK
        }
        override fun fadeRemainingMs() = fadeRemaining
        override fun consumeFadeCompleted() = fadeCompleted.also { fadeCompleted = false }
    }

    /** Arquivos em memória; URIs ausentes não abrem. */
    private class FakeOpener(private val files: Map<String, ByteArray>) : AudioSourceOpener {
        var opened = 0
        var closed = 0

        override fun open(uri: String): OpenedAudioSource? {
            val bytes = files[uri] ?: return null
            opened++
            return object : OpenedAudioSource {
                override val sizeBytes = bytes.size.toLong()
                override val nativeFd = -1
                override val reader = ByteReader { offset, length ->
                    if (offset >= bytes.size) ByteArray(0)
                    else bytes.copyOfRange(offset.toInt(), minOf(bytes.size, offset.toInt() + length))
                }
                override fun close() { closed++ }
            }
        }
    }

    private fun track(name: String, format: AudioFormat = AudioFormat.WAV) =
        SessionTrack(id = name, sourceUri = "content://test/$name", displayName = name, format = format)

    private fun session(vararg tracks: SessionTrack) = MultitrackSession(id = "s", tracks = tracks.toList())

    private fun transport(
        files: Map<String, ByteArray>,
        backend: FakeBackend = FakeBackend(),
        memory: Long = Long.MAX_VALUE,
    ) = Triple(
        MultitrackTransport(
            backend, FakeOpener(files), { memory }, Dispatchers.Unconfined, autoPoll = false,
            planningDispatcher = Dispatchers.Unconfined,
        ),
        backend,
        files,
    )

    private val threeTracks = mapOf(
        "content://test/bateria" to pcmWav(channels = 2, sampleRate = 44_100, frames = 4_410),
        "content://test/baixo" to pcmWav(channels = 1, sampleRate = 44_100, frames = 8_820),
        "content://test/click" to pcmWav(channels = 1, sampleRate = 44_100, frames = 2_205, bits = 24),
    )

    @Test
    fun `carrega varias faixas WAV e fica pronto no inicio`() = runBlocking {
        val (transport, backend) = transport(threeTracks)

        transport.load(session(track("bateria"), track("baixo"), track("click")))

        val status = transport.status.value
        assertEquals(TransportState.Ready, status.state)
        assertEquals(3, backend.stagedTracks.size)
        assertEquals(44_100, status.sampleRate)
        assertEquals(8_820L, status.totalFrames)   // A sessão dura o mesmo que a faixa mais longa.
        assertEquals(200L, status.durationMs)
        assertEquals(0L, status.positionFrames)
        assertTrue(status.excluded.isEmpty())
        assertEquals(0, status.resampledCount)
    }

    @Test
    fun `fecha todos os arquivos abertos apos carregar`() = runBlocking {
        val opener = FakeOpener(threeTracks)
        val transport = MultitrackTransport(FakeBackend(), opener, { Long.MAX_VALUE }, Dispatchers.Unconfined, autoPoll = false)

        transport.load(session(track("bateria"), track("baixo"), track("click")))

        assertEquals(3, opener.opened)
        assertEquals(3, opener.closed)
    }

    @Test
    fun `faixas com taxas diferentes usam a taxa mais comum e sao convertidas`() = runBlocking {
        val files = mapOf(
            "content://test/a" to pcmWav(2, 48_000, 4_800),
            "content://test/b" to pcmWav(2, 48_000, 2_400),
            "content://test/c" to pcmWav(1, 44_100, 44_100),
        )
        val (transport, backend) = transport(files)

        transport.load(session(track("a"), track("b"), track("c")))

        val status = transport.status.value
        assertEquals(TransportState.Ready, status.state)
        assertEquals(48_000, backend.stagedRate)
        assertEquals(1, status.resampledCount)
        assertEquals(48_000L, status.totalFrames)
    }

    @Test
    fun `exclui faixas nao suportadas e toca as demais`() = runBlocking {
        val files = threeTracks + mapOf(
            "content://test/quatro" to pcmWav(channels = 4, sampleRate = 44_100, frames = 100),
            "content://test/adpcm" to pcmWav(channels = 1, sampleRate = 44_100, frames = 100, formatTag = 2),
            "content://test/guia" to ByteArray(10),
        )
        val (transport, backend) = transport(files)

        transport.load(
            session(
                track("bateria"),
                track("musica", AudioFormat.MP3),
                track("quatro"),
                track("adpcm"),
                track("sumiu"),
                track("baixo"),
            )
        )

        val status = transport.status.value
        assertEquals(TransportState.Ready, status.state)
        assertEquals(2, backend.stagedTracks.size)
        assertEquals(
            listOf(
                ExclusionReason.NotWav("MP3"),
                ExclusionReason.UnsupportedChannels(4),
                ExclusionReason.InvalidWav(WavError.UnsupportedFormatTag(2)),
                ExclusionReason.Unreadable,
            ),
            status.excluded.map { it.reason },
        )
        assertEquals(listOf("musica", "quatro", "adpcm", "sumiu"), status.excluded.map { it.displayName })
    }

    @Test
    fun `sem faixas tocaveis vira erro e play nao faz nada`() = runBlocking {
        val (transport, backend) = transport(emptyMap())

        transport.load(session(track("x", AudioFormat.FLAC)))
        transport.play()

        val status = transport.status.value
        assertEquals(TransportState.Error, status.state)
        assertEquals(TransportError.NoPlayableTracks, status.error)
        assertEquals(0, backend.playCalls)
    }

    @Test
    fun `memoria insuficiente e verificada antes de decodificar`() = runBlocking {
        val (transport, backend) = transport(threeTracks, memory = 1_000)

        transport.load(session(track("bateria"), track("baixo")))

        val error = transport.status.value.error as TransportError.InsufficientMemory
        assertEquals(1_000L, error.availableBytes)
        assertTrue(error.requiredBytes > 1_000)
        assertEquals(0, backend.stagedRate)
    }

    @Test
    fun `falta de memoria no motor descarta a sessao montada`() = runBlocking {
        val backend = FakeBackend().apply { addTrackCodes = ArrayDeque(listOf(NativeStatus.OK, NativeStatus.OUT_OF_MEMORY)) }
        val (transport) = transport(threeTracks, backend)

        transport.load(session(track("bateria"), track("baixo"), track("click")))

        assertTrue(transport.status.value.error is TransportError.InsufficientMemory)
        assertEquals(1, backend.discarded)
        assertFalse(transport.status.value.isLoaded)
    }

    @Test
    fun `erro de leitura de uma faixa exclui so ela`() = runBlocking {
        val backend = FakeBackend().apply { addTrackCodes = ArrayDeque(listOf(NativeStatus.READ_ERROR)) }
        val (transport) = transport(threeTracks, backend)

        transport.load(session(track("bateria"), track("baixo")))

        val status = transport.status.value
        assertEquals(TransportState.Ready, status.state)
        assertEquals(listOf(ExclusionReason.DecodeFailed(NativeStatus.READ_ERROR)), status.excluded.map { it.reason })
    }

    @Test
    fun `medidores trazem o pico de cada faixa pelo id e zeram ao parar`() = runBlocking {
        val (transport, backend) = transport(threeTracks)
        val bateria = track("bateria")
        val baixo = track("baixo")
        transport.load(session(bateria, baixo))
        transport.play()

        backend.meterPeaks = floatArrayOf(0.8f, 0.5f, 0.25f)
        transport.refresh()
        val levels = transport.meters.value
        assertEquals(0.8f, levels.master)
        assertEquals(mapOf(bateria.id to 0.5f, baixo.id to 0.25f), levels.tracks)

        transport.pause()
        assertEquals(MeterLevels.Silent, transport.meters.value)
    }

    @Test
    fun `play pausa e retoma do ponto pausado`() = runBlocking {
        val (transport, backend) = transport(threeTracks)
        transport.load(session(track("bateria"), track("baixo")))

        transport.play()
        assertEquals(TransportState.Playing, transport.status.value.state)
        backend.position = 3_000
        transport.refresh()
        assertEquals(3_000L, transport.status.value.positionFrames)

        transport.pause()
        assertEquals(TransportState.Paused, transport.status.value.state)
        assertEquals(3_000L, transport.status.value.positionFrames)
        assertFalse(backend.playing)

        transport.play()
        assertEquals(TransportState.Playing, transport.status.value.state)
        assertEquals(3_000L, transport.status.value.positionFrames)
        assertEquals(2, backend.playCalls)
    }

    @Test
    fun `stop volta ao inicio e permite tocar de novo`() = runBlocking {
        val (transport, backend) = transport(threeTracks)
        transport.load(session(track("bateria")))
        transport.play()
        backend.position = 2_000
        transport.refresh()

        transport.stop()
        assertEquals(TransportState.Stopped, transport.status.value.state)
        assertEquals(0L, transport.status.value.positionFrames)

        transport.play()
        assertEquals(TransportState.Playing, transport.status.value.state)
        assertEquals(0L, transport.status.value.positionFrames)
    }

    @Test
    fun `fim da sessao para e volta ao inicio`() = runBlocking {
        val (transport, backend) = transport(threeTracks)
        transport.load(session(track("baixo")))
        transport.play()

        backend.position = 8_820
        backend.finished = true
        transport.refresh()

        assertEquals(TransportState.Stopped, transport.status.value.state)
        assertEquals(0L, transport.status.value.positionFrames)
        assertEquals(1, backend.stopCalls - 1)  // Um stop do carregamento e um do fim.
    }

    @Test
    fun `queda da saida pausa e informa o erro`() = runBlocking {
        val (transport, backend) = transport(threeTracks)
        transport.load(session(track("bateria")))
        transport.play()
        backend.position = 1_000
        backend.streamError = -899  // oboe::Result::ErrorDisconnected

        transport.refresh()

        val status = transport.status.value
        assertEquals(TransportState.Paused, status.state)
        assertEquals(TransportError.OutputDisconnected, status.error)
        assertEquals(1_000L, status.positionFrames)

        transport.play()
        assertEquals(TransportState.Playing, transport.status.value.state)
        assertNull(transport.status.value.error)
    }

    @Test
    fun `falha ao abrir a saida mantem a sessao carregada para nova tentativa`() = runBlocking {
        val backend = FakeBackend().apply { playCodes = ArrayDeque(listOf(NativeStatus.OPEN_FAILED)) }
        val (transport) = transport(threeTracks, backend)
        transport.load(session(track("bateria")))

        transport.play()
        assertEquals(TransportState.Error, transport.status.value.state)
        assertEquals(TransportError.OutputUnavailable(NativeStatus.OPEN_FAILED), transport.status.value.error)
        assertTrue(transport.status.value.isLoaded)

        transport.play()
        assertEquals(TransportState.Playing, transport.status.value.state)
    }

    @Test
    fun `commit recusado vira erro de carregamento`() = runBlocking {
        val backend = FakeBackend().apply { commitCode = NativeStatus.NO_SESSION }
        val (transport) = transport(threeTracks, backend)

        transport.load(session(track("bateria")))

        assertEquals(TransportError.LoadFailed(NativeStatus.NO_SESSION), transport.status.value.error)
    }

    @Test
    fun `unload e release liberam o motor e ignoram comandos posteriores`() = runBlocking {
        val (transport, backend) = transport(threeTracks)
        transport.load(session(track("bateria")))

        transport.unload()
        assertEquals(TransportState.Idle, transport.status.value.state)
        assertFalse(transport.status.value.isLoaded)

        transport.release()
        assertTrue(backend.released)
        transport.load(session(track("bateria")))
        assertEquals(TransportState.Idle, transport.status.value.state)
    }

    @Test
    fun `orcamento de memoria e repassado ao motor`() = runBlocking {
        val (transport, backend) = transport(threeTracks, memory = 50_000_000)

        transport.load(session(track("bateria")))

        assertEquals(50_000_000L, backend.stagedBudget)
    }

    @Test
    fun `motor recusando por orcamento vira erro de memoria e descarta a sessao montada`() = runBlocking {
        val backend = FakeBackend().apply { addTrackCodes = ArrayDeque(listOf(NativeStatus.OK, NativeStatus.OVER_BUDGET)) }
        val (transport) = transport(threeTracks, backend)

        transport.load(session(track("bateria"), track("baixo")))

        assertTrue(transport.status.value.error is TransportError.InsufficientMemory)
        assertEquals(1, backend.discarded)
        assertFalse(transport.status.value.isLoaded)
    }

    @Test
    fun `faixa grande demais e excluida e as outras tocam`() = runBlocking {
        val backend = FakeBackend().apply { addTrackCodes = ArrayDeque(listOf(NativeStatus.TOO_LARGE)) }
        val (transport) = transport(threeTracks, backend)

        transport.load(session(track("bateria"), track("baixo")))

        val status = transport.status.value
        assertEquals(TransportState.Ready, status.state)
        assertEquals(listOf(ExclusionReason.TooLarge), status.excluded.map { it.reason })
    }

    @Test
    fun `falha inesperada no motor libera a sessao montada e os arquivos`() = runBlocking {
        val backend = FakeBackend().apply { addTrackFailure = IllegalStateException("falha simulada de JNI") }
        val opener = FakeOpener(threeTracks)
        val transport = MultitrackTransport(backend, opener, { Long.MAX_VALUE }, Dispatchers.Unconfined, autoPoll = false)

        transport.load(session(track("bateria"), track("baixo")))

        val status = transport.status.value
        assertEquals(TransportState.Error, status.state)
        assertEquals(TransportError.LoadFailed(NativeStatus.INVALID), status.error)
        assertEquals(1, backend.discarded)
        assertEquals(opener.opened, opener.closed)
        assertFalse(status.isLoaded)
    }

    @Test
    fun `assinatura registra as faixas carregadas`() = runBlocking {
        val (transport) = transport(threeTracks)

        transport.load(session(track("bateria"), track("baixo")))

        assertEquals(setOf("content://test/bateria", "content://test/baixo"), transport.status.value.loadedSignature)
    }

    // ---- Streaming (Etapa 3.3) ----

    @Test
    fun `so fica pronto depois que o motor prepara o inicio das faixas`() = runBlocking {
        val (transport, backend) = transport(threeTracks)

        transport.load(session(track("bateria"), track("baixo")))

        assertEquals(1, backend.awaitCalls)
        assertEquals(TransportState.Ready, transport.status.value.state)
    }

    @Test
    fun `preparacao que nao termina no prazo vira erro e descarrega`() = runBlocking {
        val backend = FakeBackend().apply { readyCodes = ArrayDeque(listOf(NativeStatus.TIMEOUT)) }
        val (transport) = transport(threeTracks, backend)

        transport.load(session(track("bateria")))

        assertEquals(TransportError.LoadFailed(NativeStatus.TIMEOUT), transport.status.value.error)
        assertFalse(transport.status.value.isLoaded)
        assertTrue(backend.unloadCalls > 0)
    }

    @Test
    fun `falha de leitura na preparacao identifica a faixa`() = runBlocking {
        val backend = FakeBackend().apply { failure = ReadFailure(NativeStatus.READ_ERROR, trackIndex = 1) }
        val (transport) = transport(threeTracks, backend)

        transport.load(session(track("bateria"), track("baixo"), track("click")))

        assertEquals(TransportError.ReadFailed("baixo"), transport.status.value.error)
        assertFalse(transport.status.value.isLoaded)
    }

    @Test
    fun `fonte sem leitura por posicao e excluida com motivo claro`() = runBlocking {
        val backend = FakeBackend().apply { addTrackCodes = ArrayDeque(listOf(NativeStatus.NOT_SEEKABLE)) }
        val (transport) = transport(threeTracks, backend)

        transport.load(session(track("bateria"), track("baixo")))

        val status = transport.status.value
        assertEquals(TransportState.Ready, status.state)
        assertEquals(listOf(ExclusionReason.NotSeekable), status.excluded.map { it.reason })
        assertEquals(listOf("bateria"), status.excluded.map { it.displayName })
    }

    @Test
    fun `sessao acima do limite de faixas nao chega ao motor`() = runBlocking {
        val files = (1..PlaybackPlanning.MAX_TRACKS + 1).associate { "content://test/f$it" to pcmWav(1, 44_100, 100) }
        val (transport, backend) = transport(files)

        transport.load(MultitrackSession(id = "s", tracks = (1..PlaybackPlanning.MAX_TRACKS + 1).map { track("f$it") }))

        assertEquals(TransportError.TooManyTracks(PlaybackPlanning.MAX_TRACKS), transport.status.value.error)
        assertEquals(0, backend.stagedRate)
    }

    @Test
    fun `commit acima do orcamento vira erro de memoria`() = runBlocking {
        val backend = FakeBackend().apply { commitCode = NativeStatus.OVER_BUDGET }
        val (transport) = transport(threeTracks, backend)

        transport.load(session(track("bateria")))

        assertTrue(transport.status.value.error is TransportError.InsufficientMemory)
    }

    @Test
    fun `busca tocando reposiciona e mostra preparacao sem parar`() = runBlocking {
        val (transport, backend) = transport(threeTracks)
        transport.load(session(track("baixo")))  // 8820 frames a 44,1 kHz = 200 ms
        transport.play()

        transport.seek(100)

        val status = transport.status.value
        assertEquals(listOf(4_410L), backend.seeks)
        assertEquals(TransportState.Playing, status.state)
        assertEquals(4_410L, status.positionFrames)
        assertTrue(status.buffering)
        assertEquals(0, backend.awaitCalls - 1)  // Tocando: não bloqueia esperando os dados.
    }

    @Test
    fun `busca pausada espera os dados e continua pausada`() = runBlocking {
        val (transport, backend) = transport(threeTracks)
        transport.load(session(track("baixo")))
        transport.play()
        transport.pause()

        transport.seek(150)

        val status = transport.status.value
        assertEquals(TransportState.Paused, status.state)
        assertEquals(6_615L, status.positionFrames)
        assertFalse(status.buffering)
        assertEquals(2, backend.awaitCalls)
    }

    @Test
    fun `busca com a sessao parada vai para pausado exceto no inicio`() = runBlocking {
        val (transport) = transport(threeTracks)
        transport.load(session(track("baixo")))

        transport.seek(0)
        assertEquals(TransportState.Ready, transport.status.value.state)

        transport.seek(50)
        assertEquals(TransportState.Paused, transport.status.value.state)
        assertEquals(2_205L, transport.status.value.positionFrames)

        transport.stop()
        transport.seek(100)
        assertEquals(TransportState.Paused, transport.status.value.state)
    }

    @Test
    fun `busca e limitada a duracao e ignorada sem sessao`() = runBlocking {
        val (transport, backend) = transport(threeTracks)
        transport.seek(1_000)
        assertTrue(backend.seeks.isEmpty())

        transport.load(session(track("baixo")))
        transport.seek(60_000)
        transport.seek(-500)

        assertEquals(listOf(8_820L, 0L), backend.seeks)
    }

    @Test
    fun `falha de leitura durante a reproducao descarrega e informa a faixa`() = runBlocking {
        val (transport, backend) = transport(threeTracks)
        transport.load(session(track("bateria"), track("baixo")))
        transport.play()
        backend.failure = ReadFailure(NativeStatus.READ_ERROR, trackIndex = 0)

        transport.refresh()

        val status = transport.status.value
        assertEquals(TransportState.Error, status.state)
        assertEquals(TransportError.ReadFailed("bateria"), status.error)
        assertFalse(status.isLoaded)
        assertFalse(backend.playing)
        assertTrue(backend.unloadCalls > 0)
    }

    @Test
    fun `tocando a tela mostra a posicao apresentada suavizada`() = runBlocking {
        val (transport, backend) = transport(threeTracks)
        transport.load(session(track("baixo")))
        transport.play()

        backend.position = 3_000
        backend.presented = 1_200   // O áudio ouvido está 1800 frames atrás do mixer.
        transport.refresh()
        assertEquals(3_000L, transport.status.value.positionFrames)
        assertEquals(1_200L, transport.status.value.displayFrames)
        assertEquals(OutputLatency(40f, true), transport.status.value.outputLatency)

        backend.presented = 1_100   // Oscilação para trás: ignorada.
        transport.refresh()
        assertEquals(1_200L, transport.status.value.displayFrames)

        backend.presented = 5_000   // Nunca à frente da posição lógica.
        transport.refresh()
        assertEquals(3_000L, transport.status.value.displayFrames)
    }

    @Test
    fun `pausa stop e busca mostram a posicao exata`() = runBlocking {
        val (transport, backend) = transport(threeTracks)
        transport.load(session(track("baixo")))
        transport.play()
        backend.position = 4_000
        backend.presented = 3_000
        transport.refresh()

        transport.pause()
        assertEquals(4_000L, transport.status.value.displayFrames)  // Pausado: onde o som parou.

        transport.play()
        transport.seek(50)                                           // Para trás, tocando.
        assertEquals(2_205L, transport.status.value.displayFrames)  // Alvo imediato, sem esperar o áudio.
        backend.presented = 4_000                                    // Áudio antigo ainda saindo.
        backend.position = 2_400
        transport.refresh()
        assertEquals(2_400L, transport.status.value.displayFrames)  // Nunca à frente da lógica.

        transport.stop()
        assertEquals(0L, transport.status.value.displayFrames)
    }

    @Test
    fun `polling mostra preparacao e faltas de dados`() = runBlocking {
        val (transport, backend) = transport(threeTracks)
        transport.load(session(track("bateria")))
        transport.play()
        backend.buffering = true
        backend.underruns = 2
        backend.position = 100

        transport.refresh()

        val status = transport.status.value
        assertTrue(status.buffering)
        assertEquals(2, status.underruns)
        assertEquals(100L, status.positionFrames)
    }

    // ---- Fade de performance (Etapa 3.6) ----

    @Test
    fun `fade so comeca tocando e o polling acompanha o tempo restante`() = runBlocking {
        val (transport, backend) = transport(threeTracks)
        transport.load(session(track("bateria")))

        transport.fadeOut(4_000)  // Pronto, sem tocar: nada acontece.
        assertTrue(backend.fadeRequests.isEmpty())
        assertNull(transport.status.value.fadeRemainingMs)

        transport.play()
        transport.fadeOut(4_000)
        assertEquals(listOf(4_000), backend.fadeRequests)
        assertEquals(4_000, transport.status.value.fadeRemainingMs)
        assertEquals(TransportState.Playing, transport.status.value.state)

        transport.fadeOut(2_000)  // Já em fade: ignora o segundo toque.
        assertEquals(listOf(4_000), backend.fadeRequests)

        backend.fadeRemaining = 1_500
        transport.refresh()
        assertEquals(1_500, transport.status.value.fadeRemainingMs)
    }

    @Test
    fun `fim do fade para e volta ao inicio`() = runBlocking {
        val (transport, backend) = transport(threeTracks)
        transport.load(session(track("bateria")))
        transport.play()
        backend.position = 3_000
        transport.fadeOut(2_000)
        val stopsBefore = backend.stopCalls  // A carga também chama stop.

        backend.playing = false  // O mixer parou sozinho ao zerar o som.
        backend.fadeCompleted = true
        transport.refresh()

        val status = transport.status.value
        assertEquals(TransportState.Stopped, status.state)
        assertEquals(0L, status.positionFrames)
        assertNull(status.fadeRemainingMs)
        assertEquals(stopsBefore + 1, backend.stopCalls)
    }

    @Test
    fun `stop pausa e busca durante o fade agem na hora e limpam o fade`() = runBlocking {
        val (transport, backend) = transport(threeTracks)
        transport.load(session(track("bateria")))

        transport.play()
        transport.fadeOut(8_000)
        transport.pause()
        assertEquals(TransportState.Paused, transport.status.value.state)
        assertNull(transport.status.value.fadeRemainingMs)

        transport.play()
        transport.fadeOut(8_000)
        transport.seek(1_000)
        assertEquals(TransportState.Playing, transport.status.value.state)
        assertNull(transport.status.value.fadeRemainingMs)

        transport.fadeOut(8_000)
        transport.stop()
        assertEquals(TransportState.Stopped, transport.status.value.state)
        assertNull(transport.status.value.fadeRemainingMs)
        assertEquals(3, backend.fadeRequests.size)
    }

    // ---- Mixer (Etapa 3.10) ----

    @Test
    fun `mixagem vai para o motor pelo indice da faixa carregada e e reaplicada a cada carga`() = runBlocking {
        val (transport, backend) = transport(threeTracks)
        // Pedida antes de carregar: aplicada assim que a sessão entra no motor.
        transport.setMix(mapOf("baixo" to 0.5f, "click" to 0f), masterGain = 0.8f)
        // MP3 é excluída: as WAV ficam com os índices 0 (bateria), 1 (baixo), 2 (click).
        transport.load(session(track("bateria"), track("musica", AudioFormat.MP3), track("baixo"), track("click")))

        assertEquals(mapOf(0 to 1f, 1 to 0.5f, 2 to 0f), backend.trackGains)
        assertEquals(0.8f, backend.appliedMaster)

        transport.play()
        transport.setMix(mapOf("bateria" to 2f), masterGain = 1f)  // Durante a reprodução.
        assertEquals(mapOf(0 to 2f, 1 to 1f, 2 to 1f), backend.trackGains)
        assertEquals(TransportState.Playing, transport.status.value.state)  // Não mexe no estado.
    }

    @Test
    fun `estado da transicao vem do codigo nativo`() {
        assertEquals(TransitionState.None, TransitionState.fromNative(0))
        assertEquals(TransitionState.Armed, TransitionState.fromNative(1))
        assertEquals(TransitionState.Running, TransitionState.fromNative(2))
        assertEquals(TransitionState.Finished, TransitionState.fromNative(3))
        assertEquals(TransitionState.None, TransitionState.fromNative(42))  // Desconhecido: nenhuma.
    }

    // ---- Crossfade (Etapa 4.4) ----

    private val twoSongs = mapOf(
        "content://test/a1" to pcmWav(channels = 2, sampleRate = 44_100, frames = 8_820),
        "content://test/a2" to pcmWav(channels = 1, sampleRate = 44_100, frames = 8_820),
        "content://test/b1" to pcmWav(channels = 2, sampleRate = 44_100, frames = 44_100),
        "content://test/b2" to pcmWav(channels = 1, sampleRate = 48_000, frames = 48_000),
        "content://test/vazio" to ByteArray(10),
    )
    private val songA = MultitrackSession(id = "A", tracks = listOf(track("a1"), track("a2")))
    private val songB = MultitrackSession(id = "B", tracks = listOf(track("b1"), track("b2")))
    private val signatureA = setOf("content://test/a1", "content://test/a2")
    private val signatureB = setOf("content://test/b1", "content://test/b2")

    private suspend fun playingA(
        backend: FakeBackend = FakeBackend(),
        memory: () -> Long = { Long.MAX_VALUE },
    ): Pair<MultitrackTransport, FakeBackend> {
        val transport = MultitrackTransport(
            backend, FakeOpener(twoSongs), MemoryBudget { memory() }, Dispatchers.Unconfined, autoPoll = false,
            planningDispatcher = Dispatchers.Unconfined,
        )
        transport.load(songA)
        transport.play()
        return transport to backend
    }

    @Test
    fun `prepara a proxima na taxa da atual sem descarregar nem parar`() = runBlocking {
        val (transport, backend) = playingA()

        val result = transport.prepareNext(songB, lengthMs = 100, trackGains = mapOf("b1" to 0.5f))

        assertEquals(PrepareNextResult.Armed, result)
        assertEquals(44_100, backend.stagedRate)  // Taxa da atual (b2 é de 48 kHz e será convertida).
        assertEquals(4_410L to 4_410L, backend.preparedNext)  // Entra a 100 ms do fim (8 820 frames).
        assertEquals(mapOf(0 to 0.5f, 1 to 1f), backend.nextTrackGains)
        val status = transport.status.value
        assertEquals(TransportState.Playing, status.state)
        assertEquals(signatureA, status.loadedSignature)  // A atual continua a carregada.
        assertEquals(TransitionStatus(TransitionPhase.Armed, signatureB), status.transition)
        assertEquals(1, backend.unloadCalls)  // Só o da carga da atual.
    }

    @Test
    fun `trecho tocado vai ao motor na carga e vale na busca stop e proxima`() = runBlocking {
        val backend = FakeBackend()
        val transport = MultitrackTransport(
            backend, FakeOpener(twoSongs), MemoryBudget { Long.MAX_VALUE }, Dispatchers.Unconfined, autoPoll = false,
            planningDispatcher = Dispatchers.Unconfined,
        )
        // A dura 200 ms (8 820 frames a 44,1 kHz): toca de 50 a 150 ms, com fades de 20 e 30 ms.
        val trimmedA = songA.copy(trim = com.matheus.trakvion.session.SongTrim(50, 150, 20, 30))
        transport.load(trimmedA)
        assertEquals(listOf(2_205L, 6_615L, 882L, 1_323L), backend.trims.last())
        var status = transport.status.value
        assertEquals(2_205L, status.playStartFrames)
        assertEquals(6_615L, status.endFrames)
        assertEquals(150L, status.playEndMs)
        assertEquals(200L, status.durationMs)  // O relógio continua com a duração do arquivo.

        transport.seek(0)
        assertEquals(2_205L, backend.seeks.last())  // Antes do começo: vai para o começo.
        transport.seek(190)
        assertEquals(6_615L, backend.seeks.last())  // Depois do fim: vai para o fim.
        transport.play()
        // A próxima entra 100 ms antes do fim do trecho (não do arquivo) e começa no começo do dela.
        val trimmedB = songB.copy(trim = com.matheus.trakvion.session.SongTrim(startMs = 500))
        assertEquals(PrepareNextResult.Armed, transport.prepareNext(trimmedB, 100, emptyMap()))
        assertEquals(2_205L to 4_410L, backend.preparedNext)
        assertEquals(listOf(22_050L, 0L, 0L, 0L), backend.nextTrims.last())

        transport.stop()
        assertEquals(2_205L, transport.status.value.positionFrames)  // Stop volta ao começo do trecho.

        transport.setTrim(com.matheus.trakvion.session.SongTrim())  // Restaurar: a música inteira.
        assertEquals(listOf(0L, 0L, 0L, 0L), backend.trims.last())
        status = transport.status.value
        assertEquals(0L, status.playStartFrames)
        assertEquals(8_820L, status.endFrames)
    }

    @Test
    fun `tom e faixas fixas vao ao motor na carga na hora e na proxima`() = runBlocking {
        val backend = FakeBackend()
        val transport = MultitrackTransport(
            backend, FakeOpener(twoSongs), MemoryBudget { Long.MAX_VALUE }, Dispatchers.Unconfined, autoPoll = false,
            planningDispatcher = Dispatchers.Unconfined,
        )
        val a = songA.withTranspose(2).withTrackTransposeFixed("a2", true)
        transport.load(a)
        assertEquals(2, backend.appliedTranspose)
        assertEquals(mapOf(0 to false, 1 to true), backend.fixedTracks)  // a1, a2 na ordem do motor.

        transport.setTranspose(-3, setOf("a1"))  // Botões: na hora.
        assertEquals(-3, backend.appliedTranspose)
        assertEquals(mapOf(0 to true, 1 to false), backend.fixedTracks)

        transport.play()
        val b = songB.withTranspose(5).withTrackTransposeFixed("b2", true)
        assertEquals(PrepareNextResult.Armed, transport.prepareNext(b, 100, emptyMap()))
        assertEquals(5, backend.appliedNextTranspose)
        assertEquals(mapOf(0 to false, 1 to true), backend.nextFixedTracks)
    }

    @Test
    fun `faixas do L vao ao motor na carga na hora e na proxima`() = runBlocking {
        val backend = FakeBackend()
        val transport = MultitrackTransport(
            backend, FakeOpener(twoSongs), MemoryBudget { Long.MAX_VALUE }, Dispatchers.Unconfined, autoPoll = false,
            planningDispatcher = Dispatchers.Unconfined,
        )
        transport.load(songA.withTrackSplitLeft("a2", true))
        assertEquals(mapOf(0 to false, 1 to true), backend.splitTracks)
        transport.setSplitMode(true)
        assertTrue(backend.appliedSplitMode)
        transport.setSplitTracks(setOf("a1"))
        assertEquals(mapOf(0 to true, 1 to false), backend.splitTracks)
        transport.play()
        transport.prepareNext(songB.withTrackSplitLeft("b1", true), 100, emptyMap())
        assertEquals(mapOf(0 to true, 1 to false), backend.nextSplitTracks)
    }

    @Test
    fun `saida escolhida vai ao motor mesmo sem musica`() = runBlocking {
        val (transport, backend) = transport(threeTracks)
        transport.setOutputDevice(69)
        transport.setOutputDevice(0)
        assertEquals(listOf(69, 0), backend.outputDevices)
    }

    @Test
    fun `fica pronta quando o motor termina de preparar`() = runBlocking {
        val (transport, backend) = playingA()
        transport.prepareNext(songB, 100, emptyMap())
        transport.refresh()
        assertEquals(false, transport.status.value.transition?.nextReady)

        backend.nextCode = NativeStatus.OK
        transport.refresh()

        assertEquals(true, transport.status.value.transition?.nextReady)
    }

    @Test
    fun `na transicao a proxima vira a carregada e a anterior e liberada ao zerar`() = runBlocking {
        val (transport, backend) = playingA()
        transport.prepareNext(songB, 100, mapOf("b2" to 0.25f))

        backend.startTransition()
        transport.refresh()

        val running = transport.status.value
        assertEquals(TransportState.Playing, running.state)  // Sem passar por outro estado.
        assertEquals(signatureB, running.loadedSignature)
        assertEquals(backend.nextTotal, running.totalFrames)
        assertEquals(1, running.resampledCount)  // b2 (48 kHz) na taxa da atual.
        assertEquals(TransitionPhase.Running, running.transition?.phase)
        assertEquals(100, running.transition?.remainingMs)
        // A mixagem por id passa a valer para as faixas da nova.
        transport.setMix(mapOf("b1" to 2f), masterGain = 1f)
        assertEquals(2f, backend.trackGains[0])

        backend.finishTransition()
        transport.refresh()

        assertEquals(1, backend.retired)
        assertNull(transport.status.value.transition)
        assertEquals(signatureB, transport.status.value.loadedSignature)
    }

    @Test
    fun `stop com proxima armada a descarta e a atual volta ao inicio`() = runBlocking {
        val (transport, backend) = playingA()
        transport.prepareNext(songB, 100, emptyMap())

        transport.stop()

        val status = transport.status.value
        assertEquals(TransportState.Stopped, status.state)
        assertEquals(signatureA, status.loadedSignature)
        assertNull(status.transition)
        assertNull(backend.preparedNext)
    }

    @Test
    fun `stop durante a transicao deixa a nova no inicio e libera a anterior`() = runBlocking {
        val (transport, backend) = playingA()
        transport.prepareNext(songB, 100, emptyMap())
        backend.startTransition()  // O polling ainda não viu: o stop sincroniza antes.

        transport.stop()

        val status = transport.status.value
        assertEquals(TransportState.Stopped, status.state)
        assertEquals(signatureB, status.loadedSignature)
        assertEquals(0L, status.positionFrames)
        assertNull(status.transition)
        assertEquals(1, backend.retired)
    }

    @Test
    fun `busca durante a transicao libera a anterior e vale para a nova`() = runBlocking {
        val (transport, backend) = playingA()
        transport.prepareNext(songB, 100, emptyMap())
        backend.startTransition()
        transport.refresh()

        transport.seek(500)

        assertEquals(1, backend.retired)
        assertNull(transport.status.value.transition)
        assertEquals(22_050L, backend.seeks.last())  // 500 ms na taxa da sessão (44,1 kHz).
        assertEquals(signatureB, transport.status.value.loadedSignature)
    }

    @Test
    fun `cancelar descarta a proxima armada`() = runBlocking {
        val (transport, backend) = playingA()
        transport.prepareNext(songB, 100, emptyMap())

        transport.cancelNext()

        assertNull(transport.status.value.transition)
        assertNull(backend.preparedNext)
        assertEquals(TransportState.Playing, transport.status.value.state)
    }

    @Test
    fun `erro de leitura da proxima armada a descarta sem mexer na atual`() = runBlocking {
        val (transport, backend) = playingA()
        transport.prepareNext(songB, 100, emptyMap())

        backend.nextCode = NativeStatus.READ_ERROR
        transport.refresh()

        assertNull(transport.status.value.transition)
        assertEquals(TransitionState.None, backend.transition)
        assertEquals(TransportState.Playing, transport.status.value.state)
        assertEquals(signatureA, transport.status.value.loadedSignature)
    }

    @Test
    fun `proxima sem faixa tocavel nem chega ao motor`() = runBlocking {
        val (transport, backend) = playingA()
        val broken = MultitrackSession(id = "X", tracks = listOf(track("vazio"), track("mp3", AudioFormat.MP3)))

        val result = transport.prepareNext(broken, 100, emptyMap())

        assertTrue(result is PrepareNextResult.Failed)
        result as PrepareNextResult.Failed
        assertEquals(TransportError.NoPlayableTracks, result.error)
        assertEquals(2, result.excluded.size)
        assertNull(backend.preparedNext)
        assertNull(transport.status.value.transition)
    }

    @Test
    fun `memoria insuficiente para a proxima e informada`() = runBlocking {
        var memory = Long.MAX_VALUE
        val (transport, backend) = playingA(memory = { memory })
        memory = 1_000  // A atual já ocupa a memória.

        val result = transport.prepareNext(songB, 100, emptyMap())

        assertTrue(result is PrepareNextResult.Failed)
        assertTrue((result as PrepareNextResult.Failed).error is TransportError.InsufficientMemory)
        assertNull(backend.preparedNext)
    }

    @Test
    fun `sem musica carregada ou durante a transicao a proxima nao e preparada`() = runBlocking {
        val idle = MultitrackTransport(
            FakeBackend(), FakeOpener(twoSongs), { Long.MAX_VALUE }, Dispatchers.Unconfined, autoPoll = false,
            planningDispatcher = Dispatchers.Unconfined,
        )
        assertEquals(PrepareNextResult.NoCurrent, idle.prepareNext(songB, 100, emptyMap()))

        val (transport, backend) = playingA()
        transport.prepareNext(songB, 100, emptyMap())
        backend.startTransition()
        transport.refresh()
        assertEquals(PrepareNextResult.Busy, transport.prepareNext(songA, 100, emptyMap()))
    }

    @Test
    fun `carga nova descarta a proxima armada`() = runBlocking {
        val (transport, backend) = playingA()
        transport.prepareNext(songB, 100, emptyMap())

        transport.load(songB)

        assertNull(transport.status.value.transition)
        assertEquals(TransitionState.None, backend.transition)
    }

    @Test
    fun `arquivos da proxima sao fechados depois de entregues ao motor`() = runBlocking {
        val opener = FakeOpener(twoSongs)
        val transport = MultitrackTransport(
            FakeBackend(), opener, { Long.MAX_VALUE }, Dispatchers.Unconfined, autoPoll = false,
            planningDispatcher = Dispatchers.Unconfined,
        )
        transport.load(songA)
        transport.play()

        transport.prepareNext(songB, 100, emptyMap())

        assertEquals(4, opener.opened)
        assertEquals(4, opener.closed)
    }

    // ---- Loop de seção (Etapa 4.6) ----

    @Test
    fun `loop liga o trecho em frames e aparece no status`() = runBlocking {
        val (transport, backend) = playingA()  // 8 820 frames a 44,1 kHz = 200 ms.
        // Música curta de teste: trecho de 1 s não cabe; com uma música maior, cabe.
        assertFalse(transport.setLoop(0, 100))
        assertNull(transport.status.value.loop)

        transport.load(songB)  // 1 s.
        transport.play()
        assertTrue(transport.setLoop(0, 1_000))
        assertEquals(0L to backend.total, backend.loopRegion)  // Fim na duração: até o último frame.
        assertEquals(LoopStatus(0, 1_000), transport.status.value.loop)
    }

    @Test
    fun `desligar com a volta decidida mostra saindo ate a ultima volta acabar`() = runBlocking {
        val (transport, backend) = playingA()
        transport.load(songB)
        transport.play()
        transport.setLoop(0, 1_000)

        backend.loopExitingNow = true
        transport.clearLoop()
        assertEquals(true, transport.status.value.loop?.exiting)

        backend.loopExitingNow = false  // A última volta terminou.
        transport.refresh()
        assertNull(transport.status.value.loop)
    }

    @Test
    fun `desligar antes da decisao some na hora e stop desliga`() = runBlocking {
        val (transport, backend) = playingA()
        transport.load(songB)
        transport.play()
        transport.setLoop(0, 1_000)
        transport.clearLoop()
        assertNull(transport.status.value.loop)

        transport.setLoop(0, 1_000)
        transport.stop()
        assertNull(transport.status.value.loop)
        assertFalse(backend.loopOn)
    }

    @Test
    fun `loop recusado durante a transicao`() = runBlocking {
        val (transport, backend) = playingA()
        transport.prepareNext(songB, 100, emptyMap())
        backend.startTransition()
        transport.refresh()

        assertFalse(transport.setLoop(0, 1_000))
        assertNull(transport.status.value.loop)
    }

    // ---- Salto natural de seção (Etapa 4.9) ----

    @Test
    fun `salto em frames aparece no status e some quando acontece`() = runBlocking {
        val (transport, backend) = playingA()
        transport.load(songB)  // 1 s a 48 kHz.
        transport.play()
        assertTrue(transport.setLoop(0, 1_000))

        assertTrue(transport.armJump(1_000, 250))
        assertEquals(backend.total to 12_000L, backend.jumpRequest)  // Saída no fim: o último frame.
        assertEquals(JumpStatus(1_000, 250), transport.status.value.jump)
        assertNull(transport.status.value.loop)  // O salto ocupa o lugar do loop.

        backend.jumpOn = false  // O motor fez o salto.
        transport.refresh()
        assertNull(transport.status.value.jump)
    }

    @Test
    fun `cancelar desarma e tarde demais fica decidido`() = runBlocking {
        val (transport, backend) = playingA()
        transport.load(songB)
        transport.play()
        transport.armJump(500, 0)
        transport.cancelJump()
        assertNull(transport.status.value.jump)
        assertFalse(backend.jumpOn)

        transport.armJump(500, 0)
        backend.jumpDecidedNow = true
        transport.cancelJump()
        assertEquals(true, transport.status.value.jump?.decided)
    }

    @Test
    fun `busca e stop desfazem o salto e transicao recusa`() = runBlocking {
        val (transport, backend) = playingA()
        transport.load(songB)
        transport.play()
        transport.armJump(500, 0)
        transport.seek(800)
        assertNull(transport.status.value.jump)
        assertFalse(backend.jumpOn)

        transport.armJump(500, 0)
        transport.stop()
        assertNull(transport.status.value.jump)

        transport.play()
        transport.prepareNext(songA, 100, emptyMap())
        backend.startTransition()
        transport.refresh()
        assertFalse(transport.armJump(500, 0))
    }

    // ---- Metrônomo (Etapa 4.12) ----

    @Test
    fun `vozes da contagem vao ao motor e as ausentes sao apagadas`() = runBlocking {
        val (transport, backend) = transport(threeTracks)
        transport.setMetronomeVoices(mapOf(1 to com.matheus.trakvion.metronome.VoiceClip(FloatArray(300), 22050)))
        assertEquals(mapOf(1 to 300), backend.metronomeVoices)
        transport.setMetronomeVoices(emptyMap())
        assertTrue(backend.metronomeVoices.isEmpty())
    }

    @Test
    fun `fade de volume e metronomo chegam ao motor`() = runBlocking {
        val (transport, backend) = transport(threeTracks)
        transport.setVolumeFade(0f, 4_000)
        transport.setVolumeFade(2f, -5)  // Limitados: nível 0 a 1, duração não negativa.
        assertEquals(listOf(0f to 4_000, 1f to 0), backend.volumeFades)

        transport.setMetronome(
            com.matheus.trakvion.metronome.MetronomeConfig(
                enabled = true, bpm = 128.0, beatsPerBar = 2, subdivisions = 3, originMs = 2_500,
                mode = com.matheus.trakvion.metronome.MetronomeMode.Count, clickKit = 3, volume = 0.6f, pan = -0.4f, freeRunning = true,
            ),
        )
        assertTrue(backend.isMetronomeOn && backend.metronomeFreeRunning)
        assertEquals(128, backend.currentMetronomeBpm)
        assertEquals(2, backend.currentMetronomeBeatsPerMeasure)
        assertEquals(3, backend.metronomeSubdivisions)
        assertEquals(2_500.0, backend.metronomeOriginMs, 0.0)
        assertEquals(1, backend.metronomeMode)
        assertEquals(3, backend.currentMetronomeSoundType)
        assertEquals(-0.4f, backend.appliedMetronomePan, 0f)
    }
}
