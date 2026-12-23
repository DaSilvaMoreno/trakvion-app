package com.matheus.trakvion.desktop

import android.content.Context
import android.util.Log
import com.matheus.trakvion.audio.output.OutputRouting
import com.matheus.trakvion.audio.output.SharedOutputPreferences
import com.matheus.trakvion.audio.convert.NoTrackConverter
import com.matheus.trakvion.cover.CoverStore
import com.matheus.trakvion.metronome.CountLanguage
import com.matheus.trakvion.metronome.MetronomeVoiceStore
import com.matheus.trakvion.metronome.TempoDetector
import com.matheus.trakvion.midi.MidiAction
import com.matheus.trakvion.midi.SharedMidiPreferences
import com.matheus.trakvion.playback.AudioFocusGate
import com.matheus.trakvion.playback.FocusChange
import com.matheus.trakvion.playback.MultitrackTransport
import com.matheus.trakvion.playback.OboeEngineBackend
import com.matheus.trakvion.playback.OutputEvent
import com.matheus.trakvion.playback.OutputMonitor
import com.matheus.trakvion.playback.PlaybackController
import com.matheus.trakvion.playback.SharedPlaybackPreferences
import com.matheus.trakvion.separation.NativeStemSeparator
import com.matheus.trakvion.playback.TransportState
import com.matheus.trakvion.setlist.FileSetlistStore
import com.matheus.trakvion.waveform.TrackWaveform
import com.matheus.trakvion.waveform.WaveformCache
import com.matheus.trakvion.waveform.WaveformRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Versão Windows da TrakvionApplication: dona do controlador de reprodução (e do motor), com as
 * peças do PC no lugar das do Android. Os dados ficam em %APPDATA%\Trakvion (Windows) ou em
 * ~/Library/Application Support/Trakvion (Mac).
 */
object DesktopApp {
    val dataDir: File = File(
        if (DesktopPlatform.isMac) System.getProperty("user.home") + "/Library/Application Support"
        else System.getenv("APPDATA") ?: System.getProperty("user.home"),
        "Trakvion",
    ).apply { mkdirs() }
    private val context = Context(dataDir)
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val playback: PlaybackController by lazy {
        val opener = FileAudioSourceOpener()
        PlaybackController(
            reader = DesktopAudioSourceReader(),
            transport = MultitrackTransport(
                backend = OboeEngineBackend(),  // Mesmo nome do Android; no PC a trakvion.dll usa o miniaudio.
                opener = opener,
                memoryBudget = DesktopMemoryBudget(),
                directDecoder = DesktopDirectTrackDecoder(opener),
            ),
            focus = NoFocusGate,
            outputs = NoOutputMonitor,
            serviceHost = { },
            scope = appScope,
            store = FileSetlistStore(dataDir),
            persistedUriLimit = Int.MAX_VALUE,
            preferences = SharedPlaybackPreferences(context),
            metronomeVoices = { language -> metronomeVoices.load(language) },
            converter = NoTrackConverter,
            separator = separator,
            analyzer = analyzer,
            guideReader = guideReader,
        )
    }

    /** Separação de faixas por IA (HT-Demucs): stems em %APPDATA%\Trakvion\stems. */
    /** Análise de estrutura por IA (All-In-One): BPM, batidas e seções sugeridas para revisão. */
    val analyzer: com.matheus.trakvion.analysis.StructureAnalyzer by lazy { desktopStructureAnalyzer() }

    /** Leitura da voz guia (whisper.cpp): partes pelos anúncios falados, para a mesma revisão. */
    val guideReader: com.matheus.trakvion.guide.GuideReader by lazy { desktopGuideReader() }

    val separator: NativeStemSeparator by lazy {
        desktopStemSeparator(File(dataDir, "stems"), FileAudioSourceOpener())
    }

    val outputs: DesktopOutputDirectory by lazy { DesktopOutputDirectory() }

    val outputRouting: OutputRouting by lazy {
        OutputRouting(
            outputs.outputs, SharedOutputPreferences(context), appScope,
            applySplit = { playback.setSplitMode(it) },
        ) { playback.setOutputDevice(it) }
    }

    val midi: DesktopMidiController by lazy { DesktopMidiController(SharedMidiPreferences(context), appScope) }

    val covers: CoverStore by lazy { CoverStore(File(dataDir, "covers")) }

    private val metronomeVoices by lazy { MetronomeVoiceStore(dataDir) }
    private val voicesWarmedUp = AtomicBoolean(false)

