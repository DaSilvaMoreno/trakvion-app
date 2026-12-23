package com.matheus.trakvion

import com.matheus.trakvion.audio.convert.AndroidTrackConverter
import android.app.Application
import com.matheus.trakvion.audio.output.AudioOutputDirectory
import com.matheus.trakvion.audio.output.OutputRouting
import com.matheus.trakvion.audio.output.SharedOutputPreferences
import com.matheus.trakvion.midi.MidiAction
import com.matheus.trakvion.midi.MidiController
import com.matheus.trakvion.midi.SharedMidiPreferences
import android.content.Intent
import android.os.Build
import android.os.Process
import androidx.core.content.ContextCompat
import com.matheus.trakvion.audio.AndroidAudioSourceReader
import com.matheus.trakvion.cover.CoverStore
import com.matheus.trakvion.metronome.CountLanguage
import com.matheus.trakvion.metronome.MetronomeVoiceStore
import com.matheus.trakvion.metronome.TempoDetector
import com.matheus.trakvion.waveform.TrackWaveform
import com.matheus.trakvion.playback.AndroidAudioFocusGate
import com.matheus.trakvion.playback.AndroidDirectTrackDecoder
import com.matheus.trakvion.playback.AndroidOutputMonitor
import com.matheus.trakvion.playback.ContentAudioSourceOpener
import com.matheus.trakvion.playback.MultitrackTransport
import com.matheus.trakvion.playback.OboeEngineBackend
import com.matheus.trakvion.playback.PlaybackController
import com.matheus.trakvion.playback.PlaybackService
import com.matheus.trakvion.playback.SharedPlaybackPreferences
import com.matheus.trakvion.playback.SystemMemoryBudget
import com.matheus.trakvion.playback.TransportState
import com.matheus.trakvion.setlist.FileSetlistStore
import com.matheus.trakvion.waveform.NativePeakSource
import com.matheus.trakvion.waveform.WaveformCache
import com.matheus.trakvion.waveform.WaveformRepository
import com.matheus.trakvion.separation.androidStemSeparator
import com.matheus.trakvion.analysis.androidStructureAnalyzer
import com.matheus.trakvion.guide.androidGuideReader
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

/**
 * Dona da única instância do controlador de reprodução (e, por ele, do motor nativo). Vive enquanto
 * o processo existir: fechar a tela não destrói a sessão nem interrompe o áudio.
 */
