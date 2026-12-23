package com.matheus.trakvion.playback

import com.matheus.trakvion.audio.AudioFormat
import com.matheus.trakvion.audio.convert.TrackConverter
import com.matheus.trakvion.audio.convert.TrackConversionState
import com.matheus.trakvion.audio.convert.TrackConversion
import com.matheus.trakvion.audio.convert.NoTrackConverter
import com.matheus.trakvion.audio.AudioSourceReader
import com.matheus.trakvion.audio.ProbeResult
import com.matheus.trakvion.audio.SourceInspection
import com.matheus.trakvion.metronome.CountLanguage
import com.matheus.trakvion.metronome.MetronomeConfig
import com.matheus.trakvion.metronome.MetronomeMode
import com.matheus.trakvion.metronome.MetronomeSettings
import com.matheus.trakvion.metronome.VoiceClip
import com.matheus.trakvion.session.EndAction
import com.matheus.trakvion.session.MultitrackSession
import com.matheus.trakvion.session.FaderCurve
import com.matheus.trakvion.session.SectionKind
import com.matheus.trakvion.session.SessionMessage
import com.matheus.trakvion.session.SongDetails
import com.matheus.trakvion.session.SongTrim
import com.matheus.trakvion.session.TrackValidation
import com.matheus.trakvion.separation.SeparationState
import com.matheus.trakvion.separation.Stem
import com.matheus.trakvion.separation.StemSeparation
import com.matheus.trakvion.separation.StemSeparator
import com.matheus.trakvion.setlist.Setlist
import com.matheus.trakvion.setlist.SetlistLoad
import com.matheus.trakvion.setlist.SetlistStore
import com.matheus.trakvion.ui.session.SessionViewModel
import com.matheus.trakvion.analysis.AnalysisState
import com.matheus.trakvion.analysis.SectionSuggestion
import com.matheus.trakvion.analysis.StructureAnalysis
import com.matheus.trakvion.analysis.StructureAnalyzer
import com.matheus.trakvion.analysis.StructureResult
import com.matheus.trakvion.session.BeatGrid
import com.matheus.trakvion.session.SectionSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PlaybackControllerTest {

    private class FakeTransport : SessionTransport {
        val state = MutableStateFlow(TransportStatus())
        override val status: StateFlow<TransportStatus> = state
        var loads = 0
        var plays = 0
        var pauses = 0
        var stops = 0
        var unloads = 0
        var released = false

        /** Segura a carga até ser completado (para agir no meio da troca automática). */
        var loadGate: CompletableDeferred<Unit>? = null
        override suspend fun load(session: MultitrackSession) {
            loads++
            loadGate?.let {
                state.value = TransportStatus(state = TransportState.Loading)
                it.await()
            }
            state.value = TransportStatus(
                state = TransportState.Ready,
                totalFrames = loadFrames,
                sampleRate = 44_100,
                loadedSignature = session.tracks.mapTo(mutableSetOf()) { it.sourceUri },
            )
        }
        /** Duração das músicas carregadas (1 s: sempre perto do fim para o crossfade). */
        var loadFrames = 44_100L
        override suspend fun play() { plays++; state.value = state.value.copy(state = TransportState.Playing) }
        override suspend fun pause() { pauses++; state.value = state.value.copy(state = TransportState.Paused) }
        // O stop também descarta uma próxima armada (como o motor).
        override suspend fun stop() { stops++; state.value = state.value.copy(state = TransportState.Stopped, positionFrames = 0, transition = null, loop = null, jump = null) }
        val seeks = mutableListOf<Long>()
        override suspend fun seek(positionMs: Long) { seeks += positionMs }
        var lastMix: Triple<Map<String, Float>, Float, Map<String, Float>>? = null
        var mixCalls = 0
        override suspend fun setMix(
            trackGains: Map<String, Float>,
            masterGain: Float,
            trackPans: Map<String, Float>,
        ) {
            mixCalls++
            lastMix = Triple(trackGains, masterGain, trackPans)
        }
        val fades = mutableListOf<Int>()
        override suspend fun fadeOut(durationMs: Int) {
            if (state.value.state == TransportState.Playing) {
                fades += durationMs
                state.value = state.value.copy(fadeRemainingMs = durationMs)
            }
        }
        /** O que o transporte real faz quando o motor sinaliza o fim do fade. */
        fun completeFade() {
            state.value = state.value.copy(state = TransportState.Stopped, positionFrames = 0, fadeRemainingMs = null)
        }
        var continueAtEnd = false
        override suspend fun setContinueAtEnd(enabled: Boolean) { continueAtEnd = enabled }
        /** O que o transporte real faz quando o motor chega ao fim da música. */
        fun finish() {
            val end = if (continueAtEnd) TransportState.Finished else TransportState.Stopped
            state.value = state.value.copy(state = end, positionFrames = 0)
        }
        var metronome = MetronomeConfig()
        val metronomeVoiceSets = mutableListOf<Int>()
        override suspend fun setMetronome(config: MetronomeConfig) { metronome = config }
        val trims = mutableListOf<SongTrim>()
        override suspend fun setTrim(trim: SongTrim) { trims += trim }
        val transposes = mutableListOf<Pair<Int, Set<String>>>()
        override suspend fun setTranspose(semitones: Int, fixedTrackIds: Set<String>) { transposes += semitones to fixedTrackIds }
        override suspend fun setMetronomeVoices(clips: Map<Int, VoiceClip>) { metronomeVoiceSets += clips.size }
        val volumeFades = mutableListOf<Pair<Float, Int>>()
        override suspend fun setVolumeFade(level: Float, durationMs: Int) { volumeFades += level to durationMs }
        override suspend fun unload() { unloads++; state.value = TransportStatus() }
        override fun release() { released = true }
        // Crossfade (Etapa 4.4): imita o transporte (armar, desarmar, a próxima entrar).
        val prepared = mutableListOf<Triple<String, Int, Map<String, Float>>>()
        var prepareResult: PrepareNextResult = PrepareNextResult.Armed
        var cancels = 0
        override suspend fun prepareNext(
            next: MultitrackSession,
            lengthMs: Int,
            trackGains: Map<String, Float>,
            trackPans: Map<String, Float>,
        ): PrepareNextResult {
            prepared += Triple(next.id, lengthMs, trackGains)
            if (prepareResult == PrepareNextResult.Armed) {
                state.value = state.value.copy(transition = TransitionStatus(TransitionPhase.Armed, signature(next)))
            }
            return prepareResult
        }
        override suspend fun cancelNext() {
            cancels++
            if (state.value.transition?.phase == TransitionPhase.Armed) state.value = state.value.copy(transition = null)
        }
        /** O que o transporte real mostra quando a próxima entra: ela já é a música carregada. */
        fun enterTransition(song: MultitrackSession) {
            state.value = state.value.copy(
                loadedSignature = signature(song),
                positionFrames = 0,
                transition = TransitionStatus(TransitionPhase.Running, signature(song)),
            )
        }
        fun signature(song: MultitrackSession) = song.tracks.mapTo(mutableSetOf()) { it.sourceUri }

        // Loop de seção (Etapa 4.6).
        val loopRequests = mutableListOf<Pair<Long, Long>>()
        var loopClears = 0
        override suspend fun setLoop(startMs: Long, endMs: Long): Boolean {
            if (!state.value.isLoaded) return false
            loopRequests += startMs to endMs
            state.value = state.value.copy(loop = LoopStatus(startMs, endMs), jump = null)
            return true
        }
        override suspend fun clearLoop() {
            loopClears++
            state.value = state.value.copy(loop = null)
        }

        // Salto natural (Etapa 4.9).
        val jumps = mutableListOf<Pair<Long, Long>>()
        var jumpCancels = 0
        /** Cancelar chega tarde: o salto já está decidido e acontece. */
        var jumpDecided = false
        override suspend fun armJump(fromMs: Long, toMs: Long): Boolean {
            if (!state.value.isLoaded || state.value.transition?.phase == TransitionPhase.Running) return false
            jumps += fromMs to toMs
            state.value = state.value.copy(jump = JumpStatus(fromMs, toMs), loop = null)
            return true
        }
        override suspend fun cancelJump() {
            val jump = state.value.jump ?: return
            jumpCancels++
            state.value = state.value.copy(jump = if (jumpDecided) jump.copy(decided = true) else null)
        }
        /** O que o transporte mostra quando o salto acontece. */
        fun completeJump() { state.value = state.value.copy(jump = null) }
    }

    private class FakeFocus(var grant: Boolean = true) : AudioFocusGate {
        var requests = 0
        var abandons = 0
        var held = false
        lateinit var callback: (FocusChange) -> Unit
        override fun request(): Boolean {
            requests++
            held = grant
            return grant
        }
        override fun abandon() { abandons++; held = false }
        override fun setListener(listener: (FocusChange) -> Unit) { callback = listener }
    }

    private class FakeOutputs : OutputMonitor {
        lateinit var callback: (OutputEvent) -> Unit
        override fun setListener(listener: (OutputEvent) -> Unit) { callback = listener }
    }

    private class FakeReader : AudioSourceReader {
        val released = mutableListOf<String>()
        var keptOnStart: Set<String>? = null
        override suspend fun inspect(uri: String) =
            if (uri.endsWith(".mp3")) SourceInspection.Found(uri.substringAfterLast('/'), 1000L, "audio/mpeg")
            else SourceInspection.Found("${uri.substringAfterLast('/')}.wav", 1000L, "audio/wav")
        override suspend fun probe(uri: String) =
            if (uri.contains("apagado")) ProbeResult.Unreadable else ProbeResult.Decodable("audio/raw", 1000L, 44_100, 2)
        override fun persistReadAccess(uri: String) = true
        override fun releaseReadAccess(uri: String) { released += uri }
        override fun releaseReadAccessExcept(keep: Set<String>) { keptOnStart = keep }
    }

    /** Conversão que só termina quando o teste manda ([finish]). */
    private class FakeConverter : TrackConverter {
        private val pending = mutableMapOf<String, CompletableDeferred<TrackConversion>>()
        private val files = mutableSetOf<String>()
        val deleted = mutableListOf<String>()
        override suspend fun convert(trackId: String, sourceUri: String, onProgress: (Float) -> Unit): TrackConversion {
            onProgress(0.5f)
            val result = CompletableDeferred<TrackConversion>().also { pending[trackId] = it }.await()
            if (result is TrackConversion.Done) files += result.convertedUri
            return result
        }
        fun finish(trackId: String, result: TrackConversion = TrackConversion.Done("file:///copias/$trackId.wav")) {
            pending.remove(trackId)!!.complete(result)
        }
        override fun exists(convertedUri: String) = convertedUri in files
        override fun delete(convertedUri: String) { deleted += convertedUri; files -= convertedUri }
        override fun sizeOf(convertedUri: String): Long? = if (convertedUri in files) 42_000_000L else null
        var kept: Set<String>? = null
        override fun retainOnly(keep: Set<String>) { kept = keep }
    }

    /** Separação por IA que só termina quando o teste manda ([finish]). */
    private class FakeSeparator : StemSeparator {
        override val available = true
        private val pending = mutableMapOf<String, CompletableDeferred<StemSeparation>>()
        var progress: ((Float) -> Boolean)? = null
        val deleted = mutableListOf<String>()
        override suspend fun separate(trackId: String, sourceUri: String, format: AudioFormat, onProgress: (Float) -> Boolean): StemSeparation {
            progress = onProgress
            onProgress(0.25f)
            return CompletableDeferred<StemSeparation>().also { pending[trackId] = it }.await()
        }
        fun finish(trackId: String) = pending.remove(trackId)!!.complete(
            StemSeparation.Done(Stem.entries.map { "file:///stems/$trackId-${it.name.lowercase()}.wav" }, gpu = true)
        )
        override fun owns(uri: String) = uri.startsWith("file:///stems/")
        override fun delete(uri: String) { deleted += uri }
    }

    /** Devolve uma análise fixa e guarda os stems recebidos. */
    private class FakeAnalyzer(private val analysis: StructureAnalysis) : StructureAnalyzer {
        override val available = true
        var received: Map<Stem, String>? = null
        override suspend fun analyze(stems: Map<Stem, String>): StructureResult {
            received = stems
            return StructureResult.Done(analysis, gpu = true)
        }
    }

    private fun sampleAnalysis() = StructureAnalysis(
        bpm = 120, exactBpm = 120.2, beatsMs = (0 until 8).map { 500L * it + 250 }, downbeatsMs = listOf(250L, 2250L),
        beatsPerBar = 4, modelSegments = emptyList(),
        sections = listOf(
            SectionSuggestion(SectionKind.Intro, 0, 10_000, 0.9f, "intro"),
            SectionSuggestion(SectionKind.Verse, 10_000, 30_000, 0.7f, "verse", number = 1),
            SectionSuggestion(SectionKind.Chorus, 30_000, 50_000, 0.8f, "chorus"),
        ),
    )

    /** Devolve palavras fixas da voz guia e guarda o arquivo pedido. */
    private class FakeGuideReader(private val result: com.matheus.trakvion.guide.GuideResult) : com.matheus.trakvion.guide.GuideReader {
        override val available = true
        var received: String? = null
        override suspend fun read(audioUri: String): com.matheus.trakvion.guide.GuideResult {
            received = audioUri
            return result
        }
    }

    private fun guideWords() = com.matheus.trakvion.guide.GuideResult.Done(
        words = listOf(
            com.matheus.trakvion.guide.GuideWord("Verso.", 9_000, 9_600, 0.9f),
            com.matheus.trakvion.guide.GuideWord("Refrão.", 29_000, 29_700, 0.8f),
            com.matheus.trakvion.guide.GuideWord("Obrigado.", 40_000, 40_500, 0.3f),  // inventado no silêncio
            com.matheus.trakvion.guide.GuideWord("Final.", 49_000, 49_500, 0.9f),
        ),
        durationMs = 60_000, info = "pt",
    )

    private class FakeStore(var stored: SetlistLoad = SetlistLoad.Empty) : SetlistStore {
        var saves = 0
        var failSaves = false
        override fun load() = stored
        override fun save(setlist: Setlist) {
            if (failSaves) throw IOException("disco cheio")
            saves++
            stored = SetlistLoad.Loaded(setlist)
        }
    }

    private class Fixture(
        grant: Boolean = true,
        val store: FakeStore = FakeStore(),
        val reader: FakeReader = FakeReader(),
        persistedUriLimit: Int = 512,
        pickInitial: Boolean = true,
        val preferences: InMemoryPlaybackPreferences = InMemoryPlaybackPreferences(),
        converter: TrackConverter = NoTrackConverter,
        separator: StemSeparator = com.matheus.trakvion.separation.NoStemSeparator,
        analyzer: StructureAnalyzer = com.matheus.trakvion.analysis.NoStructureAnalyzer,
        guideReader: com.matheus.trakvion.guide.GuideReader = com.matheus.trakvion.guide.NoGuideReader,
    ) {
        val transport = FakeTransport()
        val focus = FakeFocus(grant)
        val outputs = FakeOutputs()
        var serviceStarts = 0
        val controller = PlaybackController(
            reader = reader,
            transport = transport,
            focus = focus,
            outputs = outputs,
            serviceHost = { serviceStarts++ },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            store = store,
            ioDispatcher = Dispatchers.Unconfined,
            persistedUriLimit = persistedUriLimit,
            preferences = preferences,
            converter = converter,
            separator = separator,
            analyzer = analyzer,
            guideReader = guideReader,
        )

        init {
            if (pickInitial) controller.onSourcesPicked(listOf("content://t/bateria", "content://t/baixo"))
        }

        val state get() = transport.state.value.state
        val setlist get() = controller.setlist.value
    }

    @Test
    fun `play pede o foco carrega toca e liga o servico`() {
        val f = Fixture()

        f.controller.onPlay()

        assertEquals(1, f.focus.requests)
        assertTrue(f.focus.held)
        assertEquals(1, f.transport.loads)
        assertEquals(TransportState.Playing, f.state)
        assertEquals(1, f.serviceStarts)
        assertNull(f.controller.interruption.value)
    }

    @Test
    fun `foco negado nao toca e informa`() {
        val f = Fixture(grant = false)

        f.controller.onPlay()

        assertEquals(0, f.transport.loads)
        assertEquals(0, f.transport.plays)
        assertEquals(0, f.serviceStarts)
        assertEquals(InterruptionReason.FocusDenied, f.controller.interruption.value?.reason)
    }

    @Test
    fun `perda temporaria pausa e o foco voltando nao retoma sozinho`() {
        val f = Fixture()
        f.controller.onPlay()

        f.focus.callback(FocusChange.LossTransient)
        assertEquals(TransportState.Paused, f.state)
        assertEquals(InterruptionReason.FocusLossTransient, f.controller.interruption.value?.reason)

        f.focus.callback(FocusChange.Gain)
        assertEquals(TransportState.Paused, f.state)
        assertEquals(1, f.transport.plays)
        assertEquals(InterruptionReason.FocusLossTransient, f.controller.interruption.value?.reason)

        f.controller.onPlay()  // Só o usuário volta a tocar.
        assertEquals(TransportState.Playing, f.state)
        assertNull(f.controller.interruption.value)
    }

    @Test
    fun `pausa do usuario durante a interrupcao vale e libera o foco`() {
        val f = Fixture()
        f.controller.onPlay()
        f.focus.callback(FocusChange.LossTransient)

        f.controller.onPause()
        f.focus.callback(FocusChange.Gain)

        assertEquals(TransportState.Paused, f.state)
        assertNull(f.controller.interruption.value)
        assertFalse(f.focus.held)
        assertEquals(1, f.transport.plays)
    }

    @Test
    fun `perda permanente pausa e libera o foco`() {
        val f = Fixture()
        f.controller.onPlay()

        f.focus.callback(FocusChange.Loss)

        assertEquals(TransportState.Paused, f.state)
        assertEquals(InterruptionReason.FocusLoss, f.controller.interruption.value?.reason)
        assertFalse(f.focus.held)
    }

    @Test
    fun `pedido de reducao de volume continua tocando`() {
        val f = Fixture()
        f.controller.onPlay()

        f.focus.callback(FocusChange.LossTransientCanDuck)

        assertEquals(TransportState.Playing, f.state)
        assertNull(f.controller.interruption.value)
    }

    @Test
    fun `fone desconectado pausa so se estiver tocando`() {
        val f = Fixture()
        f.outputs.callback(OutputEvent.BecomingNoisy)  // Parado: nada a fazer.
        assertNull(f.controller.interruption.value)

        f.controller.onPlay()
        f.outputs.callback(OutputEvent.BecomingNoisy)

        assertEquals(TransportState.Paused, f.state)
        assertEquals(InterruptionReason.HeadphonesDisconnected, f.controller.interruption.value?.reason)
    }

    @Test
    fun `saida conectada durante a interrupcao so atualiza o aviso`() {
        val f = Fixture()
        f.controller.onPlay()
        f.outputs.callback(OutputEvent.BecomingNoisy)

        f.outputs.callback(OutputEvent.OutputAdded)

        assertEquals(TransportState.Paused, f.state)
        assertTrue(f.controller.interruption.value!!.outputAvailable)
        assertEquals(1, f.transport.plays)
    }

    @Test
    fun `queda do stream vira interrupcao de saida`() {
        val f = Fixture()
        f.controller.onPlay()

        f.transport.state.value = f.transport.state.value.copy(
            state = TransportState.Paused,
            error = TransportError.OutputDisconnected,
        )

        assertEquals(InterruptionReason.OutputLost, f.controller.interruption.value?.reason)
    }

    @Test
    fun `stop e fim da sessao liberam o foco`() {
        val f = Fixture()
        f.controller.onPlay()
        f.controller.onStop()
        assertFalse(f.focus.held)

        f.controller.onPlay()
        assertTrue(f.focus.held)
        f.transport.state.value = f.transport.state.value.copy(state = TransportState.Stopped)  // Fim natural.
        assertFalse(f.focus.held)
    }

    @Test
    fun `telas compartilham a mesma sessao e o mesmo motor`() {
        val f = Fixture()
        val first = SessionViewModel(f.controller)
        first.onPlay()

        // Nova tela (por exemplo, ao voltar ao app): mesma sessão, mesmo transporte, sem recarregar.
        val second = SessionViewModel(f.controller)

        assertSame(first.transportStatus, second.transportStatus)
        assertEquals(2, second.uiState.value.session.trackCount)
        assertEquals(TransportState.Playing, second.transportStatus.value.state)
        assertEquals(1, f.transport.loads)
        assertFalse(f.transport.released)
    }

    // ---- Setlist (Etapa 3.5) ----

    /** Fixture com a música A (bateria, baixo) atual e B (guia) criada em seguida. */
    private fun twoSongs(store: FakeStore = FakeStore(), reader: FakeReader = FakeReader()): Fixture {
        val f = Fixture(store = store, reader = reader)
        f.controller.onNewSong(listOf("content://t/guia"))
        return f
    }

    private val Fixture.songA get() = setlist.songs[0].id
    private val Fixture.songB get() = setlist.songs[1].id

    @Test
    fun `nova musica entra na setlist sem trocar a atual e abre no editor`() {
        val f = twoSongs()

        assertEquals(2, f.setlist.songs.size)
        assertEquals(f.songA, f.setlist.currentId)
        assertEquals(f.songB, f.controller.session.value.session.id)
        assertEquals(1, f.controller.session.value.session.trackCount)
    }

    @Test
    fun `selecionar parado troca a musica e o play carrega a nova`() {
        val f = twoSongs()
        f.controller.onPlay()
        f.controller.onStop()

        f.controller.selectSong(f.songB)
        assertEquals(f.songB, f.setlist.currentId)
        assertEquals(TransportState.Idle, f.state)  // A anterior foi descarregada.

        f.controller.onPlay()
        assertEquals(TransportState.Playing, f.state)
        assertEquals(setOf("content://t/guia"), f.transport.state.value.loadedSignature)
        assertEquals(2, f.transport.loads)
    }

    @Test
    fun `selecionar tocando so marca a proxima e nao mexe no audio`() {
        val f = twoSongs()
        f.controller.onPlay()

        f.controller.selectSong(f.songB)

        assertEquals(TransportState.Playing, f.state)
        assertEquals(f.songA, f.setlist.currentId)
        assertEquals(f.songB, f.setlist.nextId)
        assertEquals(1, f.transport.loads)
        assertEquals(0, f.transport.unloads)
        assertEquals(0, f.transport.pauses + f.transport.stops)
    }

    @Test
    fun `stop e play tocam a proxima marcada`() {
        val f = twoSongs()
        f.controller.onPlay()
        f.controller.selectSong(f.songB)

        f.controller.onStop()
        f.controller.onPlay()

        assertEquals(f.songB, f.setlist.currentId)
        assertNull(f.setlist.nextId)
        assertEquals(TransportState.Playing, f.state)
        assertEquals(setOf("content://t/guia"), f.transport.state.value.loadedSignature)
    }

    @Test
    fun `pausa e play retomam a atual mesmo com proxima marcada`() {
        val f = twoSongs()
        f.controller.onPlay()
        f.controller.selectSong(f.songB)

        f.controller.onPause()
        f.controller.onPlay()

        assertEquals(f.songA, f.setlist.currentId)
        assertEquals(f.songB, f.setlist.nextId)
        assertEquals(1, f.transport.loads)
        assertEquals(TransportState.Playing, f.state)
    }

    @Test
    fun `musica atual nao e removida enquanto toca`() {
        val f = twoSongs()
        f.controller.onPlay()

        f.controller.removeSong(f.songA)
        assertEquals(2, f.setlist.songs.size)
        assertEquals(TransportState.Playing, f.state)

        f.controller.onStop()
        val removed = f.songA
        f.controller.removeSong(removed)
        assertEquals(1, f.setlist.songs.size)
        assertEquals(f.setlist.songs[0].id, f.setlist.currentId)
        assertEquals(TransportState.Idle, f.state)
    }

    @Test
    fun `editar outra musica durante a reproducao nao interrompe a atual`() {
        val f = twoSongs()
        f.controller.onPlay()

        f.controller.editSong(f.songB)
        f.controller.onSourcesPicked(listOf("content://t/teclado"))
        f.controller.removeTrack(f.setlist.songs[1].tracks[0].id)
        f.controller.renameSession("Final")

        assertEquals(TransportState.Playing, f.state)
        assertEquals(0, f.transport.unloads)
        assertEquals("Final", f.setlist.songs[1].name)
        assertEquals(listOf("teclado.wav"), f.setlist.songs[1].tracks.map { it.displayName })
    }

    @Test
    fun `permissao so e liberada quando nenhuma musica usa o arquivo`() {
        val f = Fixture()
        f.controller.onNewSong(listOf("content://t/bateria", "content://t/click"))  // Bateria em duas músicas.
        val songB = f.songB

        f.controller.editSong(f.songA)
        f.controller.clearSession()
        assertEquals(listOf("content://t/baixo"), f.reader.released)

        f.controller.removeSong(songB)
        assertEquals(setOf("content://t/baixo", "content://t/bateria", "content://t/click"), f.reader.released.toSet())
    }

    @Test
    fun `setlist e salva e volta igual ao reabrir`() {
        val store = FakeStore()
        val first = twoSongs(store = store)
        first.controller.renameSession("Abertura")
        first.controller.selectSong(first.songB)
        assertTrue(store.saves > 0)

        val reopened = Fixture(store = store, pickInitial = false)

        assertEquals(first.setlist.songs.map { it.id to it.name }, reopened.setlist.songs.map { it.id to it.name })
        assertEquals(first.songB, reopened.setlist.currentId)
        assertEquals(first.songB, reopened.controller.session.value.session.id)
        assertEquals(setOf("content://t/bateria", "content://t/baixo", "content://t/guia"), reopened.reader.keptOnStart)
    }

    @Test
    fun `ao reabrir faixas apagadas aparecem como ilegiveis`() {
        val store = FakeStore()
        val first = Fixture(store = store, pickInitial = false)
        first.controller.onNewSong(listOf("content://t/apagado-depois"))
        // Simula o arquivo que existia ao salvar: a validação salva era "decodable".
        val saved = (store.stored as SetlistLoad.Loaded).setlist
        store.stored = SetlistLoad.Loaded(
            saved.withSongUpdated(saved.songs[0].id) { s ->
                s.withTrackUpdated(s.tracks[0].id) { it.copy(validation = TrackValidation.Decodable) }
            }
        )

        val reopened = Fixture(store = store, pickInitial = false)

        assertEquals(TrackValidation.Unreadable, reopened.setlist.songs[0].tracks[0].validation)
    }

    @Test
    fun `setlist ilegivel abre vazia e avisa`() {
        val f = Fixture(store = FakeStore(SetlistLoad.Corrupted("setlist-ilegivel-1.json")), pickInitial = false)

        assertTrue(f.setlist.songs.isEmpty())
        assertEquals(SessionMessage.SetlistUnreadable("setlist-ilegivel-1.json"), f.controller.session.value.message)
    }

    @Test
    fun `falha ao gravar avisa sem perder o estado em memoria`() {
        val store = FakeStore().apply { failSaves = true }
        val f = Fixture(store = store)

        assertEquals(SessionMessage.SetlistSaveFailed, f.controller.session.value.message)
        assertEquals(2, f.setlist.songs[0].trackCount)
    }

    @Test
    fun `aviso perto do limite de permissoes`() {
        val f = Fixture(persistedUriLimit = 4)  // 2 arquivos: abaixo de 90 %.
        assertNotEquals(SessionMessage.PermissionLimitNear(2, 4), f.controller.session.value.message)

        f.controller.onNewSong(listOf("content://t/guia", "content://t/click"))

        assertEquals(SessionMessage.PermissionLimitNear(4, 4), f.controller.session.value.message)
    }

    // ---- Fade de performance (Etapa 3.6) ----

    @Test
    fun `fade usa a duracao escolhida e ela fica salva`() {
        val prefs = InMemoryPlaybackPreferences(fadeDurationMs = 8_000)
        val f = Fixture(preferences = prefs)
        assertEquals(8_000, f.controller.fadeDurationMs.value)
        f.controller.onPlay()

        f.controller.setFadeDuration(2_000)
        f.controller.setFadeDuration(3_000)  // Fora das opções: ignorado.
        f.controller.onFadeOut()

        assertEquals(listOf(2_000), f.transport.fades)
        assertEquals(2_000, prefs.fadeDurationMs)
        assertEquals(2_000, f.controller.fadeDurationMs.value)
    }

    @Test
    fun `fim do fade para volta ao inicio e libera o foco`() {
        val f = Fixture()
        f.controller.onPlay()
        f.controller.onFadeOut()
        assertTrue(f.focus.held)

        f.transport.completeFade()

        assertEquals(TransportState.Stopped, f.state)
        assertFalse(f.focus.held)
        assertNull(f.controller.interruption.value)
    }

    @Test
    fun `depois do fade o play toca a proxima marcada`() {
        val f = twoSongs()
        f.controller.onPlay()
        f.controller.selectSong(f.songB)
        f.controller.onFadeOut()
        f.transport.completeFade()

        f.controller.onPlay()

        assertEquals(f.songB, f.setlist.currentId)
        assertEquals(TransportState.Playing, f.state)
        assertEquals(setOf("content://t/guia"), f.transport.state.value.loadedSignature)
    }

    @Test
    fun `fade parado nao faz nada`() {
        val f = Fixture()
        f.controller.onFadeOut()
        assertTrue(f.transport.fades.isEmpty())
    }

    // ---- Tom, BPM e compasso (Etapa 3.8) ----

    @Test
    fun `detalhes vao para a musica em edicao e sao salvos`() {
        val store = FakeStore()
        val f = twoSongs(store = store)  // Editor aberto na música B.

        f.controller.updateSongDetails(SongDetails(key = "Ab", bpm = 75, timeSignature = "4/4"))

        assertEquals(SongDetails("Ab", 75, "4/4"), f.setlist.songs[1].details)
        assertEquals(SongDetails(), f.setlist.songs[0].details)
        val saved = (store.stored as SetlistLoad.Loaded).setlist
        assertEquals(SongDetails("Ab", 75, "4/4"), saved.songs[1].details)
        assertEquals(TransportState.Idle, f.state)  // Não mexe no áudio.
    }

    // ---- Capa do card (Etapa 4.10) ----

    @Test
    fun `capa vai para a musica em edicao e devolve a anterior para apagar`() {
        val store = FakeStore()
        val f = twoSongs(store = store)  // Editor aberto na música B.

        assertNull(f.controller.setSongCover("um.jpg"))
        assertEquals("um.jpg", f.setlist.songs[1].cover)
        assertNull(f.setlist.songs[0].cover)
        assertEquals("um.jpg", f.controller.setSongCover("dois.jpg"))
        assertEquals("dois.jpg", (store.stored as SetlistLoad.Loaded).setlist.songs[1].cover)
        assertEquals("dois.jpg", f.controller.setSongCover(null))
        assertNull(f.setlist.songs[1].cover)
        assertEquals(TransportState.Idle, f.state)  // Não mexe no áudio.
    }

    // ---- Seções (Etapa 3.9) ----

    /** Música A tocando, com a posição ouvida em [ms] (44,1 kHz no transporte falso). */
    private fun Fixture.playingAt(ms: Long) {
        controller.onPlay()
        transport.state.value = transport.state.value.copy(presentedFrames = ms * 44_100 / 1000, positionFrames = ms * 44_100 / 1000)
    }

    private val Fixture.sections get() = setlist.current!!.sections

    @Test
    fun `marca na posicao que se ouve e so com a musica carregada`() {
        val f = Fixture()
        assertNull(f.controller.currentSectionPosition())  // Ainda não carregada.

        f.playingAt(500)
        val position = f.controller.currentSectionPosition()!!
        assertEquals(500L, position)
        f.controller.addSection(position, SectionKind.Intro)
        f.controller.addSection(300, SectionKind.Verse)  // Verso sem número: V1.
        f.controller.addSection(800, SectionKind.Verse)  // Próximo: V2.

        assertEquals(listOf(300L, 500L, 800L), f.sections.map { it.startMs })
        assertEquals(listOf("V1", "I", "V2"), f.sections.map { it.shortLabel })
        assertEquals(TransportState.Playing, f.state)
        assertTrue(f.transport.seeks.isEmpty())  // Marcar não mexe no áudio.
    }

    @Test
    fun `toque no marcador pausado salta na hora para o inicio da secao`() {
        val f = Fixture()
        f.playingAt(900)
        f.controller.addSection(250, SectionKind.Chorus)
        f.controller.onPause()

        f.controller.jumpToSection(f.sections[0].id)

        assertEquals(listOf(250L), f.transport.seeks)
        assertTrue(f.transport.jumps.isEmpty())
    }

    // ---- Salto natural de seção (Etapa 4.9) ----

    @Test
    fun `tocando o marcador arma o salto no fim da secao atual`() {
        val f = loopFixture()
        f.playingAt(1_000)  // Na Intro (0 a 4 s).

        f.controller.jumpToSection(f.sectionId(9_500))

        assertEquals(listOf(4_000L to 9_500L), f.transport.jumps)
        assertTrue(f.transport.seeks.isEmpty())  // Nada de busca: a música segue até o fim da seção.
        assertEquals(f.sectionId(9_500), f.controller.jumpSectionId.value)
    }

    @Test
    fun `na ultima secao o salto sai do fim da musica`() {
        val f = loopFixture()
        f.playingAt(9_700)

        f.controller.jumpToSection(f.sectionId(4_000))

        assertEquals(listOf(10_000L to 4_000L), f.transport.jumps)
    }

    @Test
    fun `tocar de novo no destino cancela e outro marcador troca o destino`() {
        val f = loopFixture()
        f.playingAt(1_000)
        f.controller.jumpToSection(f.sectionId(9_500))

        f.controller.jumpToSection(f.sectionId(0))
        assertEquals(4_000L to 0L, f.transport.jumps.last())
        assertEquals(f.sectionId(0), f.controller.jumpSectionId.value)

        f.controller.jumpToSection(f.sectionId(0))
        assertEquals(1, f.transport.jumpCancels)
        assertNull(f.controller.jumpSectionId.value)
        assertNull(f.transport.status.value.jump)
    }

    @Test
    fun `cancelar tarde demais mantem o salto ate ele acontecer`() {
        val f = loopFixture()
        f.playingAt(3_500)
        f.controller.jumpToSection(f.sectionId(0))
        f.transport.jumpDecided = true

        f.controller.jumpToSection(f.sectionId(0))
        assertEquals(f.sectionId(0), f.controller.jumpSectionId.value)

        f.transport.completeJump()
        assertNull(f.controller.jumpSectionId.value)
    }

    @Test
    fun `o salto substitui o loop e o loop substitui o salto`() {
        val f = loopFixture()
        f.playingAt(1_000)
        f.controller.toggleLoop(f.sectionId(0))

        f.controller.jumpToSection(f.sectionId(4_000))
        assertNull(f.controller.loopSectionId.value)
        assertEquals(f.sectionId(4_000), f.controller.jumpSectionId.value)

        f.controller.toggleLoop(f.sectionId(0))
        assertNull(f.controller.jumpSectionId.value)
        assertEquals(f.sectionId(0), f.controller.loopSectionId.value)
    }

    @Test
    fun `stop e mover o destino cancelam o salto`() {
        val f = loopFixture()
        f.playingAt(1_000)
        f.controller.jumpToSection(f.sectionId(9_500))
        f.controller.nudgeSection(f.sectionId(9_500), -500)
        assertNull(f.controller.jumpSectionId.value)
        assertEquals(1, f.transport.jumpCancels)

        f.controller.jumpToSection(f.sectionId(9_000))
        f.controller.onStop()
        assertNull(f.controller.jumpSectionId.value)
    }

    @Test
    fun `com BPM o salto chega na fase da batida perto do marcador`() {
        val f = loopFixture()
        f.controller.editSong(f.setlist.currentId!!)
        f.controller.updateSongDetails(SongDetails(bpm = 70))  // Batida de 857 ms.
        f.playingAt(1_000)  // Intro: sai em 4 s.

        f.controller.jumpToSection(f.sectionId(9_500))

        // 5,5 s ≈ 6,42 batidas → 6 batidas: chega em 9,143 s (o marcador continua sendo o destino).
        assertEquals(listOf(4_000L to 9_143L), f.transport.jumps)
        assertEquals(f.sectionId(9_500), f.controller.jumpSectionId.value)
    }

    @Test
    fun `durante o crossfade o marcador busca na hora`() {
        val f = loopFixture()
        f.playingAt(1_000)
        f.transport.state.value = f.transport.state.value.copy(
            transition = TransitionStatus(TransitionPhase.Running, f.transport.state.value.loadedSignature),
        )

        f.controller.jumpToSection(f.sectionId(4_000))

        assertEquals(listOf(4_000L), f.transport.seeks)
        assertTrue(f.transport.jumps.isEmpty())
    }

    @Test
    fun `salto sem a musica carregada nao faz nada`() {
        val store = FakeStore()
        val first = Fixture(store = store)
        first.playingAt(100)
        first.controller.addSection(100, SectionKind.Bridge)

        val reopened = Fixture(store = store, pickInitial = false)  // Transporte vazio.
        reopened.controller.jumpToSection(reopened.sections[0].id)

        assertTrue(reopened.transport.seeks.isEmpty())
        assertEquals(SectionKind.Bridge, reopened.sections[0].kind)  // A seção foi salva.
    }

    @Test
    fun `editar mover ajustar e apagar`() {
        val f = Fixture()
        f.playingAt(200)
        f.controller.addSection(200, SectionKind.Intro)
        val id = f.sections[0].id

        f.controller.updateSection(id, SectionKind.Custom, null, "  Tag  ")
        assertEquals("Tag", f.sections[0].customName)
        f.controller.updateSection(id, SectionKind.Custom, null, "nome comprido demais")
        assertEquals("Tag", f.sections[0].customName)  // Inválido: mantém.

        f.controller.nudgeSection(id, -500)
        assertEquals(0L, f.sections[0].startMs)  // Não passa do início.
        f.controller.nudgeSection(id, 500)
        assertEquals(500L, f.sections[0].startMs)
        f.controller.nudgeSection(id, 5_000)
        assertEquals(1_000L, f.sections[0].startMs)  // Nem da duração (1 s no transporte falso).

        f.transport.state.value = f.transport.state.value.copy(presentedFrames = 44_100 * 3 / 10)
        f.controller.moveSectionToCurrentPosition(id)
        assertEquals(300L, f.sections[0].startMs)

        f.controller.removeSection(id)
        assertTrue(f.sections.isEmpty())
    }

    @Test
    fun `secoes ficam na musica atual`() {
        val f = twoSongs()  // A atual, B em edição.
        f.playingAt(100)
        f.controller.addSection(100, SectionKind.Intro)
        assertEquals(1, f.setlist.songs[0].sections.size)
        assertTrue(f.setlist.songs[1].sections.isEmpty())
    }

    // ---- Mixer (Etapa 3.10) ----

    private val Fixture.tracks get() = setlist.current!!.tracks
    private fun Fixture.trackId(i: Int) = tracks[i].id

    @Test
    fun `fader salva ao soltar e manda o ganho ao motor`() {
        val store = FakeStore()
        val f = Fixture(store = store)
        f.controller.onPlay()

        f.controller.previewTrackFader(f.trackId(0), 0.375f)  // −30 dB, ainda arrastando.
        val (previewGains, _) = f.transport.lastMix!!
        assertEquals(FaderCurve.toGain(0.375f), previewGains[f.trackId(0)]!!, 1e-6f)
        assertEquals(FaderCurve.UNITY, f.tracks[0].mix.fader)  // Arrasto não grava.

        f.controller.setTrackFader(f.trackId(0), 0.375f)
        assertEquals(0.375f, f.tracks[0].mix.fader)
        val saved = (store.stored as SetlistLoad.Loaded).setlist
        assertEquals(0.375f, saved.current!!.tracks[0].mix.fader)
        assertEquals(TransportState.Playing, f.state)
    }

    @Test
    fun `mudo e solo`() {
        val f = Fixture()
        f.controller.onPlay()
        val a = f.trackId(0)
        val b = f.trackId(1)

        f.controller.toggleMute(a)
        assertEquals(mapOf(a to 0f, b to 1f), f.transport.lastMix!!.first)

        f.controller.toggleSolo(a)  // Solo vence o mudo da própria faixa e cala as outras.
        assertEquals(mapOf(a to 1f, b to 0f), f.transport.lastMix!!.first)

        f.controller.toggleSolo(a)
        f.controller.toggleMute(a)
        assertEquals(mapOf(a to 1f, b to 1f), f.transport.lastMix!!.first)
    }

    // ---- Buses no editor (Etapa 4.11) ----

    @Test
    fun `buses no editor criar renomear ligar faixa e apagar`() {
        val store = FakeStore()
        val f = Fixture(store = store)
        f.controller.onPlay()
        f.controller.editSong(f.setlist.currentId!!)

        assertTrue(f.controller.addBus("Bateria"))
        assertFalse(f.controller.addBus("   "))
        val busId = f.setlist.current!!.buses.single().id
        f.controller.renameBus(busId, "Batera")
        assertEquals("Batera", f.setlist.current!!.buses.single().name)

        val calls = f.transport.mixCalls
        f.controller.setTrackBus(f.trackId(0), busId)
        assertEquals(busId, f.tracks[0].busId)
        assertEquals(calls + 1, f.transport.mixCalls)  // Música atual: a mixagem vai ao motor na hora.
        assertEquals(busId, (store.stored as SetlistLoad.Loaded).setlist.current!!.tracks[0].busId)

        f.controller.removeBus(busId)
        assertTrue(f.setlist.current!!.buses.isEmpty())
        assertNull(f.tracks[0].busId)  // A faixa fica sem bus.
        assertEquals(calls + 2, f.transport.mixCalls)
        assertEquals(TransportState.Playing, f.state)  // Nada para.
    }

    @Test
    fun `bus em musica que nao e a atual nao mexe no motor`() {
        val f = twoSongs()  // A atual, B em edição.
        f.controller.addBus("Vozes")
        val busId = f.setlist.songs[1].buses.single().id
        val calls = f.transport.mixCalls

        f.controller.setTrackBus(f.setlist.songs[1].tracks[0].id, busId)

        assertEquals(busId, f.setlist.songs[1].tracks[0].busId)
        assertTrue(f.setlist.songs[0].buses.isEmpty())
        assertEquals(calls, f.transport.mixCalls)
    }

    @Test
    fun `master global e lembrado e aplicado antes da carga`() {
        val prefs = InMemoryPlaybackPreferences(masterFader = 0.5f)
        val f = Fixture(preferences = prefs)
        assertEquals(0.5f, f.controller.masterFader.value)

        f.controller.setMasterFader(FaderCurve.fromDb(-6f))
        assertEquals(FaderCurve.fromDb(-6f), prefs.masterFader)

        f.controller.onPlay()
        assertEquals(FaderCurve.toGain(FaderCurve.fromDb(-6f)), f.transport.lastMix!!.second, 1e-5f)
        assertTrue(f.transport.mixCalls >= 2)
    }

    @Test
    fun `musica nova toca com a propria mixagem`() {
        val f = twoSongs()
        f.controller.onPlay()
        f.controller.selectSong(f.songB)  // Marca a próxima.
        f.controller.onStop()

        val guia = f.setlist.songs[1].tracks[0].id
        // Mixagem salva na B (editada antes, por exemplo).
        f.controller.selectSong(f.songB)
        f.controller.toggleMute(guia)
        f.controller.onPlay()

        assertEquals(mapOf(guia to 0f), f.transport.lastMix!!.first)
    }

    // ---- Avanço automático (Etapa 4.2) ----

    private fun Fixture.continueAtEnd(songId: String) {
        controller.editSong(songId)
        controller.setEndAction(EndAction.Continue)
    }

    @Test
    fun `fim com seguir toca a seguinte sem soltar o foco`() {
        val f = twoSongs()
        f.continueAtEnd(f.songA)
        assertTrue(f.transport.continueAtEnd)
        f.controller.onPlay()
        val abandons = f.focus.abandons

        f.transport.finish()

        assertEquals(f.songB, f.setlist.currentId)
        assertNull(f.setlist.nextId)  // B é a última.
        assertEquals(TransportState.Playing, f.state)
        assertEquals(setOf("content://t/guia"), f.transport.state.value.loadedSignature)
        assertEquals(abandons, f.focus.abandons)
        assertTrue(f.focus.held)
        assertFalse(f.controller.switching.value)
        assertNull(f.controller.interruption.value)
        assertFalse(f.transport.continueAtEnd)  // B continua com o padrão (parar).
    }

    @Test
    fun `seguir vai para a proxima marcada e a marcacao passa para a seguinte a ela`() {
        val f = twoSongs()
        f.controller.onNewSong(listOf("content://t/click"))  // C
        f.controller.onNewSong(listOf("content://t/pad"))  // D
        val (a, _, c, d) = f.setlist.songs.map { it.id }
        f.continueAtEnd(a)
        f.controller.onPlay()
        f.controller.selectSong(c)  // Marcada durante a reprodução.

        f.transport.finish()

        assertEquals(c, f.setlist.currentId)
        assertEquals(d, f.setlist.nextId)
        assertEquals(TransportState.Playing, f.state)
    }

    @Test
    fun `marcada toca no fim mesmo com seguir desligado`() {
        val f = twoSongs()  // A com "parar" (padrão).
        f.controller.onPlay()
        f.controller.selectSong(f.songB)  // Marca B durante a reprodução.
        assertTrue(f.transport.continueAtEnd)

        f.transport.finish()

        assertEquals(f.songB, f.setlist.currentId)
        assertEquals(TransportState.Playing, f.state)
        assertTrue(f.focus.held)
    }

    @Test
    fun `desmarcar antes do fim volta a parar`() {
        val f = twoSongs()
        f.controller.onPlay()
        f.controller.selectSong(f.songB)
        f.controller.selectSong(f.songB)  // Desmarca.
        assertFalse(f.transport.continueAtEnd)

        f.transport.finish()

        assertEquals(TransportState.Stopped, f.state)
        assertEquals(f.songA, f.setlist.currentId)
        assertFalse(f.focus.held)
    }

    @Test
    fun `fim com parar continua parando como antes`() {
        val f = twoSongs()
        f.controller.onPlay()

        f.transport.finish()

        assertEquals(TransportState.Stopped, f.state)
        assertEquals(f.songA, f.setlist.currentId)
        assertFalse(f.focus.held)
        assertNull(f.controller.interruption.value)
        assertEquals(1, f.transport.loads)
    }

    @Test
    fun `ultima musica com seguir para e avisa o fim da setlist`() {
        val f = Fixture()
        f.continueAtEnd(f.setlist.currentId!!)
        f.controller.onPlay()

        f.transport.finish()

        assertEquals(TransportState.Stopped, f.state)
        assertFalse(f.focus.held)
        assertEquals(InterruptionReason.SetlistEnded, f.controller.interruption.value?.reason)
        assertEquals(1, f.transport.loads)
    }

    @Test
    fun `proxima sem faixa tocavel para e avisa sem pular`() {
        val f = Fixture()
        f.controller.onNewSong(listOf("content://t/apagado"))  // Ilegível.
        f.continueAtEnd(f.songA)
        f.controller.onPlay()

        f.transport.finish()

        assertEquals(TransportState.Stopped, f.state)
        assertEquals(f.songA, f.setlist.currentId)
        assertEquals(InterruptionReason.NextUnplayable, f.controller.interruption.value?.reason)
        assertFalse(f.focus.held)
    }

    @Test
    fun `stop durante a troca deixa a proxima carregada sem tocar`() {
        val f = twoSongs()
        f.continueAtEnd(f.songA)
        f.controller.onPlay()
        val gate = CompletableDeferred<Unit>()
        f.transport.loadGate = gate

        f.transport.finish()
        assertTrue(f.controller.switching.value)
        f.controller.onStop()
        gate.complete(Unit)

        assertEquals(f.songB, f.setlist.currentId)
        assertEquals(TransportState.Ready, f.state)
        assertEquals(1, f.transport.plays)
        assertFalse(f.focus.held)
        assertFalse(f.controller.switching.value)
    }

    @Test
    fun `interrupcao durante a troca nao deixa a proxima comecar`() {
        val f = twoSongs()
        f.continueAtEnd(f.songA)
        f.controller.onPlay()
        val gate = CompletableDeferred<Unit>()
        f.transport.loadGate = gate

        f.transport.finish()
        f.focus.callback(FocusChange.LossTransient)
        gate.complete(Unit)

        assertEquals(TransportState.Ready, f.state)
        assertEquals(1, f.transport.plays)
        assertEquals(InterruptionReason.FocusLossTransient, f.controller.interruption.value?.reason)
        assertFalse(f.focus.held)
    }

    @Test
    fun `fade com seguir nunca avanca`() {
        val f = twoSongs()
        f.continueAtEnd(f.songA)
        f.controller.onPlay()
        f.controller.onFadeOut()

        f.transport.completeFade()

        assertEquals(TransportState.Stopped, f.state)
        assertEquals(f.songA, f.setlist.currentId)
        assertEquals(1, f.transport.loads)
    }

    // ---- Crossfade (Etapa 4.4) ----

    private fun crossfadeSongs(crossfadeMs: Int = 5_000): Fixture {
        val f = twoSongs()
        f.controller.onNewSong(listOf("content://t/click"))  // C
        f.controller.setCrossfade(crossfadeMs)
        return f
    }

    private val Fixture.songC get() = setlist.songs[2].id

    @Test
    fun `crossfade desligado nao arma nada`() {
        val f = crossfadeSongs(crossfadeMs = 0)
        f.controller.onPlay()

        f.controller.selectSong(f.songB)

        assertTrue(f.transport.prepared.isEmpty())
    }

    @Test
    fun `marcar a proxima tocando arma ela com a duracao e a mixagem dela`() {
        val f = crossfadeSongs()
        f.controller.onPlay()

        f.controller.selectSong(f.songB)

        assertEquals(1, f.transport.prepared.size)
        val (id, length, gains) = f.transport.prepared.single()
        assertEquals(f.songB, id)
        assertEquals(5_000, length)
        assertEquals(mapOf(f.setlist.songs[1].tracks[0].id to 1f), gains)
        assertEquals(TransitionPhase.Armed, f.transport.state.value.transition?.phase)
        assertEquals(f.songA, f.setlist.currentId)  // Armar não muda a música atual.
    }

    @Test
    fun `sem marcada so arma a seguinte quando seguir esta ligado`() {
        val f = crossfadeSongs()
        f.controller.onPlay()
        assertTrue(f.transport.prepared.isEmpty())  // Para no fim: nada a armar.

        f.continueAtEnd(f.songA)

        assertEquals(listOf(f.songB), f.transport.prepared.map { it.first })
    }

    @Test
    fun `trocar a marcada antes da transicao arma a nova e desmarcar desarma`() {
        val f = crossfadeSongs()
        f.controller.onPlay()
        f.controller.selectSong(f.songB)

        f.controller.selectSong(f.songC)
        assertEquals(listOf(f.songB, f.songC), f.transport.prepared.map { it.first })

        f.controller.selectSong(f.songC)  // Desmarca.
        assertEquals(1, f.transport.cancels)
        assertNull(f.transport.state.value.transition)
    }

    @Test
    fun `ainda longe do fim nao arma e arma quando chega a hora`() {
        val f = crossfadeSongs()
        f.transport.loadFrames = 44_100L * 600  // 10 min.
        f.controller.onPlay()
        f.controller.selectSong(f.songB)
        assertTrue(f.transport.prepared.isEmpty())

        // 24 s do fim: dentro de 5 s de crossfade + 20 s de antecedência.
        f.transport.state.value = f.transport.state.value.copy(positionFrames = 44_100L * (600 - 24))

        assertEquals(listOf(f.songB), f.transport.prepared.map { it.first })
    }

    @Test
    fun `quando a transicao comeca a setlist avanca uma vez sem soltar o foco`() {
        val f = crossfadeSongs()
        f.controller.onPlay()
        f.controller.selectSong(f.songB)
        val loads = f.transport.loads

        f.transport.enterTransition(f.setlist.songs[1])

        assertEquals(f.songB, f.setlist.currentId)
        assertEquals(f.songC, f.setlist.nextId)  // A marcação passa para a seguinte.
        assertEquals(TransportState.Playing, f.state)
        assertTrue(f.focus.held)
        assertEquals(loads, f.transport.loads)  // Nada recarregado: o motor já tem a nova.
        assertEquals(1, f.transport.prepared.size)
    }

    @Test
    fun `stop no meio do crossfade e play tocam de novo a que estava entrando`() {
        val f = crossfadeSongs()
        f.controller.onPlay()
        f.controller.selectSong(f.songB)
        f.transport.enterTransition(f.setlist.songs[1])
        val loads = f.transport.loads

        f.controller.onStop()
        f.controller.onPlay()

        assertEquals(f.songB, f.setlist.currentId)  // A que entrava, não a marcada depois dela.
        assertEquals(f.songC, f.setlist.nextId)     // A marcação continua para depois dela.
        assertEquals(TransportState.Playing, f.state)
        assertEquals(loads, f.transport.loads)      // Já carregada no motor.
    }

    @Test
    fun `fade no meio do crossfade e play tocam de novo a que estava entrando`() {
        val f = crossfadeSongs()
        f.controller.onPlay()
        f.controller.selectSong(f.songB)
        f.transport.enterTransition(f.setlist.songs[1])
        f.controller.onFadeOut()

        f.transport.completeFade()
        f.controller.onPlay()

        assertEquals(f.songB, f.setlist.currentId)
        assertEquals(TransportState.Playing, f.state)
    }

    @Test
    fun `stop depois do crossfade concluido segue a regra da marcada`() {
        val f = crossfadeSongs()
        f.controller.onPlay()
        f.controller.selectSong(f.songB)
        f.transport.enterTransition(f.setlist.songs[1])
        f.transport.state.value = f.transport.state.value.copy(transition = null)  // A anterior zerou.

        f.controller.onStop()
        f.controller.onPlay()

        assertEquals(f.songC, f.setlist.currentId)  // Fora da transição: a marcada toca, como na 4.2.
    }

    @Test
    fun `escolher outra musica depois do stop no crossfade desfaz a repeticao`() {
        val f = crossfadeSongs()
        f.controller.onPlay()
        f.controller.selectSong(f.songB)
        f.transport.enterTransition(f.setlist.songs[1])
        f.controller.onStop()

        f.controller.selectSong(f.songA)
        f.controller.onPlay()

        // Vale a regra de sempre (Etapa 3.5): depois de um stop, o play toca a marcada (C).
        assertEquals(f.songC, f.setlist.currentId)
    }

    @Test
    fun `stop com proxima armada nao avanca e parado nao rearma`() {
        val f = crossfadeSongs()
        f.controller.onPlay()
        f.controller.selectSong(f.songB)

        f.controller.onStop()

        assertEquals(TransportState.Stopped, f.state)
        assertEquals(f.songA, f.setlist.currentId)
        assertNull(f.transport.state.value.transition)
        assertEquals(1, f.transport.prepared.size)
    }

    @Test
    fun `pausa mantem a proxima armada`() {
        val f = crossfadeSongs()
        f.controller.onPlay()
        f.controller.selectSong(f.songB)

        f.controller.onPause()
        f.controller.onPlay()

        assertEquals(1, f.transport.prepared.size)
        assertEquals(0, f.transport.cancels)
        assertEquals(TransitionPhase.Armed, f.transport.state.value.transition?.phase)
    }

    @Test
    fun `falha ao armar nao repete e o fim segue a troca normal`() {
        val f = crossfadeSongs()
        f.transport.prepareResult = PrepareNextResult.Failed(TransportError.NoPlayableTracks)
        f.controller.onPlay()
        f.controller.selectSong(f.songB)

        repeat(3) { i -> f.transport.state.value = f.transport.state.value.copy(positionFrames = 100L * (i + 1)) }

        assertEquals(1, f.transport.prepared.size)
    }

    @Test
    fun `duracao do crossfade e lembrada e so aceita as opcoes`() {
        val prefs = InMemoryPlaybackPreferences()
        val f = Fixture(preferences = prefs)
        assertEquals(0, f.controller.crossfadeMs.value)  // Desligado por padrão.

        f.controller.setCrossfade(8_000)
        f.controller.setCrossfade(1_234)  // Fora das opções: ignorado.

        assertEquals(8_000, prefs.crossfadeMs)
        assertEquals(8_000, f.controller.crossfadeMs.value)
    }

    // ---- Loop de seção (Etapa 4.6) ----

    /** Música atual de 10 s, tocando, com seções em 0 s (Intro), 4 s (Verso 1) e 9,5 s (Final). */
    private fun loopFixture(): Fixture {
        val f = Fixture()
        f.transport.loadFrames = 44_100L * 10
        f.controller.onPlay()
        f.controller.addSection(0, SectionKind.Intro)
        f.controller.addSection(4_000, SectionKind.Verse)
        f.controller.addSection(9_500, SectionKind.Outro)
        return f
    }

    private fun Fixture.sectionId(startMs: Long) = setlist.current!!.sections.first { it.startMs == startMs }.id

    @Test
    fun `loop vai do inicio da secao ao inicio da seguinte`() {
        val f = loopFixture()

        f.controller.toggleLoop(f.sectionId(0))

        assertEquals(listOf(0L to 4_000L), f.transport.loopRequests)
        assertEquals(f.sectionId(0), f.controller.loopSectionId.value)
    }

    @Test
    fun `com BPM o loop fecha num numero inteiro de batidas`() {
        val f = loopFixture()
        f.controller.editSong(f.setlist.currentId!!)
        f.controller.updateSongDetails(SongDetails(bpm = 70))  // Batida de 857 ms.

        f.controller.toggleLoop(f.sectionId(4_000))

        // 5,5 s ≈ 6,42 batidas → 6 batidas: o fim fica no marcador seguinte e o início vai a 4,357 s.
        assertEquals(4_357L to 9_500L, f.transport.loopRequests.last())
        assertEquals(f.sectionId(4_000), f.controller.loopSectionId.value)
    }

    @Test
    fun `tocar de novo desliga e outra secao troca o loop`() {
        val f = loopFixture()
        f.controller.toggleLoop(f.sectionId(0))

        f.controller.toggleLoop(f.sectionId(4_000))
        assertEquals(4_000L to 9_500L, f.transport.loopRequests.last())
        assertEquals(f.sectionId(4_000), f.controller.loopSectionId.value)

        f.controller.toggleLoop(f.sectionId(4_000))
        assertEquals(1, f.transport.loopClears)
        assertNull(f.controller.loopSectionId.value)
    }

    @Test
    fun `secao com menos de 1 s nao entra em loop`() {
        val f = loopFixture()

        f.controller.toggleLoop(f.sectionId(9_500))  // 9,5 s a 10 s: só 0,5 s.

        assertTrue(f.transport.loopRequests.isEmpty())
        assertNull(f.controller.loopSectionId.value)
    }

    @Test
    fun `stop desliga o loop`() {
        val f = loopFixture()
        f.controller.toggleLoop(f.sectionId(0))

        f.controller.onStop()

        assertNull(f.controller.loopSectionId.value)
    }

    @Test
    fun `mover a secao em loop desliga o loop`() {
        val f = loopFixture()
        f.controller.toggleLoop(f.sectionId(4_000))

        f.controller.nudgeSection(f.sectionId(4_000), 10)

        assertNull(f.controller.loopSectionId.value)
        assertEquals(1, f.transport.loopClears)
    }

    @Test
    fun `sem a musica carregada nao ha loop`() {
        val f = Fixture()
        f.controller.addSection(0, SectionKind.Intro)  // Não carregada: a marca nem entra.
        f.transport.state.value = TransportStatus()

        f.controller.toggleLoop("qualquer")

        assertTrue(f.transport.loopRequests.isEmpty())
    }

    // ---- Painel do Master (Etapa 4.7) ----

    @Test
    fun `infinito liga e desliga o seguir da musica atual sem mexer na que esta no editor`() {
        val f = twoSongs()  // A atual; B aberta no editor.
        assertEquals(EndAction.Stop, f.setlist.current!!.endAction)

        f.controller.toggleContinueAtEnd()
        assertEquals(EndAction.Continue, f.setlist.current!!.endAction)
        assertEquals(EndAction.Stop, f.setlist.songs[1].endAction)
        assertTrue(f.transport.continueAtEnd)

        f.controller.toggleContinueAtEnd()
        assertEquals(EndAction.Stop, f.setlist.current!!.endAction)
    }

    // ---- Retorno a posição anterior (Etapa 4.10) ----

    @Test
    fun `busca e salto salvam a posicao anterior e permite retornar`() {
        val f = loopFixture()
        f.playingAt(1_000)

        // Busca salva a posição anterior
        f.controller.onSeek(5_000)
        assertEquals(1_000L, f.controller.previousPositionMs.value)

        // Simula estar em 5_000 ms e executa o retorno
        f.playingAt(5_000)
        f.controller.returnToPreviousPosition()
        assertEquals(listOf(5_000L, 1_000L), f.transport.seeks)
        assertEquals(5_000L, f.controller.previousPositionMs.value)
    }

    @Test
    fun `trocar de musica zera a posicao anterior`() {
        val f = twoSongs()
        f.playingAt(1_000)
        f.controller.onSeek(3_000)
        assertEquals(1_000L, f.controller.previousPositionMs.value)

        f.controller.onPause()
        f.controller.selectSong(f.songB)
        assertNull(f.controller.previousPositionMs.value)
    }

    // ---- Metrônomo (Etapa 4.11) ----

    @Test
    fun `ligar metronomo aplica parametros da musica atual`() {
        val f = twoSongs()
        f.controller.editSong(f.setlist.currentId!!)
        f.controller.updateSongDetails(SongDetails(bpm = 130, timeSignature = "3/4"))

        f.controller.toggleMetronome()

        assertTrue(f.controller.metronomeEnabled.value)
        assertTrue(f.transport.metronome.enabled)
        assertEquals(130.0, f.transport.metronome.bpm, 0.0)
        assertEquals(3, f.transport.metronome.beatsPerBar)
        assertFalse(f.transport.metronome.freeRunning)  // Só soa com a música tocando.

        f.controller.toggleMetronome()
        assertFalse(f.controller.metronomeEnabled.value)
        assertFalse(f.transport.metronome.enabled)
        assertFalse(f.transport.metronome.freeRunning)
    }

    @Test
    fun `metronomo comeca na 1a secao e sem BPM nao toca`() {
        val f = loopFixture()  // Seções em 0, 4 s e 9,5 s; música sem BPM.
        f.controller.toggleMetronome()
        assertTrue(f.controller.metronomeEnabled.value)
        assertFalse(f.transport.metronome.enabled)  // Sem BPM, nada toca.

        f.controller.setMetronomeTempo(100, "6/8")  // Tempo do menu: gravado na música atual.
        assertEquals(SongDetails(bpm = 100, timeSignature = "6/8"), f.setlist.current!!.details)
        assertTrue(f.transport.metronome.enabled)
        assertEquals(2, f.transport.metronome.beatsPerBar)  // 6/8: dois tempos de semínima pontuada…
        assertEquals(3, f.transport.metronome.subdivisions)  // …de três colcheias ("1 e a 2 e a").
        assertEquals(0L, f.transport.metronome.originMs)

        f.controller.nudgeSection(f.sectionId(0), 500)  // 1ª seção passa a 0,5 s.
        assertEquals(500L, f.transport.metronome.originMs)
    }

    @Test
    fun `atualizar configuracoes do metronomo persiste e repassa ao transporte`() {
        val f = twoSongs()
        val settings = MetronomeSettings(MetronomeMode.Count, clickKit = 1, language = CountLanguage.English, volume = 0.5f)
        f.controller.updateMetronomeSettings(settings)

        assertEquals(settings, f.controller.metronomeSettings.value)
        assertEquals(MetronomeMode.Count, f.transport.metronome.mode)
        assertEquals(1, f.transport.metronome.clickKit)
        assertEquals(0.5f, f.transport.metronome.volume, 1e-4f)
    }

    @Test
    fun `faixa do metronomo no mixer muda o volume e silencia sem desligar`() {
        val f = twoSongs()
        f.controller.previewMetronomeVolume(1.5f)  // Arrastando: vale na hora…
        assertEquals(1.5f, f.transport.metronome.volume, 1e-4f)
        assertEquals(MetronomeSettings.DEFAULT_VOLUME, f.preferences.metronomeSettings.volume, 1e-4f)  // …sem gravar.
        f.controller.updateMetronomeSettings(f.controller.metronomeSettings.value.copy(volume = 9f))  // Soltou.
        assertEquals(MetronomeSettings.MAX_VOLUME, f.preferences.metronomeSettings.volume, 1e-4f)  // Até +6 dB.

        // R/L: arrastando vale na hora sem gravar; ao soltar, gravado (limitado a -1..1).
        f.controller.previewMetronomePan(-0.5f)
        assertEquals(-0.5f, f.transport.metronome.pan, 0f)
        assertEquals(0f, f.preferences.metronomeSettings.pan, 0f)
        f.controller.updateMetronomeSettings(f.controller.metronomeSettings.value.copy(pan = 3f))
        assertEquals(1f, f.preferences.metronomeSettings.pan, 0f)

        f.controller.toggleMetronomeMute()
        assertTrue(f.controller.metronomeMuted.value)
        assertEquals(0f, f.transport.metronome.volume, 0f)
        assertEquals(MetronomeSettings.MAX_VOLUME, f.controller.metronomeSettings.value.volume, 1e-4f)  // O fader fica.
        f.controller.toggleMetronomeMute()
        assertEquals(MetronomeSettings.MAX_VOLUME, f.transport.metronome.volume, 1e-4f)
    }

    // ---- Pedal MIDI (Etapa 4.15) ----

    @Test
    fun `pedal proxima e anterior musica seguem a regra dos cards`() {
        val f = twoSongs()
        f.controller.selectSong(f.songA)
        f.controller.selectAdjacentSong(+1)  // Parado: vai para a próxima.
        assertEquals(f.songB, f.setlist.currentId)
        f.controller.selectAdjacentSong(+1)  // Já na última: nada.
        assertEquals(f.songB, f.setlist.currentId)
        f.controller.selectAdjacentSong(-1)
        assertEquals(f.songA, f.setlist.currentId)
        f.controller.onPlay()
        f.controller.selectAdjacentSong(+1)  // Tocando: fica marcada para entrar depois.
        assertEquals(f.songA, f.setlist.currentId)
        assertEquals(f.songB, f.setlist.nextId)
    }

    @Test
    fun `pedal secoes e loop da secao atual`() {
        val f = loopFixture()
        f.playingAt(5_000)  // No Verso (4 a 9,5 s).
        f.controller.jumpRelativeSection(+1)  // Próxima: Final, no fim do Verso.
        assertEquals(f.sectionId(9_500), f.controller.jumpSectionId.value)
        f.controller.jumpToSectionNumber(1)  // Seção 1: a Intro (troca o destino).
        assertEquals(f.sectionId(0), f.controller.jumpSectionId.value)
        f.controller.jumpToSectionNumber(9)  // Não existe: nada muda.
        assertEquals(f.sectionId(0), f.controller.jumpSectionId.value)

        f.controller.toggleLoopCurrentSection()  // Loop do Verso.
        assertEquals(f.sectionId(4_000), f.controller.loopSectionId.value)
        f.controller.toggleLoopCurrentSection()  // De novo: desliga.
        assertNull(f.controller.loopSectionId.value)

        f.controller.togglePlayPause()  // Tocando: pausa.
        assertEquals(TransportState.Paused, f.transport.state.value.state)
    }

    // ---- Buses no mixer (Etapa 4.11.3) ----

    @Test
    fun `fader mudo e solo do bus no mixer valem para as faixas dele`() {
        val f = Fixture()
        f.controller.onPlay()
        f.controller.editSong(f.setlist.currentId!!)
        val first = f.setlist.current!!.tracks.first().id
        assertTrue(f.controller.addBus("Bateria"))
        val busId = f.setlist.current!!.buses.single().id
        f.controller.setTrackBus(first, busId)
        fun gain(id: String) = f.transport.lastMix!!.first[id]!!

        f.controller.previewBusFader(busId, 0f)  // Arrastando: o motor recebe, a música não muda.
        assertEquals(0f, gain(first), 0f)
        assertEquals(FaderCurve.UNITY, f.setlist.current!!.buses.single().mix.fader, 0f)
        f.controller.setBusFader(busId, FaderCurve.UNITY)  // Soltou: gravado.
        assertEquals(1f, gain(first), 1e-4f)

        f.controller.toggleBusMute(busId)
        assertTrue(f.setlist.current!!.buses.single().mix.muted)
        assertEquals(0f, gain(first), 0f)
        f.controller.toggleBusMute(busId)
        f.controller.toggleBusSolo(busId)  // Solo do bus: só as faixas dele tocam.
        f.setlist.current!!.tracks.drop(1).forEach { assertEquals(0f, gain(it.id), 0f) }
        assertEquals(1f, gain(first), 1e-4f)
        val before = f.setlist.current
        f.controller.toggleBusMute("nao-existe")  // Bus que não existe: nada muda.
        assertEquals(before, f.setlist.current)
    }

    // ---- Outros formatos (Etapa 4.19) ----

    @Test
    fun `faixa mp3 vira copia wav e o play espera a conversao`() {
        val converter = FakeConverter()
        val f = Fixture(converter = converter, pickInitial = false)
        f.controller.onSourcesPicked(listOf("content://t/guia.mp3", "content://t/click"))
        val mp3 = f.setlist.current!!.tracks.first { it.format == AudioFormat.MP3 }
        // Pergunta antes de converter; enquanto não responde, nada é convertido.
        assertEquals(setOf(mp3.id), f.controller.session.value.formatChoice?.trackIds)
        assertNull(f.controller.conversions.value[mp3.id])
        f.controller.answerFormatChoice(convert = true)
        assertNull(f.controller.session.value.formatChoice)
        assertEquals(TrackConversionState.Converting(0.5f), f.controller.conversions.value[mp3.id])

        // Play com a faixa ainda em conversão: não toca e avisa.
        f.controller.onPlay()
        assertEquals(0, f.transport.loads)
        assertEquals(SessionMessage.StillConverting(1), f.controller.session.value.message)

        converter.finish(mp3.id)
        val copy = "file:///copias/${mp3.id}.wav"
        assertEquals(copy, f.setlist.current!!.tracks.first { it.id == mp3.id }.playUri)
        assertTrue(f.controller.conversions.value.isEmpty())
        assertEquals(mapOf(mp3.id to 42_000_000L), f.controller.copyBytes.value)  // Espaço no editor.
        f.controller.onPlay()
        assertEquals(1, f.transport.loads)

        // Faixa removida: a cópia é apagada.
        f.controller.onStop()
        f.controller.editSong(f.setlist.currentId!!)
        f.controller.removeTrack(mp3.id)
        assertEquals(listOf(copy), converter.deleted)
        assertTrue(f.controller.copyBytes.value.isEmpty())
    }

    @Test
    fun `conversao que falha nao trava o play e copia sumida e refeita`() {
        val converter = FakeConverter()
        val f = Fixture(converter = converter, pickInitial = false)
        f.controller.onSourcesPicked(listOf("content://t/guia.mp3", "content://t/click"))
        val mp3 = f.setlist.current!!.tracks.first { it.format == AudioFormat.MP3 }
        f.controller.answerFormatChoice(convert = true)
        converter.finish(mp3.id, TrackConversion.Failed("arquivo corrompido"))
        assertEquals(TrackConversionState.Failed("arquivo corrompido"), f.controller.conversions.value[mp3.id])
        f.controller.onPlay()  // Toca o que tem (a faixa que falhou fica de fora no transporte).
        assertEquals(1, f.transport.loads)

        // Setlist salva com uma cópia que não existe mais: volta para a fila ao abrir.
        val withLostCopy = f.setlist.withSongUpdated(f.setlist.currentId!!) { song ->
            song.copy(tracks = song.tracks.map { if (it.id == mp3.id) it.copy(convertedUri = "file:///copias/sumiu.wav") else it })
        }
        val reopenedConverter = FakeConverter()
        val reopened = Fixture(store = FakeStore(SetlistLoad.Loaded(withLostCopy)), converter = reopenedConverter, pickInitial = false)
        assertEquals(emptySet<String>(), reopenedConverter.kept)  // Cópias soltas na pasta são apagadas.
        assertNull(reopened.setlist.current!!.tracks.first { it.id == mp3.id }.convertedUri)
        assertTrue(reopened.controller.conversions.value[mp3.id] is TrackConversionState.Converting)
    }

    @Test
    fun `separar com IA troca a faixa pelos 4 stems no mesmo lugar e com as mesmas configuracoes`() {
        val separator = FakeSeparator()
        val f = Fixture(separator = separator)
        f.controller.editSong(f.setlist.currentId!!)
        f.controller.addSection(12_000, SectionKind.Chorus)
        val sections = f.setlist.current!!.sections
        val (original, other) = f.setlist.current!!.tracks
        f.controller.setTrackFader(original.id, 0.5f)
        f.controller.setTrackPan(original.id, -0.4f)
        f.controller.setTrackSplitLeft(original.id, true)
        f.controller.setTrackTransposeFixed(original.id, true)
        val settings = f.setlist.current!!.tracks.first()
        f.controller.separateTrack(original.id)
        assertEquals(SeparationState.Running(0.25f), f.controller.separations.value[original.id])

        separator.finish(original.id)
        val tracks = f.setlist.current!!.tracks
        // A original sai da lista; os stems entram no lugar dela (antes da outra faixa), sem duplicar.
        assertEquals(5, tracks.size)
        assertFalse(tracks.any { it.id == original.id || it.sourceUri == original.sourceUri })
        assertEquals(listOf("Bateria", "Baixo", "Outros", "Vocais"), tracks.take(4).map { it.customName })
        assertEquals(other.id, tracks.last().id)
        assertTrue(tracks.take(4).all { it.validation == TrackValidation.Decodable })
        assertTrue(tracks.take(4).all {
            it.mix == settings.mix && it.splitLeft && it.transposeFixed && it.busId == settings.busId
        })
        assertEquals(sections, f.setlist.current!!.sections)  // marcações intactas
        assertTrue(separator.deleted.isEmpty())  // nada apagado: o arquivo da original fica
        assertTrue(f.controller.separations.value.isEmpty())

        // Stem removido: o arquivo guardado pelo app é apagado.
        val vocals = tracks[3]
        f.controller.removeTrack(vocals.id)
        assertEquals(listOf(vocals.sourceUri), separator.deleted)
    }

    @Test
    fun `duas faixas separadas em fila ganham nomes distintos`() {
        val separator = FakeSeparator()
        val f = Fixture(separator = separator)
        f.controller.editSong(f.setlist.currentId!!)
        val (first, second) = f.setlist.current!!.tracks
        f.controller.separateTrack(first.id)
        f.controller.separateTrack(second.id)
        separator.finish(first.id)
        separator.finish(second.id)
        val names = f.setlist.current!!.tracks.map { it.customName }
        assertEquals(8, names.size)
        assertEquals(8, names.toSet().size)
        assertEquals("Bateria (${second.title})", names[4])
    }

    @Test
    fun `analise sem separacao anterior separa temporario, apaga e so muda a musica ao aplicar`() {
        val separator = FakeSeparator()
        val analyzer = FakeAnalyzer(sampleAnalysis())
        val f = Fixture(separator = separator, analyzer = analyzer)
        val songId = f.setlist.currentId!!
        f.controller.editSong(songId)
        f.controller.addSection(31_000, SectionKind.Bridge)  // manual, perto do refrão sugerido
        val track = f.setlist.current!!.tracks.first()
        f.controller.analyzeTrack(track.id)
        assertEquals(AnalysisState.Running(AnalysisState.Step.Separating, 0.25f), f.controller.analyses.value[track.id])

        separator.finish(com.matheus.trakvion.analysis.ANALYSIS_STEMS_PREFIX + track.id)
        assertEquals(Stem.entries.toSet(), analyzer.received!!.keys)
        assertEquals(4, separator.deleted.size)  // stems temporários apagados
        assertEquals(2, f.setlist.current!!.tracks.size)  // nenhuma faixa criada
        assertTrue(f.controller.analyses.value[track.id] is AnalysisState.Ready)
        assertEquals(listOf(SectionKind.Bridge), f.setlist.current!!.sections.map { it.kind })  // nada aplicado ainda

        f.controller.applyAnalysis(track.id, sampleAnalysis().sections, applyTempo = true)
        val song = f.setlist.current!!
        // O refrão sugerido em 30 s bate com a ponte manual em 31 s: não entra.
        assertEquals(listOf(SectionKind.Intro, SectionKind.Verse, SectionKind.Bridge), song.sections.map { it.kind })
        assertEquals(SectionSource.Manual, song.sections.single { it.kind == SectionKind.Bridge }.source)
        assertEquals(listOf(SectionSource.Analysis, SectionSource.Analysis), song.sections.filter { it.kind != SectionKind.Bridge }.map { it.source })
        assertEquals(120, song.details.bpm)
        assertEquals("4/4", song.details.timeSignature)
        assertEquals(250.0, song.details.beatGrid!!.phaseMs, 0.0)
        assertNull(f.controller.analyses.value[track.id])
    }

    @Test
    fun `marcacao manual e correcao do usuario sobrevivem a uma nova analise`() {
        val separator = FakeSeparator()
        val f = Fixture(separator = separator, analyzer = FakeAnalyzer(sampleAnalysis()))
        val songId = f.setlist.currentId!!
        f.controller.editSong(songId)
        f.controller.addSection(80_000, SectionKind.Custom, customName = "Tag")
        val manual = f.setlist.current!!.sections.single()
        val track = f.setlist.current!!.tracks.first()
        fun analyzeAndApply(chosen: List<SectionSuggestion>) {
            f.controller.analyzeTrack(track.id)
            separator.finish(com.matheus.trakvion.analysis.ANALYSIS_STEMS_PREFIX + track.id)
            f.controller.applyAnalysis(track.id, chosen, applyTempo = false)
        }
        analyzeAndApply(sampleAnalysis().sections)
        val first = f.setlist.current!!.sections
        assertEquals(manual, first.single { it.id == manual.id })  // manual intacta, campo a campo

        // O usuário corrige na timeline o verso (ajuste fino) e o refrão (tipo): viram manuais.
        val verse = first.single { it.kind == SectionKind.Verse }
        val chorus = first.single { it.kind == SectionKind.Chorus }
        f.controller.nudgeSection(verse.id, 500)
        f.controller.updateSection(chorus.id, SectionKind.Bridge)
        val corrected = f.setlist.current!!.sections
        assertEquals(SectionSource.Manual, corrected.single { it.id == verse.id }.source)
        assertNull(corrected.single { it.id == verse.id }.endMs)  // movida: o fim medido não vale mais
        assertEquals(SectionSource.Manual, corrected.single { it.id == chorus.id }.source)
        assertNull(corrected.single { it.id == chorus.id }.confidence)

        // Nova análise aplicada sem escolher nada: só a intro (não corrigida) sai; o resto fica igual.
        analyzeAndApply(emptyList())
        val after = f.setlist.current!!.sections
        assertEquals(corrected.filter { it.source == SectionSource.Manual }, after)
        assertEquals(listOf(manual.id, verse.id, chorus.id).sorted(), after.map { it.id }.sorted())
    }

    @Test
    fun `voz guia vira revisao e entra sem mexer na marcacao manual`() {
        val reader = FakeGuideReader(guideWords())
        val f = Fixture(guideReader = reader)
        assertTrue(f.controller.guideAvailable)
        assertFalse(f.controller.analyzerAvailable)  // a voz guia não depende da separação
        f.controller.editSong(f.setlist.currentId!!)
        f.controller.addSection(30_500, SectionKind.Custom, customName = "Tag")  // manual, perto do refrão anunciado
        val manual = f.setlist.current!!.sections.single()
        // Grade de 120 BPM com batida em 250 ms: a parte começa na batida depois da fala.
        f.controller.updateSongDetails(f.setlist.current!!.details.copy(bpm = 120, beatGrid = BeatGrid(120.0, 250.0, 120)))
        val track = f.setlist.current!!.tracks.first()

        f.controller.readGuide(track.id)
        assertEquals(track.sourceUri, reader.received)
        val ready = f.controller.analyses.value[track.id] as AnalysisState.Ready
        assertEquals(SectionSource.Guide, ready.source)
        assertNull(ready.analysis.bpm)  // sem metrônomo na revisão
        assertEquals(listOf(SectionKind.Verse, SectionKind.Chorus, SectionKind.Outro), ready.analysis.sections.map { it.kind })
        assertEquals(listOf(9_750L, 29_750L, 49_750L), ready.analysis.sections.map { it.startMs })
        assertTrue(ready.analysis.sections.all { it.heuristic })  // grade sem tempo forte: início estimado
        assertEquals(listOf(manual), f.setlist.current!!.sections)  // nada aplicado ainda

        f.controller.applyAnalysis(track.id, ready.analysis.sections, applyTempo = true)
        val sections = f.setlist.current!!.sections
        assertEquals(manual, sections.single { it.id == manual.id })
        assertFalse(sections.any { it.kind == SectionKind.Chorus })  // 29,75 s a menos de 2 s da Tag manual
        assertEquals(listOf(SectionSource.Guide, SectionSource.Manual, SectionSource.Guide), sections.map { it.source })
        assertEquals(120, f.setlist.current!!.details.bpm)  // o BPM não muda
    }

    @Test
    fun `voz guia sem anuncio de parte falha com aviso`() {
        val silence = com.matheus.trakvion.guide.GuideResult.Done(
            listOf(com.matheus.trakvion.guide.GuideWord("Obrigado.", 1_000, 1_500)), 60_000, "pt",
        )
        val f = Fixture(guideReader = FakeGuideReader(silence))
        f.controller.editSong(f.setlist.currentId!!)
        val track = f.setlist.current!!.tracks.first()
        f.controller.readGuide(track.id)
        assertEquals(AnalysisState.Failed("nenhum anúncio de parte na voz guia"), f.controller.analyses.value[track.id])
        f.controller.dismissAnalysis(track.id)
        assertNull(f.controller.analyses.value[track.id])
    }

    @Test
    fun `analise de estrutura troca as secoes da voz guia, nao as manuais`() {
        val separator = FakeSeparator()
        val f = Fixture(separator = separator, analyzer = FakeAnalyzer(sampleAnalysis()), guideReader = FakeGuideReader(guideWords()))
        f.controller.editSong(f.setlist.currentId!!)
        f.controller.addSection(80_000, SectionKind.Bridge)
        val track = f.setlist.current!!.tracks.first()
        f.controller.readGuide(track.id)
        val guide = (f.controller.analyses.value[track.id] as AnalysisState.Ready).analysis.sections
        f.controller.applyAnalysis(track.id, guide, applyTempo = false)
        assertEquals(3, f.setlist.current!!.sections.count { it.source == SectionSource.Guide })
        f.controller.analyzeTrack(track.id)
        separator.finish(com.matheus.trakvion.analysis.ANALYSIS_STEMS_PREFIX + track.id)
        f.controller.applyAnalysis(track.id, sampleAnalysis().sections, applyTempo = false)
        val sections = f.setlist.current!!.sections
        assertEquals(0, sections.count { it.source == SectionSource.Guide })
        assertEquals(listOf(SectionSource.Analysis, SectionSource.Analysis, SectionSource.Analysis, SectionSource.Manual), sections.map { it.source })
    }

    @Test
    fun `analise usa os stems de uma separacao ja feita e nao apaga`() {
        val separator = FakeSeparator()
        val analyzer = FakeAnalyzer(sampleAnalysis())
        val f = Fixture(separator = separator, analyzer = analyzer)
        f.controller.editSong(f.setlist.currentId!!)
        val original = f.setlist.current!!.tracks.first()
        f.controller.separateTrack(original.id)
        separator.finish(original.id)
        // A original saiu da lista: a análise é pedida num dos stems e usa os 4, sem separar de novo.
        val drums = f.setlist.current!!.tracks.first()
        assertEquals(original.id, f.controller.separationOriginalId(drums.sourceUri))
        f.controller.analyzeTrack(drums.id)
        assertEquals("file:///stems/${original.id}-vocals.wav", analyzer.received!![Stem.Vocals])
        assertTrue(separator.deleted.isEmpty())
        assertTrue(f.controller.analyses.value[drums.id] is AnalysisState.Ready)
        f.controller.dismissAnalysis(drums.id)
        assertNull(f.controller.analyses.value[drums.id])
    }

    @Test
    fun `remover a faixa durante a separacao cancela`() {
        val separator = FakeSeparator()
        val f = Fixture(separator = separator)
        f.controller.editSong(f.setlist.currentId!!)
        val original = f.setlist.current!!.tracks.first()
        f.controller.separateTrack(original.id)
        f.controller.removeTrack(original.id)
        assertFalse(separator.progress!!(0.5f))  // O separador para no próximo trecho.
        assertNull(f.controller.separations.value[original.id])
    }

    @Test
    fun `mp3 tocado direto nao converte e pode voltar para a copia`() {
        val converter = FakeConverter()
        val f = Fixture(converter = converter, pickInitial = false)
        f.controller.onSourcesPicked(listOf("content://t/guia.mp3", "content://t/click"))
        val mp3 = f.setlist.current!!.tracks.first { it.format == AudioFormat.MP3 }
        f.controller.answerFormatChoice(convert = false)
        val direct = f.setlist.current!!.tracks.first { it.id == mp3.id }
        assertTrue(direct.playDirect)
        assertTrue(direct.playable)
        assertNull(f.controller.conversions.value[mp3.id])  // Sem cópia WAV.
        f.controller.onPlay()  // Não espera conversão nenhuma.
        assertEquals(1, f.transport.loads)

        // No editor, desligar "Tocar direto" põe a faixa na fila de conversão.
        f.controller.onStop()
        f.controller.editSong(f.setlist.currentId!!)
        f.controller.setTrackPlayDirect(mp3.id, false)
        assertTrue(f.controller.conversions.value[mp3.id] is TrackConversionState.Converting)
    }

    // ---- Transpose (Etapa 4.14) ----

    @Test
    fun `tom mais e menos ficam na musica limitados e vao ao motor`() {
        val f = Fixture()
        f.controller.onPlay()
        f.controller.transposeUp()
        f.controller.transposeUp()
        assertEquals(2, f.setlist.current!!.transpose)
        assertEquals(2 to emptySet<String>(), f.transport.transposes.last())
        repeat(20) { f.controller.transposeDown() }
        assertEquals(MultitrackSession.MIN_TRANSPOSE, f.setlist.current!!.transpose)  // Para em −6.
        val calls = f.transport.transposes.size
        f.controller.transposeDown()  // Já no limite: nada muda.
        assertEquals(calls, f.transport.transposes.size)

        // "Não transpor" no editor da música atual: vale na hora.
        f.controller.editSong(f.setlist.currentId!!)
        val first = f.setlist.current!!.tracks.first().id
        f.controller.setTrackTransposeFixed(first, true)
        assertTrue(f.setlist.current!!.tracks.first().transposeFixed)
        assertEquals(MultitrackSession.MIN_TRANSPOSE to setOf(first), f.transport.transposes.last())
    }

    @Test
    fun `botao tom do mixer liga e desliga o nao transpor da musica atual`() {
        val f = Fixture()
        f.controller.onPlay()
        f.controller.transposeUp()
        val first = f.setlist.current!!.tracks.first().id
        f.controller.toggleTransposeFixed(first)  // Sem abrir o editor.
        assertTrue(f.setlist.current!!.tracks.first().transposeFixed)
        assertEquals(1 to setOf(first), f.transport.transposes.last())
        f.controller.toggleTransposeFixed(first)
        assertFalse(f.setlist.current!!.tracks.first().transposeFixed)
        assertEquals(1 to emptySet<String>(), f.transport.transposes.last())
        val calls = f.transport.transposes.size
        f.controller.toggleTransposeFixed("nao-existe")  // Faixa desconhecida: nada muda.
        assertEquals(calls, f.transport.transposes.size)
    }

    @Test
    fun `tom de musica que nao esta carregada so fica salvo`() {
        val f = Fixture()  // Nada carregado ainda.
        f.controller.transposeUp()
        assertEquals(1, f.setlist.current!!.transpose)
        assertTrue(f.transport.transposes.isEmpty())  // A carga leva o tom.
    }

    // ---- Trecho tocado (Etapa 4.13) ----

    @Test
    fun `trecho tocado e gravado na musica e aplicado na carregada`() {
        val f = Fixture()
        f.transport.loadFrames = 441_000  // 10 s.
        f.controller.onPlay()
        val trim = SongTrim(startMs = 2_000, endMs = 8_000, fadeInMs = 500, fadeOutMs = 1_500)
        f.controller.setSongTrim(trim)
        assertEquals(trim, f.setlist.current!!.trim)
        assertEquals(trim, f.transport.trims.last())

        // Fora dos limites: ajustado antes de gravar (começo a 1 s do fim; fim no fim do arquivo = nulo).
        f.controller.setSongTrim(SongTrim(startMs = 9_900, endMs = 12_000, fadeOutMs = 900))
        assertEquals(SongTrim(startMs = 9_000, endMs = null, fadeOutMs = 900), f.setlist.current!!.trim)
        assertEquals(f.setlist.current!!.trim, f.transport.trims.last())

        val calls = f.transport.trims.size
        f.controller.setSongTrim(SongTrim(startMs = 9_000, fadeOutMs = 900))  // Igual: nada muda.
        assertEquals(calls, f.transport.trims.size)
    }

    // ---- Fade de volume (junto do Master) ----

    @Test
    fun `fade de volume abaixa e volta na duracao do fade sem parar`() {
        val f = Fixture()
        f.controller.onPlay()
        f.controller.setFadeDuration(8_000)

        f.controller.toggleVolumeFade()
        assertTrue(f.controller.volumeFaded.value)
        assertEquals(0f to 8_000, f.transport.volumeFades.last())
        assertEquals(TransportState.Playing, f.state)  // Não para nem pausa.
        assertTrue(f.transport.fades.isEmpty())  // Não é o Fade que para.

        f.controller.toggleVolumeFade()
        assertFalse(f.controller.volumeFaded.value)
        assertEquals(1f to 8_000, f.transport.volumeFades.last())
    }

    @Test
    fun `stop volta o fade de volume ao normal na hora`() {
        val f = Fixture()
        f.controller.onPlay()
        f.controller.toggleVolumeFade()

        f.controller.onStop()

        assertFalse(f.controller.volumeFaded.value)
        assertEquals(1f to 0, f.transport.volumeFades.last())
    }
}