    val waveforms: WaveformRepository by lazy {
        val worker = Executors.newSingleThreadExecutor { task ->
            Thread(task, "trakvion-waveform").apply { priority = Thread.MIN_PRIORITY; isDaemon = true }
        }.asCoroutineDispatcher()
        WaveformRepository(
            source = DesktopPeakSource(FileAudioSourceOpener()),
            cache = WaveformCache(File(dataDir, "waveforms")),
            setlist = playback.setlist,
            canGenerate = playback.transport.status
                .map { it.state != TransportState.Playing && it.state != TransportState.Loading }
                .stateIn(CoroutineScope(appScope.coroutineContext + Dispatchers.Unconfined), SharingStarted.Eagerly, true),
            scope = appScope,
            workDispatcher = worker,
            log = { Log.w("TrakvionWaveform", it) },
        )
    }

    /** Chamado uma vez ao abrir a janela (como o onCreate da Application no Android). */
    fun start() {
        outputRouting  // Saída lembrada já recebe o som.
        midi.start()
        appScope.launch { midi.actions.collect(::onMidiAction) }
        startTempoDetection()
        val inUse = playback.setlist.value.songs.mapNotNullTo(mutableSetOf()) { it.cover }
        appScope.launch(Dispatchers.IO) { covers.deleteAllExcept(inUse) }
        if (voicesWarmedUp.compareAndSet(false, true)) {
            appScope.launch(Dispatchers.IO) { CountLanguage.entries.forEach { metronomeVoices.load(it) } }
        }
    }

    /** Mesmo cálculo de tempo do Android (TrakvionApplication.startTempoDetection). */
    private fun startTempoDetection() {
        val tried = mutableSetOf<String>()
        appScope.launch {
            combine(playback.setlist, waveforms.tracks) { list, tracks -> list.current?.let { it to tracks } }
                .collectLatest { pair ->
                    val (song, tracks) = pair ?: return@collectLatest
                    val details = song.details
                    val job = TempoDetector.job(details, song.tracks.mapNotNull { it.displayName }) ?: return@collectLatest
                    val states = song.tracks.mapNotNull { it.waveformUri }.distinct().map { tracks[it] }
                    if (states.isEmpty() || states.any { it == null || it is TrackWaveform.Pending || it is TrackWaveform.Generating }) return@collectLatest
                    val peaks = states.filterIsInstance<TrackWaveform.Ready>().map { it.peaks }
                    if (peaks.isEmpty()) return@collectLatest
                    if (!tried.add("${song.id}:${details.bpm}:$job:${song.tracks.map { it.id }.sorted()}")) return@collectLatest
                    val result = withContext(Dispatchers.Default) {
                        val grid = if (job.meterOnly) details.beatGrid else TempoDetector.detect(peaks, job)
                        val named = TempoDetector.signatureFromNames(song.tracks.mapNotNull { it.displayName })
                        val meter = grid?.takeIf { details.timeSignature == null && named == null }?.let { TempoDetector.meter(peaks, it) }
                        (meter?.grid ?: grid)?.copy(meterChecked = true) to (named ?: meter?.signature)
                    }
                    val (grid, signature) = result
                    if (grid != null) playback.applyDetectedTempo(song.id, grid, details.bpm, signature)
                }
        }
    }

    private fun onMidiAction(action: MidiAction) {
        val p = playback
        when (action) {
            MidiAction.PlayPause -> p.togglePlayPause()
            MidiAction.Stop -> p.onStop()
            MidiAction.NextSong -> p.selectAdjacentSong(+1)
            MidiAction.PreviousSong -> p.selectAdjacentSong(-1)
            MidiAction.FadeOut -> p.onFadeOut()
            MidiAction.VolumeFade -> p.toggleVolumeFade()
            MidiAction.Loop -> p.toggleLoopCurrentSection()
            MidiAction.NextSection -> p.jumpRelativeSection(+1)
            MidiAction.PreviousSection -> p.jumpRelativeSection(-1)
            MidiAction.Metronome -> p.toggleMetronome()
            MidiAction.TransposeUp -> p.transposeUp()
            MidiAction.TransposeDown -> p.transposeDown()
            else -> action.sectionNumber?.let(p::jumpToSectionNumber)
        }
    }
}

/** No Windows não há foco de áudio entre apps: o Trakvion sempre pode tocar. */
private object NoFocusGate : AudioFocusGate {
    override fun request() = true
    override fun abandon() = Unit
    override fun setListener(listener: (FocusChange) -> Unit) = Unit
}

/** Saída perdida é tratada pelo próprio motor (aviso de erro do stream). */
private object NoOutputMonitor : OutputMonitor {
    override fun setListener(listener: (OutputEvent) -> Unit) = Unit
}