class TrakvionApplication : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val playback: PlaybackController by lazy {
        PlaybackController(
            reader = AndroidAudioSourceReader(this),
            transport = MultitrackTransport(
                backend = OboeEngineBackend(),
                opener = ContentAudioSourceOpener(this),
                memoryBudget = SystemMemoryBudget(this),
                directDecoder = AndroidDirectTrackDecoder(this, ContentAudioSourceOpener(this)),
            ),
            focus = AndroidAudioFocusGate(this),
            outputs = AndroidOutputMonitor(this),
            // O play sempre parte de uma ação do usuário (tela ou notificação), então iniciar o
            // serviço em primeiro plano é permitido em todas as versões do Android.
            serviceHost = { ContextCompat.startForegroundService(this, Intent(this, PlaybackService::class.java)) },
            scope = appScope,
            // Arquivo pequeno (só referências); lido uma vez, antes da primeira tela.
            store = FileSetlistStore(filesDir),
            persistedUriLimit = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) 512 else 128,
            preferences = SharedPlaybackPreferences(this),
            metronomeVoices = { language -> metronomeVoices.load(language) },
            converter = AndroidTrackConverter(this),
            separator = androidStemSeparator(this),
            // Análise de estrutura por IA: onde a separação roda e os modelos estão no APK.
            analyzer = androidStructureAnalyzer(this),
            // Leitura da voz guia: onde a biblioteca e os modelos estão no APK (não depende da separação).
            guideReader = androidGuideReader(this),
        )
    }

    /** Saídas de áudio e placas USB (Etapa 4.16). */
    val outputs: AudioOutputDirectory by lazy { AudioOutputDirectory(this) }

    /** Saída escolhida, lembrada pelo nome da placa (Etapa 4.16.2). */
    val outputRouting: OutputRouting by lazy {
        OutputRouting(
            outputs.outputs, SharedOutputPreferences(this), appScope,
            applySplit = { playback.setSplitMode(it) },
        ) { playback.setOutputDevice(it) }
    }

    /** Anúncio de abertura (Etapa 5.1): um por processo, com as regras de OpenAdPolicy. */
    val openAd: com.matheus.trakvion.ads.OpenAdController by lazy { com.matheus.trakvion.ads.OpenAdController(this) }

    /** Pedal MIDI (Etapa 4.15): conexão, comandos aprendidos e ações pedidas. */
    val midi: MidiController by lazy { MidiController(this, SharedMidiPreferences(this)) }

    override fun onCreate() {
        super.onCreate()
        // Pedal MIDI (Etapa 4.15): procura o pedal desde a abertura e faz as ações dele, também com
        // a tela apagada enquanto o app está vivo.
        midi.start()
        appScope.launch { midi.actions.collect(::onMidiAction) }
        startTempoDetection()
    }

    /**
     * Mede o tempo da música atual (TempoDetector) quando as formas de onda das faixas dela ficam
     * prontas, e de novo se o BPM for mudado à mão: o metrônomo passa a seguir o BPM exato e a batida.
     */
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
                    // Uma tentativa por música, BPM e conjunto de faixas (sem batida clara, não insiste).
                    if (!tried.add("${song.id}:${details.bpm}:$job:${song.tracks.map { it.id }.sorted()}")) return@collectLatest
                    val result = withContext(Dispatchers.Default) {
                        val grid = if (job.meterOnly) details.beatGrid else TempoDetector.detect(peaks, job)
                        // Sem compasso digitado: o escrito no nome do click ("77_6-8") ou o medido no áudio.
                        val named = TempoDetector.signatureFromNames(song.tracks.mapNotNull { it.displayName })
                        val meter = grid?.takeIf { details.timeSignature == null && named == null }?.let { TempoDetector.meter(peaks, it) }
                        (meter?.grid ?: grid)?.copy(meterChecked = true) to (named ?: meter?.signature)
                    }
                    val (grid, signature) = result
                    android.util.Log.i("TrakvionTempo", "${song.name}: ${grid?.let { "%.3f BPM, batida em %.0f ms".format(it.bpm, it.phaseMs) } ?: "sem batida clara"}, compasso ${signature ?: details.timeSignature ?: "?"} ($job, BPM ${details.bpm})")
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

    /** Capas dos cards (Etapa 4.10), na pasta privada do app. */
    val covers: CoverStore by lazy { CoverStore(File(filesDir, "covers"), contentResolver) }

    /** Apaga capas que nenhuma música usa (música removida, capa trocada), fora da thread principal. */
    fun cleanUpCovers() {
        val inUse = playback.setlist.value.songs.mapNotNullTo(mutableSetOf()) { it.cover }
        appScope.launch(Dispatchers.IO) { covers.deleteAllExcept(inUse) }
    }

    /** Vozes da contagem do metrônomo (Etapa 4.12), geradas uma vez pelo leitor de texto. */
    val metronomeVoices: MetronomeVoiceStore by lazy { MetronomeVoiceStore(this) }
    private val voicesWarmedUp = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Gera (só na primeira vez) as vozes em português e inglês, em segundo plano, para trocar de
     * idioma no menu sem esperar. Quem entrega as vozes do idioma escolhido ao motor é o controlador.
     */
    fun warmUpMetronomeVoices() {
        if (!voicesWarmedUp.compareAndSet(false, true)) return
        appScope.launch(Dispatchers.IO) {
            CountLanguage.entries.forEach { metronomeVoices.load(it) }
        }
    }

    /** Formas de onda: geradas só com o transporte parado ou pausado, numa thread de baixa prioridade. */
    val waveforms: WaveformRepository by lazy {
        val worker = Executors.newSingleThreadExecutor { task ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                task.run()
            }, "trakvion-waveform")
        }.asCoroutineDispatcher()
        WaveformRepository(
            source = NativePeakSource(this, ContentAudioSourceOpener(this)),
            cache = WaveformCache(File(filesDir, "waveforms")),
            setlist = playback.setlist,
            // Unconfined: o sinal muda na própria thread do transporte, sem esperar a thread principal,
            // para a geração parar já no passo seguinte ao início do carregamento.
            canGenerate = playback.transport.status
                .map { it.state != TransportState.Playing && it.state != TransportState.Loading }
                .stateIn(CoroutineScope(appScope.coroutineContext + Dispatchers.Unconfined), SharingStarted.Eagerly, true),
            scope = appScope,
            workDispatcher = worker,
            log = { android.util.Log.w("TrakvionWaveform", it) },
        )
    }
}
