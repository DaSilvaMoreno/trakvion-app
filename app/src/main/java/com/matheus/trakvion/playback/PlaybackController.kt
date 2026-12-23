package com.matheus.trakvion.playback

import com.matheus.trakvion.audio.AudioSourceReader
import com.matheus.trakvion.metronome.CountLanguage
import com.matheus.trakvion.metronome.MetronomeMath
import com.matheus.trakvion.metronome.MetronomeSettings
import com.matheus.trakvion.metronome.MetronomeVoiceStatus
import com.matheus.trakvion.metronome.VoiceLoadResult
import com.matheus.trakvion.audio.AudioFormat
import com.matheus.trakvion.session.BeatGrid
import com.matheus.trakvion.session.EndAction
import com.matheus.trakvion.session.FormatChoice
import com.matheus.trakvion.session.FaderCurve
import com.matheus.trakvion.session.MixMath
import com.matheus.trakvion.session.MultitrackSession
import com.matheus.trakvion.session.TrackMix
import com.matheus.trakvion.session.Section
import com.matheus.trakvion.session.SectionKind
import com.matheus.trakvion.session.SectionSource
import com.matheus.trakvion.session.loopRange
import com.matheus.trakvion.session.jumpLandingMs
import com.matheus.trakvion.session.sectionEndAfter
import com.matheus.trakvion.session.nextVerseNumber
import com.matheus.trakvion.session.SessionImporter
import com.matheus.trakvion.session.SessionMessage
import com.matheus.trakvion.session.SessionTrack
import com.matheus.trakvion.session.SessionUiState
import com.matheus.trakvion.session.SongDetails
import com.matheus.trakvion.session.SongTrim
import com.matheus.trakvion.session.sectionAt
import com.matheus.trakvion.setlist.Setlist
import com.matheus.trakvion.setlist.SetlistLoad
import com.matheus.trakvion.setlist.SetlistStore
import com.matheus.trakvion.separation.NoStemSeparator
import com.matheus.trakvion.separation.SeparationState
import com.matheus.trakvion.separation.StemSeparation
import com.matheus.trakvion.separation.StemSeparator
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import com.matheus.trakvion.audio.convert.NoTrackConverter
import com.matheus.trakvion.audio.convert.TrackConversion
import com.matheus.trakvion.audio.convert.TrackConversionState
import com.matheus.trakvion.audio.convert.TrackConverter
import com.matheus.trakvion.analysis.AnalysisMerge
import com.matheus.trakvion.analysis.ANALYSIS_STEMS_PREFIX
import com.matheus.trakvion.analysis.AnalysisState
import com.matheus.trakvion.analysis.NoStructureAnalyzer
import com.matheus.trakvion.analysis.SectionSuggestion
import com.matheus.trakvion.analysis.StructureAnalyzer
import com.matheus.trakvion.analysis.StructureResult
import com.matheus.trakvion.analysis.StructureAnalysis
import com.matheus.trakvion.guide.GuideCueParser
import com.matheus.trakvion.guide.GuideCueTiming
import com.matheus.trakvion.guide.GuideReader
import com.matheus.trakvion.guide.GuideResult
import com.matheus.trakvion.guide.NoGuideReader
import com.matheus.trakvion.separation.Stem
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

/** Por que a reprodução foi interrompida sem o usuário pedir. */
enum class InterruptionReason {
    /** Outro app pediu o áudio por pouco tempo (ligação, aviso de navegação). */
    FocusLossTransient,
    /** Outro app passou a tocar. */
    FocusLoss,
    /** O sistema negou o áudio ao tentar tocar (por exemplo, durante uma ligação). */
    FocusDenied,
    /** Fone ou saída externa desconectada. */
    HeadphonesDisconnected,
    /** O stream de áudio foi encerrado pelo sistema (dispositivo removido ou trocado). */
    OutputLost,
    /** Avanço automático na última música da setlist: parou no fim (Etapa 4.2). */
    SetlistEnded,
    /** Avanço automático para uma música sem faixa tocável: parou em vez de pular em silêncio. */
    NextUnplayable,
}

/** Interrupção ativa. [outputAvailable] indica que uma saída de áudio foi conectada desde então. */
data class PlaybackInterruption(val reason: InterruptionReason, val outputAvailable: Boolean = false)

/** Liga o serviço de reprodução em primeiro plano quando a reprodução começa. */
fun interface PlaybackServiceHost {
    fun onPlaybackStarted()
}

/** Não guarda nada: para testes e pré-visualizações. */
object NoSetlistStore : SetlistStore {
    override fun load(): SetlistLoad = SetlistLoad.Empty
    override fun save(setlist: Setlist) = Unit
}

/**
 * Autoridade única da setlist, da música em edição e do transporte, criada uma vez por processo
 * (TrakvionApplication). Tela, notificação e serviço falam com esta instância; o motor nativo não
 * depende da tela aberta.
 *
 * Setlist (Etapa 3.5):
 *  - a música atual é a do transporte; só ela fica carregada no motor;
 *  - tocar em outra música com o transporte parado ou pausado a torna a atual (a anterior é
 *    descarregada); durante a reprodução, só a marca como próxima, sem tocar no áudio;
 *  - a próxima marcada vira a atual no play seguinte a um stop (ou ao fim da música); depois de uma
 *    pausa, o play retoma a música atual;
 *  - avanço automático (Etapa 4.2): ao chegar ao fim sozinha, a música passa para a próxima marcada
 *    (marcar já é a escolha) ou, sem marcação e com "seguir" ligado, para a seguinte na ordem, sem
 *    soltar foco nem serviço. Sem marcação e sem "seguir", para como antes. Stop,
 *    fade, interrupções e erros nunca avançam; na última música, ou se a próxima não tiver faixa
 *    tocável, para e avisa;
 *  - toda alteração é salva; as permissões de leitura dos arquivos de todas as músicas são mantidas.
 *
 * Política de interrupções (escolhida para música ao vivo):
 *  - perda de foco (temporária ou permanente), fone desconectado ou saída perdida: pausa com fade e
 *    mostra o motivo;
 *  - NUNCA retoma sozinho: o foco voltando ou uma saída reconectada só atualizam o aviso; tocar de
 *    novo é sempre uma ação do usuário. Voltar a tocar de repente, no meio de uma fala ou pausa da
 *    banda, é pior do que tocar no play;
 *  - pedido de redução de volume (ducking): o sistema abaixa o som e o app continua tocando;
 *  - o que o usuário fizer durante a interrupção (pausar, parar, buscar) vale.
 */
class PlaybackController(
    private val reader: AudioSourceReader,
    val transport: SessionTransport,
    private val focus: AudioFocusGate,
    outputs: OutputMonitor,
    private val serviceHost: PlaybackServiceHost,
    private val scope: CoroutineScope,
    private val importer: SessionImporter = SessionImporter(reader),
    private val store: SetlistStore = NoSetlistStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Quantos arquivos o Android deixa manter com permissão de leitura (512 no Android 11+). */
    private val persistedUriLimit: Int = 512,
    private val preferences: PlaybackPreferences = InMemoryPlaybackPreferences(),
    /** Vozes da contagem do metrônomo por idioma (Etapa 4.12); o app usa o leitor de texto. */
    private val metronomeVoices: suspend (CountLanguage) -> VoiceLoadResult = { VoiceLoadResult.Failed },
    /** Cópia WAV das faixas em outro formato (Etapa 4.19). */
    private val converter: TrackConverter = NoTrackConverter,
    /** Separação de faixas por IA (HT-Demucs); só a versão PC tem uma. */
    private val separator: StemSeparator = NoStemSeparator,
    private val analyzer: StructureAnalyzer = NoStructureAnalyzer,
    /** Leitura da voz guia (partes pelos anúncios falados); só onde o módulo está instalado. */
    private val guideReader: GuideReader = NoGuideReader,
) {
    private val initialLoad = store.load()
    private val initialSetlist = (initialLoad as? SetlistLoad.Loaded)?.setlist ?: Setlist()

    private val _setlist = MutableStateFlow(initialSetlist)
    val setlist: StateFlow<Setlist> = _setlist.asStateFlow()

    /** Música aberta no editor; nula quando a setlist está vazia. */
    private var editingId: String? = initialSetlist.currentId

    private val _session = MutableStateFlow(
        SessionUiState(
            session = initialSetlist.current ?: NoSong,
            message = (initialLoad as? SetlistLoad.Corrupted)?.let { SessionMessage.SetlistUnreadable(it.backupName) },
        )
    )
    /** Música em edição (tela "Editar música"). */
    val session: StateFlow<SessionUiState> = _session.asStateFlow()

    private val _conversions = MutableStateFlow<Map<String, TrackConversionState>>(emptyMap())
    /** Faixas em conversão ou que não deu para converter, por id (Etapa 4.19). */
    val conversions: StateFlow<Map<String, TrackConversionState>> = _conversions.asStateFlow()
    private var conversionJob: Job? = null
    private val _separations = MutableStateFlow<Map<String, SeparationState>>(emptyMap())
    /** Faixas sendo separadas por IA, ou que não deu para separar, por id. */
    val separations: StateFlow<Map<String, SeparationState>> = _separations.asStateFlow()
    /** Este aparelho tem o separador por IA (modelo e motor instalados). */
    val separatorAvailable: Boolean get() = separator.available
    /** Uma separação por vez: cada uma ocupa a placa de vídeo ou todos os núcleos. */
    private val separationMutex = Mutex()

    private val _analyses = MutableStateFlow<Map<String, AnalysisState>>(emptyMap())

    /** Análises de estrutura por faixa: em andamento, prontas para revisar ou que falharam. */
    val analyses: StateFlow<Map<String, AnalysisState>> = _analyses.asStateFlow()

    /** A análise usa os stems da separação: precisa dos dois motores. */
    val analyzerAvailable: Boolean get() = analyzer.available && separator.available

    /** A leitura da voz guia só precisa do próprio módulo (não usa a separação). */
    val guideAvailable: Boolean get() = guideReader.available
    private val _copyBytes = MutableStateFlow<Map<String, Long>>(emptyMap())
    /** Tamanho de cada cópia WAV, por faixa (Etapa 4.19.3), para o editor mostrar o espaço usado. */
    val copyBytes: StateFlow<Map<String, Long>> = _copyBytes.asStateFlow()

    private val _interruption = MutableStateFlow<PlaybackInterruption?>(null)
    val interruption: StateFlow<PlaybackInterruption?> = _interruption.asStateFlow()

    private val _fadeDurationMs = MutableStateFlow(preferences.fadeDurationMs)
    /** Duração do fade de performance (2, 4 ou 8 s), lembrada entre sessões. */
    val fadeDurationMs: StateFlow<Int> = _fadeDurationMs.asStateFlow()

    private val _masterFader = MutableStateFlow(preferences.masterFader)
    /** Fader Master (global, lembrado entre sessões). */
    val masterFader: StateFlow<Float> = _masterFader.asStateFlow()

    private val _switching = MutableStateFlow(false)
    /** Avanço automático em andamento (fim da música até a próxima tocar): "Trocando…". */
    val switching: StateFlow<Boolean> = _switching.asStateFlow()

    private val _crossfadeMs = MutableStateFlow(preferences.crossfadeMs)
    /** Duração do crossfade entre músicas (0 = desligado), global e lembrada entre sessões. */
    val crossfadeMs: StateFlow<Int> = _crossfadeMs.asStateFlow()

    private val _loopSectionId = MutableStateFlow<String?>(null)
    /** Seção da música atual em loop (Etapa 4.6); nula sem loop. Não é salva: decisão ao vivo. */
    val loopSectionId: StateFlow<String?> = _loopSectionId.asStateFlow()
    /** Trecho pedido para o loop atual, para perceber quando a seção muda ou some. */
    private var loopRangeMs: Pair<Long, Long>? = null
    private val _jumpSectionId = MutableStateFlow<String?>(null)
    /** Seção de destino do salto armado (Etapa 4.9); nula sem salto. Não é salva. */
    val jumpSectionId: StateFlow<String?> = _jumpSectionId.asStateFlow()
    private var jumpTargetMs: Long? = null
    private val _previousPositionMs = MutableStateFlow<Long?>(null)
    /** Posição anterior antes de uma busca ou salto; para retornar à posição anterior. */
    val previousPositionMs: StateFlow<Long?> = _previousPositionMs.asStateFlow()
    private val _volumeFaded = MutableStateFlow(false)
    /** Fade de volume ligado: o volume desceu (ou está descendo) sem parar a música. */
    val volumeFaded: StateFlow<Boolean> = _volumeFaded.asStateFlow()
    private val _metronomeEnabled = MutableStateFlow(false)
    val metronomeEnabled: StateFlow<Boolean> = _metronomeEnabled.asStateFlow()
    private val _metronomeSettings = MutableStateFlow(preferences.metronomeSettings)
    /** Ajustes do metrônomo (modo, som, idioma, volume); tempo e compasso são da música. */
    val metronomeSettings: StateFlow<MetronomeSettings> = _metronomeSettings.asStateFlow()
    private val _metronomeVoiceStatus = MutableStateFlow(MetronomeVoiceStatus.NotLoaded)
    /** Vozes do idioma escolhido: carregando, prontas ou indisponíveis no aparelho. */
    val metronomeVoiceStatus: StateFlow<MetronomeVoiceStatus> = _metronomeVoiceStatus.asStateFlow()
    private var metronomeVoicesLanguage: CountLanguage? = null
    private val _metronomeMuted = MutableStateFlow(false)
    /** Mudo da faixa do metrônomo no mixer (não fica salvo). */
    val metronomeMuted: StateFlow<Boolean> = _metronomeMuted.asStateFlow()

    private val importMutex = Mutex()
    private var holdsFocus = false
    /** Stop, pausa, encerrar ou interrupção durante a troca: a próxima carrega, mas não toca. */
    private var switchCancelled = false

    /** Próxima pedida ao transporte para o crossfade (música, arquivos e duração). */
    private data class CrossfadeKey(
        val songId: String,
        val signature: Set<String>,
        val lengthMs: Int,
        /** Trecho e tom da próxima: mudou, arma de novo. */
        val trim: SongTrim = SongTrim(),
        val transpose: Int = 0,
        val transposeFixed: Set<String> = emptySet(),
        val splitLeft: Set<String> = emptySet(),
    )
    private var crossfadeKey: CrossfadeKey? = null
    private var crossfadePreparing = false
    /** A última atualização de status estava no meio de um crossfade (as duas músicas soando). */
    private var lastStatusInTransition = false
    /**
     * Parou (stop ou fade) no meio de um crossfade: o próximo play toca a música que estava entrando,
     * do início, em vez da marcada depois dela (decisão do usuário, Etapa 4.4.6).
     */
    private var replayEnteredOnPlay = false

    init {
        // Permissões que nenhuma música usa (execuções antigas, músicas removidas) são liberadas.
        reader.releaseReadAccessExcept(initialSetlist.sourceUris())
        forgetMissingCopies()
        // Cópias que nenhuma faixa usa (ex.: o app fechou no meio de uma remoção) e restos ".part".
        converter.retainOnly(_setlist.value.songs.flatMap { it.tracks }.mapNotNullTo(mutableSetOf()) { it.convertedUri })
        refreshCopySizes()
        scheduleConversions()
        pushMix()  // Master salvo (e a mixagem da música atual) valem desde o início.
        focus.setListener(::onFocusChange)
        outputs.setListener(::onOutputEvent)
        scope.launch {
            transport.status.collect { status ->
                // A saída caiu durante a reprodução: o transporte já pausou.
                if (status.error == TransportError.OutputDisconnected && _interruption.value == null) {
                    interrupt(InterruptionReason.OutputLost)
                }
                // Fim da sessão, erro ou descarga: o áudio parou de vez.
                if (status.state in setOf(TransportState.Stopped, TransportState.Error, TransportState.Idle)) {
                    releaseFocus()
                }
                // Fim com avanço automático: troca para a próxima sem passar por "Parado".
                if (status.state == TransportState.Finished) startAutoAdvance()
                // Crossfade: arma a próxima na hora certa e acompanha a transição.
                onTransportForCrossfade(status)
                // Stop ou fade no meio do crossfade: o próximo play repete a que estava entrando.
                val inTransition = status.transition?.phase == TransitionPhase.Running
                if (status.state == TransportState.Stopped && (inTransition || lastStatusInTransition)) {
                    replayEnteredOnPlay = true
                }
                lastStatusInTransition = inTransition
                // Loop desligado pelo transporte (stop, troca de música, transição): a tela acompanha.
                if (status.loop == null && _loopSectionId.value != null) clearLoopState()
                // Parou, terminou ou trocou de música: o fade de volume volta ao normal (a próxima
                // música começa no volume cheio).
                if (_volumeFaded.value && status.state in VolumeFadeResetStates) resetVolumeFade()
                // Salto feito, cancelado pelo transporte (busca, stop, troca de música) ou trocado pelo loop.
                if (status.jump == null && _jumpSectionId.value != null) clearJumpState()
            }
        }
        // Marcar outra próxima, ligar/desligar "seguir" ou editar faixas muda a próxima armada; mexer
        // na seção em loop (mover, ajustar, apagar) ou trocar de música desliga o loop.
        scope.launch {
            _setlist.drop(1).collect {
                evaluateCrossfade()
                checkLoopStillValid()
                checkJumpStillValid()
            }
        }
        scope.launch {
            _setlist.map { it.currentId }
                .distinctUntilChanged()
                .drop(1)
                .collect { _previousPositionMs.value = null }
        }
        // Metrônomo: tempo, compasso e 1º tempo (1ª seção) acompanham a música atual.
        scope.launch {
            _setlist.map { list -> list.current?.let { Triple(it.id, it.details, MetronomeMath.originMs(it.sections)) } }
                .distinctUntilChanged()
                .collect { applyMetronome() }
        }
        loadMetronomeVoices(_metronomeSettings.value.language)
        // O transporte precisa saber, antes do fim, se a música atual segue sozinha.
        scope.launch {
            _setlist.map { it.continuesAtEnd }
                .distinctUntilChanged()
                .collect { transport.setContinueAtEnd(it) }
        }
        // Cada alteração é gravada; o StateFlow descarta estados intermediários se o disco atrasar.
        scope.launch {
            _setlist.drop(1).collect { snapshot ->
                try {
                    withContext(ioDispatcher) { store.save(snapshot) }
                } catch (e: IOException) {
                    _session.update { it.copy(message = SessionMessage.SetlistSaveFailed) }
                }
            }
        }
        // Arquivos podem ter sido apagados ou movidos desde a última vez: verifica de novo.
        scope.launch {
            for (song in initialSetlist.songs) song.tracks.forEach { validate(song.id, it) }
        }
    }

    // ---- Setlist ----

    /** Cria uma música com os arquivos escolhidos e a abre no editor. */
    fun onNewSong(uris: List<String>) {
        if (uris.isEmpty()) return
        importInto(createSong(), uris)
    }

    /** Toque em uma música da setlist (ver regras na documentação da classe). */
    fun selectSong(songId: String) {
        val before = _setlist.value
        if (before.song(songId) == null) return
        if (transport.status.value.state.isBusy) {
            updateSetlist { it.cued(songId) }
            return
        }
        replayEnteredOnPlay = false  // Escolha explícita do usuário: vale ela.
        updateSetlist { it.selected(songId) }
        if (before.currentId != songId) {
            _interruption.value = null
            _previousPositionMs.value = null
            scope.launch { if (transport.status.value.state != TransportState.Idle) transport.unload() }
        }
    }

    /** A música atual não pode ser removida enquanto toca (a tela também desativa a opção). */
    fun removeSong(songId: String) {
        val before = _setlist.value
        val song = before.song(songId) ?: return
        val isCurrent = songId == before.currentId
        if (isCurrent && transport.status.value.state.isBusy) return
        updateSetlist { it.withoutSong(songId) }
        releaseUnused(song.tracks)
        if (isCurrent) {
            _interruption.value = null
            scope.launch { if (transport.status.value.state != TransportState.Idle) transport.unload() }
        }
    }

    fun moveSong(songId: String, offset: Int) {
        updateSetlist { it.withSongMoved(songId, offset) }
    }

    /** Abre a música no editor (faixas, nome). Não muda a música do transporte. */
    fun editSong(songId: String) {
        if (_setlist.value.song(songId) == null) return
        editingId = songId
        _session.update { it.copy(message = null) }
        publishEditor()
    }

    // ---- Música em edição (antes "sessão") ----

    /** Adiciona faixas à música em edição; sem nenhuma música, cria uma. */
    fun onSourcesPicked(uris: List<String>) {
        if (uris.isEmpty()) return
        importInto(editingId ?: createSong(), uris)
    }

    private fun createSong(): String {
        val song = MultitrackSession.empty()
        editingId = song.id
        updateSetlist { it.withSongAdded(song) }
        return song.id
    }

    private fun importInto(songId: String, uris: List<String>) {
        scope.launch {
            val batch = importMutex.withLock {
                _session.update { it.copy(isImporting = true, message = null) }
                try {
                    val existing = _setlist.value.song(songId)?.tracks ?: return@withLock null
                    importer.importSources(uris, existing).also { batch ->
                        // MP3 e outros formatos: pergunta antes de converter (a conversão espera a resposta).
                        val other = batch.tracks.filter { it.format != AudioFormat.WAV }
                        if (other.isNotEmpty()) {
                            _session.update { state ->
                                val before = state.formatChoice
                                state.copy(
                                    formatChoice = FormatChoice(
                                        (before?.trackIds.orEmpty()) + other.map { it.id },
                                        (before?.names.orEmpty()) + other.map { it.displayName ?: it.format.label },
                                    ),
                                )
                            }
                        }
                        updateSetlist { setlist -> setlist.withSongUpdated(songId) { it.withTracksAdded(batch.tracks) } }
                        _session.update { it.copy(message = SessionMessage.ImportFinished(batch.report)) }
                    }
                } finally {
                    _session.update { it.copy(isImporting = false) }
                }
            } ?: return@launch
            // A música pode ter sido removida durante a leitura dos arquivos.
            releaseUnused(batch.tracks)
            if (batch.tracks.isNotEmpty()) discardLoadedAudioIfOutdated()
            warnIfNearPermissionLimit()
            batch.tracks.forEach { validate(songId, it) }
        }
    }

    /**
     * Separa a faixa [trackId] da música em edição (a música inteira, por exemplo) em bateria, baixo,
     * outros e vocais, em segundo plano. Os 4 stems entram no lugar da faixa, na mesma posição e com as
     * configurações dela, já sincronizados (têm o tamanho da original); a original sai da lista de faixas
     * (o arquivo dela não é apagado). Enquanto a música toca, a separação espera: não disputa a placa de
     * vídeo ou o processador com o áudio ao vivo. Várias faixas pedidas de uma vez são separadas em fila.
     */
    fun separateTrack(trackId: String) {
        val songId = editingId ?: return
        val track = _setlist.value.song(songId)?.tracks?.firstOrNull { it.id == trackId } ?: return
        if (!separator.available || _separations.value[trackId] is SeparationState.Running) return
        _separations.update { it + (trackId to SeparationState.Running(0f)) }
        scope.launch {
            val result = separationMutex.withLock {
                // Removida enquanto esperava a vez: nada a fazer.
                if (_separations.value[trackId] !is SeparationState.Running) return@withLock StemSeparation.Cancelled
                withContext(ioDispatcher) {
                    separator.separate(track.id, track.sourceUri, track.format) { progress ->
                        while (transport.status.value.state == TransportState.Playing && trackId in _separations.value) {
                            _separations.update { if (trackId in it) it + (trackId to SeparationState.Running(progress, waiting = true)) else it }
                            Thread.sleep(250)
                        }
                        _separations.update { if (trackId in it) it + (trackId to SeparationState.Running(progress)) else it }
                        trackId in _separations.value  // Faixa removida: cancela.
                    }
                }
            }
            when (result) {
                is StemSeparation.Done -> addStems(songId, trackId, result.stems)
                is StemSeparation.Failed -> _separations.update { if (trackId in it) it + (trackId to SeparationState.Failed(result.reason)) else it }
                StemSeparation.Cancelled -> _separations.update { it - trackId }
            }
        }
    }

    /** Fecha o aviso de falha da separação de uma faixa. */
    /**
     * Analisa a estrutura da faixa (a música inteira, de preferência). Usa os stems de uma separação já feita dela;
     * sem eles, separa numa pasta temporária (sem criar faixas) e apaga depois. Fica na mesma fila da separação e
     * espera enquanto a música toca. O resultado vai para a revisão ([applyAnalysis]); nada muda antes.
     */
    fun analyzeTrack(trackId: String) {
        val songId = editingId ?: return
        val track = _setlist.value.song(songId)?.tracks?.firstOrNull { it.id == trackId } ?: return
        if (!analyzerAvailable || _analyses.value[trackId] is AnalysisState.Running) return
        val step = AnalysisState.Step.Separating
        _analyses.update { it + (trackId to AnalysisState.Running(step, 0f)) }
        scope.launch {
            val result = separationMutex.withLock {
                if (_analyses.value[trackId] !is AnalysisState.Running) return@withLock null
                withContext(ioDispatcher) {
                    // A faixa já foi separada, ou é um dos stems de uma separação: usa os 4 stems.
                    val existing = existingStems(songId, trackId) ?: stemGroupOf(songId, track)
                    val stems = existing ?: when (val separated = separator.separate(ANALYSIS_STEMS_PREFIX + track.id, track.sourceUri, track.format) { progress ->
                        waitWhilePlaying(trackId, AnalysisState.Step.Separating, progress)
                        trackId in _analyses.value
                    }) {
                        is StemSeparation.Done -> Stem.entries.zip(separated.stems).toMap()
                        is StemSeparation.Failed -> return@withContext StructureResult.Failed(separated.reason)
                        StemSeparation.Cancelled -> return@withContext null
                    }
                    try {
                        if (!waitWhilePlaying(trackId, AnalysisState.Step.Analyzing, 0f)) return@withContext null
                        analyzer.analyze(stems)
                    } finally {
                        if (existing == null) stems.values.forEach(separator::delete)
                    }
                }
            }
            _analyses.update { states ->
                if (trackId !in states) return@update states
                when (result) {
                    is StructureResult.Done -> states + (trackId to AnalysisState.Ready(songId, result.analysis))
                    is StructureResult.Failed -> states + (trackId to AnalysisState.Failed(result.reason))
                    null -> states - trackId
                }
            }
        }
    }

    /**
     * Lê a voz guia da faixa: reconhece os anúncios falados ("Verso", "Refrão"…) e sugere as partes, para a mesma
     * revisão da análise ([applyAnalysis]); nada muda antes. Não usa a separação nem o analisador de estrutura; fica
     * na mesma fila (as tarefas pesadas nunca rodam juntas) e espera enquanto a música toca. O início de cada parte
     * segue a grade do metrônomo da música, se houver (senão, o fim da fala; ver GuideCueTiming).
     */
    fun readGuide(trackId: String) {
        val songId = editingId ?: return
        val track = _setlist.value.song(songId)?.tracks?.firstOrNull { it.id == trackId } ?: return
        if (!guideAvailable || _analyses.value[trackId] is AnalysisState.Running) return
        val step = AnalysisState.Step.ReadingGuide
        _analyses.update { it + (trackId to AnalysisState.Running(step, 0f)) }
        scope.launch {
            val result = separationMutex.withLock {
                if (_analyses.value[trackId] !is AnalysisState.Running) return@withLock null
                withContext(ioDispatcher) {
                    if (!waitWhilePlaying(trackId, step, 0f)) return@withContext null
                    // A cópia WAV, se a faixa tem uma (Etapa 4.19), é lida igual ao original.
                    guideReader.read(track.convertedUri ?: track.sourceUri)
                }
            }
            val song = _setlist.value.song(songId)
            _analyses.update { states ->
                if (trackId !in states) return@update states
                when (result) {
                    is GuideResult.Done -> {
                        val cues = GuideCueParser.parse(result.words)
                        val reference = song?.details?.beatGrid?.let { GuideCueTiming.Reference.Grid(it) } ?: GuideCueTiming.Reference.None
                        // Duração do áudio que a leitura decodificou (os metadados da faixa podem vir arredondados ou faltar).
                        val duration = result.durationMs.takeIf { it > 0 } ?: track.metadata.durationMs ?: 0L
                        val sections = GuideCueTiming.suggestions(cues, duration, reference)
                        if (sections.isEmpty()) {
                            states + (trackId to AnalysisState.Failed("nenhum anúncio de parte na voz guia"))
                        } else {
                            val analysis = StructureAnalysis(null, null, emptyList(), emptyList(), null, emptyList(), sections)
                            states + (trackId to AnalysisState.Ready(songId, analysis, SectionSource.Guide))
                        }
                    }
                    is GuideResult.Failed -> states + (trackId to AnalysisState.Failed(result.reason))
                    null -> states - trackId
                }
            }
        }
    }

    /** Espera a música parar (mostrando "pausada"); falso se a análise foi descartada (faixa removida). */
    private fun waitWhilePlaying(trackId: String, step: AnalysisState.Step, progress: Float): Boolean {
        while (transport.status.value.state == TransportState.Playing && trackId in _analyses.value) {
            _analyses.update { if (trackId in it) it + (trackId to AnalysisState.Running(step, progress, waiting = true)) else it }
            Thread.sleep(250)
        }
        _analyses.update { if (trackId in it) it + (trackId to AnalysisState.Running(step, progress)) else it }
        return trackId in _analyses.value
    }

    /** Para um stem da separação ("<faixa>-<stem>.wav"): os 4 stems do mesmo grupo, se ainda estão na música. */
    private fun stemGroupOf(songId: String, track: SessionTrack): Map<Stem, String>? =
        separationOriginalId(track.sourceUri)?.let { existingStems(songId, it) }

    /**
     * A faixa de origem de um stem criado pela separação (o nome do arquivo é "<faixa>-<stem>.wav"); nulo para
     * as outras faixas. A tela usa para juntar os 4 stems numa entrada só da análise de estrutura.
     */
    fun separationOriginalId(uri: String): String? {
        if (!separator.owns(uri)) return null
        val name = uri.substringAfterLast('/')
        val stem = Stem.entries.firstOrNull { name.endsWith("-${it.name.lowercase()}.wav") } ?: return null
        return name.removeSuffix("-${stem.name.lowercase()}.wav").takeIf { it.isNotEmpty() }
    }

    /** Stems de uma separação desta faixa que ainda estão na música (faixas criadas pela separação). */
    private fun existingStems(songId: String, trackId: String): Map<Stem, String>? {
        val uris = _setlist.value.song(songId)?.tracks?.map { it.sourceUri }.orEmpty().filter(separator::owns)
        val found = Stem.entries.associateWith { stem -> uris.firstOrNull { it.endsWith("/$trackId-${stem.name.lowercase()}.wav") } }
        return if (found.values.all { it != null }) found.mapValues { it.value!! } else null
    }

    /**
     * Aplica a revisão: as seções escolhidas entram como marcadores da análise (os manuais ficam; os de uma análise
     * anterior saem; sugestão em cima de um manual não entra) e, com [applyTempo], BPM, compasso e grade medidos.
     */
    fun applyAnalysis(trackId: String, chosen: List<SectionSuggestion>, applyTempo: Boolean) {
        val ready = _analyses.value[trackId] as? AnalysisState.Ready ?: return
        updateSetlist { setlist ->
            setlist.withSongUpdated(ready.songId) { song ->
                val merged = song.copy(sections = AnalysisMerge.merge(song.sections, chosen, ready.source))
                val details = if (applyTempo) AnalysisMerge.tempoDetails(song.details, ready.analysis) else null
                details?.let(merged::withDetails) ?: merged
            }
        }
        _analyses.update { it - trackId }
    }

    /** Fecha a revisão sem aplicar, ou o aviso de falha. */
    fun dismissAnalysis(trackId: String) {
        _analyses.update { if (it[trackId] is AnalysisState.Running) it else it - trackId }
    }

    fun dismissSeparationError(trackId: String) {
        _separations.update { if (it[trackId] is SeparationState.Failed) it - trackId else it }
    }

    private suspend fun addStems(songId: String, originalId: String, uris: List<String>) {
        _separations.update { it - originalId }
        val song = _setlist.value.song(songId)
        if (song == null || song.tracks.none { it.id == originalId }) {
            uris.forEach(separator::delete)  // Música ou faixa removida enquanto separava.
            return
        }
        val original = song.tracks.first { it.id == originalId }
        val batch = importer.importSources(uris, song.tracks)
        // Já há stems com estes nomes na música (outra faixa separada): o nome leva o da faixa de origem.
        val taken = song.tracks.mapNotNull { it.customName }.toSet()
        val stems = batch.tracks.map { t ->
            val base = STEM_NAMES.getOrNull(uris.indexOf(t.sourceUri))
            val name = if (base != null && base in taken && original.title != null) "$base (${original.title})" else base
            // As configurações da original valem para os stems: volume, mudo/solo, pan, bus, L/R e tom fixo.
            t.copy(
                customName = name, mix = original.mix, busId = original.busId,
                splitLeft = original.splitLeft, transposeFixed = original.transposeFixed,
            )
        }
        updateSetlist { setlist -> setlist.withSongUpdated(songId) { it.withTrackReplaced(originalId, stems) } }
        // A original saiu da lista: libera a permissão de leitura e a cópia WAV do app (o arquivo dela fica).
        releaseUnused(listOf(original))
        pushMixIfCurrent(songId)
        discardLoadedAudioIfOutdated()
        stems.forEach { validate(songId, it) }
    }

    private suspend fun validate(songId: String, track: SessionTrack) {
        if (_setlist.value.song(songId)?.tracks?.any { it.id == track.id } != true) return
        val validated = importer.validate(track)
        updateSetlist { setlist ->
            setlist.withSongUpdated(songId) { song ->
                song.withTrackUpdated(track.id) { it.copy(metadata = validated.metadata, validation = validated.validation) }
            }
        }
    }

    fun onCoverFailed() {
        _session.update { it.copy(message = SessionMessage.CoverFailed) }
    }

    fun onPickerUnavailable() {
        _session.update { it.copy(message = SessionMessage.PickerUnavailable) }
    }

    fun removeTrack(trackId: String) {
        val songId = editingId ?: return
        val track = _setlist.value.song(songId)?.tracks?.firstOrNull { it.id == trackId } ?: return
        updateSetlist { setlist -> setlist.withSongUpdated(songId) { it.withoutTrack(trackId) } }
        releaseUnused(listOf(track))
        scope.launch { discardLoadedAudioIfOutdated() }
    }

    fun clearSession() {
        val songId = editingId ?: return
        val tracks = _setlist.value.song(songId)?.tracks ?: return
        updateSetlist { setlist -> setlist.withSongUpdated(songId) { it.cleared() } }
        _session.update { it.copy(message = null) }
        releaseUnused(tracks)
        if (songId == _setlist.value.currentId) {
            _interruption.value = null
            scope.launch { transport.unload() }
        }
    }

    fun renameSession(name: String?) {
        val songId = editingId ?: return
        updateSetlist { setlist -> setlist.withSongUpdated(songId) { it.renamed(name) } }
    }

    /** Nome de uma faixa da música em edição (vazio volta para o nome do arquivo). */
    fun renameTrack(trackId: String, name: String?) {
        val songId = editingId ?: return
        updateSetlist { setlist -> setlist.withSongUpdated(songId) { it.withTrackRenamed(trackId, name) } }
    }

    /** Tom, BPM e compasso da música em edição, já validados pela tela (SongDetails.parse). */
    /**
     * Capa da música em edição (Etapa 4.10): nome do arquivo já guardado pelo app, ou nulo para
     * voltar às iniciais. Devolve a capa anterior, para quem guardou o arquivo apagá-lo.
     */
    fun setSongCover(cover: String?): String? {
        val songId = editingId ?: return null
        val previous = (_setlist.value.song(songId) ?: return null).cover
        if (previous == cover) return null
        updateSetlist { setlist -> setlist.withSongUpdated(songId) { it.withCover(cover) } }
        return previous
    }

    fun updateSongDetails(details: SongDetails) {
        val songId = editingId ?: return
        // A tela não conhece o tempo medido: ele fica (e só vale enquanto o BPM for o mesmo).
        updateSetlist { setlist ->
            setlist.withSongUpdated(songId) { it.withDetails(details.copy(beatGrid = details.beatGrid ?: it.details.beatGrid)) }
        }
    }

    /**
     * Tempo medido no áudio (TempoDetector) para a música [songId], começado quando o BPM dela era
     * [bpmWhenStarted]. BPM automático ([BeatGrid.autoBpm]): o BPM da música vira o medido.
     * Descartado se o BPM mudou enquanto media.
     */
    fun applyDetectedTempo(songId: String, grid: BeatGrid, bpmWhenStarted: Int?, signature: String? = null) {
        val song = _setlist.value.song(songId) ?: return
        if (song.details.bpm != bpmWhenStarted) return
        // Compasso medido só preenche o vazio: um compasso digitado nunca é trocado.
        val details = song.details.copy(
            bpm = grid.forBpm,
            beatGrid = grid,
            timeSignature = song.details.timeSignature ?: signature,
        )
        if (details == song.details) return
        updateSetlist { setlist -> setlist.withSongUpdated(songId) { it.withDetails(details) } }
    }

    /** "Ao terminar" da música em edição: parar (padrão) ou seguir para a próxima. */
    fun setEndAction(action: EndAction) {
        val songId = editingId ?: return
        updateSetlist { setlist -> setlist.withSongUpdated(songId) { it.copy(endAction = action) } }
    }

    /** "∞" do Master (Etapa 4.7): liga/desliga o "seguir na ordem" da música atual, sem abrir o editor. */
    fun toggleContinueAtEnd() {
        val current = _setlist.value.current ?: return
        val next = if (current.endAction == EndAction.Continue) EndAction.Stop else EndAction.Continue
        updateSetlist { setlist -> setlist.withSongUpdated(current.id) { it.copy(endAction = next) } }
    }

    // ---- Buses (Etapa 4.11), na música em edição ----

    /** Cria um bus; falso se o nome é inválido ou a música já tem o máximo. */
    fun addBus(name: String): Boolean {
        val songId = editingId ?: return false
        val before = _setlist.value.song(songId)?.buses?.size ?: return false
        updateSetlist { setlist -> setlist.withSongUpdated(songId) { it.withBusAdded(name) } }
        return (_setlist.value.song(songId)?.buses?.size ?: 0) > before
    }

    fun renameBus(busId: String, name: String) {
        val songId = editingId ?: return
        updateSetlist { setlist -> setlist.withSongUpdated(songId) { it.withBusRenamed(busId, name) } }
    }

    /** Apaga o bus: as faixas dele ficam sem bus, e o volume delas volta a ser só o fader de cada uma. */
    fun removeBus(busId: String) {
        val songId = editingId ?: return
        updateSetlist { setlist -> setlist.withSongUpdated(songId) { it.withoutBus(busId) } }
        pushMixIfCurrent(songId)
    }

    /** Põe a faixa no bus (nulo = sem bus); na música atual, o som muda na hora. */
    /** "Vai para o L (banda)" no modo dividido (Etapa 4.16.3); se é a música atual, vale na hora. */
    fun setTrackSplitLeft(trackId: String, left: Boolean) {
        val songId = editingId ?: return
        updateSetlist { setlist -> setlist.withSongUpdated(songId) { it.withTrackSplitLeft(trackId, left) } }
        val current = _setlist.value.current ?: return
        if (current.id != songId || needsLoading(current, transport.status.value)) return
        val ids = current.splitLeftIds
        scope.launch { transport.setSplitTracks(ids) }
    }

    /** Modo dividido ligado ou desligado (vem da placa escolhida). */
    fun setSplitMode(on: Boolean) {
        scope.launch { transport.setSplitMode(on) }
    }

    /** "Não transpor" de uma faixa da música em edição; se ela é a atual, vale na hora. */
    fun setTrackTransposeFixed(trackId: String, fixed: Boolean) {
        val songId = editingId ?: return
        updateSetlist { setlist -> setlist.withSongUpdated(songId) { it.withTrackTransposeFixed(trackId, fixed) } }
        pushTransposeIfCurrent(songId)
    }

    fun setTrackBus(trackId: String, busId: String?) {
        val songId = editingId ?: return
        updateSetlist { setlist -> setlist.withSongUpdated(songId) { it.withTrackBus(trackId, busId) } }
        pushMixIfCurrent(songId)
    }

    private fun pushMixIfCurrent(songId: String) {
        if (songId == _setlist.value.currentId) pushMix()
    }

    /** Saída do som escolhida no menu "Placa de áudio" (Etapa 4.16.2); 0 = automático. */
    fun setOutputDevice(deviceId: Int) {
        scope.launch { transport.setOutputDevice(deviceId) }
    }

    // ---- Pedal MIDI (Etapa 4.15) ----
    // Mesmas regras dos toques na tela: escolher música tocando deixa ela marcada para entrar
    // depois; seção tocando arma o salto no tempo; parado, vai na hora.

    fun togglePlayPause() {
        if (transport.status.value.state == TransportState.Playing) onPause() else onPlay()
    }

    /** Música seguinte (+1) ou anterior (−1) na ordem da setlist, a partir da atual. */
    fun selectAdjacentSong(delta: Int) {
        val setlist = _setlist.value
        val index = setlist.songs.indexOfFirst { it.id == setlist.currentId }
        if (index < 0) return
        setlist.songs.getOrNull(index + delta)?.let { selectSong(it.id) }
    }

    /** Seção seguinte (+1) ou anterior (−1) a partir da que está tocando. */
    fun jumpRelativeSection(delta: Int) {
        val current = _setlist.value.current ?: return
        val sections = current.sections
        if (sections.isEmpty()) return
        val at = sections.sectionAt(transport.status.value.displayMs)
        val index = at?.let { sections.indexOf(it) } ?: -1
        sections.getOrNull(index + delta)?.let { jumpToSection(it.id) }
    }

    /** "Ir para a seção N" (1 = a primeira da música). */
    fun jumpToSectionNumber(number: Int) {
        val current = _setlist.value.current ?: return
        current.sections.getOrNull(number - 1)?.let { jumpToSection(it.id) }
    }

    /** Loop da seção que está tocando (de novo: desliga), como o botão Loop do Master. */
    fun toggleLoopCurrentSection() {
        _loopSectionId.value?.let { return toggleLoop(it) }
        val current = _setlist.value.current ?: return
        current.sections.sectionAt(transport.status.value.displayMs)?.let { toggleLoop(it.id) }
    }

    // ---- Transpose (Etapa 4.14) ----

    /** Tom +1 / −1 da música atual (botões da barra e, depois, o pedal MIDI). */
    fun transposeUp() = changeTranspose(+1)

    fun transposeDown() = changeTranspose(-1)

    private fun changeTranspose(delta: Int) {
        val current = _setlist.value.current ?: return
        val next = (current.transpose + delta).coerceIn(MultitrackSession.MIN_TRANSPOSE, MultitrackSession.MAX_TRANSPOSE)
        if (next == current.transpose) return
        updateSetlist { setlist -> setlist.withSongUpdated(current.id) { it.withTranspose(next) } }
        pushTransposeIfCurrent(current.id)
    }

    /** Leva o tom e as faixas fixas da música ao motor, se ela é a carregada (senão, a carga leva). */
    private fun pushTransposeIfCurrent(songId: String) {
        val current = _setlist.value.current ?: return
        if (current.id != songId || needsLoading(current, transport.status.value)) return
        val semitones = current.transpose
        val fixed = current.transposeFixedIds
        scope.launch { transport.setTranspose(semitones, fixed) }
    }

    /** A ordem da lista é só visual: mover faixas não exige recarregar o áudio. */
    fun moveTrack(trackId: String, offset: Int) {
        val songId = editingId ?: return
        updateSetlist { setlist -> setlist.withSongUpdated(songId) { it.withTrackMoved(trackId, offset) } }
    }

    fun dismissMessage() {
        _session.update { it.copy(message = null) }
    }

    // ---- Transporte: ações do usuário ----

    /**
     * Pede o foco, carrega a música atual se ela mudou e toca. Depois de um stop (ou do fim da
     * música), a próxima marcada vira a atual. Sem foco, não toca e informa.
     */
    fun onPlay() {
        scope.launch {
            // Durante a troca automática a próxima já vai tocar.
            if (_switching.value) return@launch
            val state = transport.status.value.state
            if (!state.isBusy && state != TransportState.Paused) {
                // Depois de parar no meio de um crossfade, toca de novo a que estava entrando.
                if (replayEnteredOnPlay) replayEnteredOnPlay = false else updateSetlist { it.advanced() }
            }
            val session = _setlist.value.current ?: return@launch
            if (session.tracks.isEmpty()) return@launch
            val converting = session.tracks.count { it.needsConversion && _conversions.value[it.id] !is TrackConversionState.Gave }
            if (converting > 0) {
                _session.update { it.copy(message = SessionMessage.StillConverting(converting)) }
                return@launch
            }
            if (!holdsFocus) {
                if (!focus.request()) {
                    _interruption.value = PlaybackInterruption(InterruptionReason.FocusDenied)
                    return@launch
                }
                holdsFocus = true
            }
            _interruption.value = null
            // A mixagem da música vai antes da carga: o transporte a aplica assim que a sessão entra.
            transport.setMix(currentMix(), FaderCurve.toGain(_masterFader.value))
            if (needsLoading(session, transport.status.value)) transport.load(session)
            if (transport.status.value.isLoaded) transport.play()
            if (transport.status.value.state == TransportState.Playing) {
                serviceHost.onPlaybackStarted()
            } else {
                releaseFocus()
            }
        }
    }

    fun onPause() {
        _interruption.value = null
        cancelSwitch()
        scope.launch {
            transport.pause()
            releaseFocus()
        }
    }

    fun onStop() {
        _interruption.value = null
        cancelSwitch()
        scope.launch {
            transport.stop()
            releaseFocus()
        }
    }

    // ---- Avanço automático (Etapa 4.2) ----

    private fun cancelSwitch() {
        if (_switching.value) switchCancelled = true
    }

    /**
     * A música atual chegou ao fim com "seguir" (transporte em [TransportState.Finished], foco e
     * serviço mantidos). Escolhe a próxima ([Setlist.following]), carrega com a mixagem dela e toca.
     * Sem próxima, ou se ela não tiver faixa tocável, para e avisa (nunca pula em silêncio).
     */
    private fun startAutoAdvance() {
        if (_switching.value) return
        _switching.value = true
        switchCancelled = false
        scope.launch {
            try {
                // A marcação foi desfeita (e "seguir" está desligado) logo antes do fim: só para.
                if (!_setlist.value.continuesAtEnd) {
                    transport.stop()
                    return@launch
                }
                val target = _setlist.value.following
                val notice = when {
                    target == null -> InterruptionReason.SetlistEnded
                    !target.hasPlayableTracks -> InterruptionReason.NextUnplayable
                    else -> null
                }
                if (notice != null) {
                    _interruption.value = PlaybackInterruption(notice)
                    transport.stop()  // "Parado": o coletor de status libera o foco.
                    return@launch
                }
                updateSetlist { it.autoAdvanced() }
                val session = _setlist.value.current ?: return@launch
                transport.setMix(currentMix(), FaderCurve.toGain(_masterFader.value))
                transport.load(session)
                if (!switchCancelled && holdsFocus && transport.status.value.isLoaded) transport.play()
                if (transport.status.value.state != TransportState.Playing) releaseFocus()
            } finally {
                _switching.value = false
                switchCancelled = false
            }
        }
    }

    fun onSeek(positionMs: Long) {
        val current = transport.status.value
        if (current.isLoaded) {
            _previousPositionMs.value = current.displayMs
        }
        scope.launch { transport.seek(positionMs) }
    }

    fun returnToPreviousPosition() {
        val prev = _previousPositionMs.value ?: return
        val current = transport.status.value
        if (current.isLoaded) {
            _previousPositionMs.value = current.displayMs
        }
        scope.launch { transport.seek(prev) }
    }

    // ---- Seções da música atual (Etapa 3.9) ----

    /**
     * Posição que se ouve agora (já descontada a latência), para marcar uma seção. Nula se a música
     * atual não está carregada no motor. A tela chama no instante do toque, antes de abrir a escolha
     * do tipo, para a marca ficar onde o músico tocou.
     */
    fun currentSectionPosition(): Long? {
        val status = transport.status.value
        val current = _setlist.value.current ?: return null
        if (needsLoading(current, status)) return null
        return status.displayMs.coerceIn(0, status.durationMs)
    }

    /** Verso sem número recebe o próximo; nome livre inválido cancela. Não mexe no áudio. */
    fun addSection(startMs: Long, kind: SectionKind, number: Int? = null, customName: String? = null) {
        val current = _setlist.value.current ?: return
        val section = normalizedSection(
            Section(UUID.randomUUID().toString(), kind, startMs.coerceAtLeast(0), number, customName),
            current.sections,
        ) ?: return
        updateSetlist { setlist -> setlist.withSongUpdated(current.id) { it.withSectionAdded(section) } }
    }

    fun updateSection(sectionId: String, kind: SectionKind, number: Int? = null, customName: String? = null) {
        updateCurrentSection(sectionId) { section ->
            normalizedSection(section.copy(kind = kind, number = number, customName = customName), emptyList())
                ?.editedByUser(moved = false) ?: section
        }
    }

    fun moveSectionToCurrentPosition(sectionId: String) {
        val position = currentSectionPosition() ?: return
        updateCurrentSection(sectionId) { it.copy(startMs = position).editedByUser(moved = true) }
    }

    /** Ajuste fino; limitado ao início e, com a música carregada, à duração. */
    fun nudgeSection(sectionId: String, deltaMs: Long) {
        val status = transport.status.value
        val limit = if (status.isLoaded) status.durationMs else Long.MAX_VALUE
        updateCurrentSection(sectionId) { it.copy(startMs = (it.startMs + deltaMs).coerceIn(0, limit)).editedByUser(moved = true) }
    }

    fun removeSection(sectionId: String) {
        val current = _setlist.value.current ?: return
        updateSetlist { setlist -> setlist.withSongUpdated(current.id) { it.withoutSection(sectionId) } }
    }

    /**
     * Toque no marcador (Etapa 4.9). Tocando: arma o salto para o fim da seção atual, onde a música
     * continua no início da escolhida sem fade, com a emenda do loop; tocar de novo no mesmo marcador
     * cancela, e em outro troca o destino. O salto ocupa o lugar do loop. Pausado, parado ou no meio
     * de um crossfade: salta na hora com a busca de sempre (fade-out, nova posição, fade-in).
     */
    fun jumpToSection(sectionId: String) {
        val current = _setlist.value.current ?: return
        val section = current.sections.firstOrNull { it.id == sectionId } ?: return
        val status = transport.status.value
        if (needsLoading(current, status)) return
        if (status.isLoaded) {
            _previousPositionMs.value = status.displayMs
        }
        if (status.state != TransportState.Playing || status.transition?.phase == TransitionPhase.Running) {
            onSeek(section.startMs)
            return
        }
        if (_jumpSectionId.value == sectionId) {
            scope.launch {
                transport.cancelJump()
                // A menos de ≈ 1 s do ponto de saída o salto já está decidido e acontece.
                if (transport.status.value.jump == null) clearJumpState()
            }
            return
        }
        // A música acaba no fim do trecho tocado: a última seção vai até lá.
        val from = current.sections.sectionEndAfter(status.displayMs, status.playEndMs)
        // Com BPM, a chegada fica na mesma fase da batida da saída (o pulso não tropeça).
        val landing = jumpLandingMs(from, section.startMs, status.playEndMs, current.details.bpm)
        scope.launch {
            if (transport.armJump(from, landing)) {
                _jumpSectionId.value = sectionId
                jumpTargetMs = section.startMs
                clearLoopState()  // O salto substitui o loop.
            } else {
                onSeek(section.startMs)
            }
        }
    }

    private fun clearJumpState() {
        _jumpSectionId.value = null
        jumpTargetMs = null
    }

    /** A seção de destino mudou de lugar ou sumiu, ou a música mudou: cancela o salto. */
    private fun checkJumpStillValid() {
        val sectionId = _jumpSectionId.value ?: return
        val section = _setlist.value.current?.sections?.firstOrNull { it.id == sectionId }
        if (section == null || section.startMs != jumpTargetMs) {
            clearJumpState()
            scope.launch { transport.cancelJump() }
        }
    }

    private fun updateCurrentSection(sectionId: String, transform: (Section) -> Section) {
        val current = _setlist.value.current ?: return
        updateSetlist { setlist -> setlist.withSongUpdated(current.id) { it.withSectionUpdated(sectionId, transform) } }
    }

    private fun normalizedSection(section: Section, existing: List<Section>): Section? = when (section.kind) {
        SectionKind.Verse -> section.copy(number = section.number ?: existing.nextVerseNumber(), customName = null)
        SectionKind.Custom -> Section.validCustomName(section.customName.orEmpty())
            ?.let { section.copy(number = null, customName = it) }
        else -> section.copy(number = null, customName = null)
    }

    /**
     * Fade de performance com a duração escolhida: ao zerar o som o transporte para e volta ao
     * início (o foco é liberado pelo coletor de status). Stop, pausa e busca continuam valendo.
     */
    fun onFadeOut() {
        scope.launch { transport.fadeOut(_fadeDurationMs.value) }
    }

    fun setFadeDuration(durationMs: Int) {
        if (durationMs !in PlaybackPreferences.FadeDurationsMs) return
        preferences.fadeDurationMs = durationMs
        _fadeDurationMs.value = durationMs
    }

    // ---- Crossfade (Etapa 4.4) ----
    //
    // Vale quando a Etapa 4.2 avançaria (próxima marcada, ou "seguir" ligado): a próxima é montada no
    // motor uns segundos antes ([CROSSFADE_LEAD_MS] + duração do fim) e entra nos últimos segundos
    // da atual. Se não ficar pronta a tempo, falhar ou o crossfade estiver desligado, vale a troca da
    // 4.2 no fim. Stop, fade, interrupções e erros nunca avançam (o motor descarta a próxima no stop).

    // ---- Loop de seção (Etapa 4.6) ----
    //
    // Um loop por vez, só com a música atual carregada e fora de um crossfade. Tocar no loop da seção
    // em loop desliga (a passagem atual termina); em outra seção, troca. Stop desliga (no motor);
    // mover, ajustar ou apagar a seção, ou trocar de música, também. Não é salvo na setlist.

    fun toggleLoop(sectionId: String) {
        val current = _setlist.value.current ?: return
        val status = transport.status.value
        if (needsLoading(current, status) || status.transition?.phase == TransitionPhase.Running) return
        if (_loopSectionId.value == sectionId) {
            clearLoopState()
            scope.launch { transport.clearLoop() }
            return
        }
        val range = current.sections.loopRange(sectionId, status.playEndMs) ?: return
        // Com BPM, o trecho fecha num número inteiro de batidas: o início vai para a mesma fase da
        // batida do fim (até meia batida perto do marcador) e a volta não tropeça.
        val start = jumpLandingMs(range.second, range.first, status.playEndMs, current.details.bpm)
        scope.launch {
            if (transport.setLoop(start, range.second)) {
                _loopSectionId.value = sectionId
                loopRangeMs = range
                clearJumpState()  // O loop substitui o salto.
            }
        }
    }

    private fun clearLoopState() {
        _loopSectionId.value = null
        loopRangeMs = null
    }

    /** A seção em loop mudou de lugar, sumiu, ou a música atual mudou: desliga o loop. */
    private fun checkLoopStillValid() {
        val sectionId = _loopSectionId.value ?: return
        val current = _setlist.value.current
        val range = current?.sections?.loopRange(sectionId, transport.status.value.playEndMs)
        if (current == null || range != loopRangeMs) {
            clearLoopState()
            scope.launch { transport.clearLoop() }
        }
    }

    /** 0 desliga; 3, 5 ou 8 s. Global, lembrado entre sessões. */
    fun setCrossfade(durationMs: Int) {
        if (durationMs !in PlaybackPreferences.CrossfadeDurationsMs) return
        preferences.crossfadeMs = durationMs
        _crossfadeMs.value = durationMs
        evaluateCrossfade()
    }

    /**
     * Fade de volume (junto do Master): abaixa o volume de tudo até o silêncio na duração do Fade
     * (2, 4 ou 8 s) sem parar a música; tocar de novo volta ao volume cheio na mesma duração.
     */
    fun toggleVolumeFade() {
        val faded = !_volumeFaded.value
        _volumeFaded.value = faded
        val duration = _fadeDurationMs.value
        scope.launch { transport.setVolumeFade(if (faded) 0f else 1f, duration) }
    }

    private fun resetVolumeFade() {
        _volumeFaded.value = false
        scope.launch { transport.setVolumeFade(1f, 0) }
    }

    // ---- Metrônomo (Etapa 4.12) ----
    //
    // Ligado, toca junto da música no tempo dela (o 1º tempo é o início da 1ª seção) e, com a música
    // parada, toca sozinho. Precisa de BPM na música: sem BPM, nada toca (o menu deixa definir).

    fun toggleMetronome() {
        val on = !_metronomeEnabled.value
        _metronomeEnabled.value = on
        // Sozinho com a música parada: pede o foco de áudio como num play; desligado, devolve.
        if (!transport.status.value.state.isBusy) {
            if (on) {
                if (!holdsFocus) holdsFocus = focus.request()
            } else {
                releaseFocus()
            }
        }
        applyMetronome()
    }

    /** Modo, som, idioma e volume (valem para todas as músicas e ficam salvos). */
    fun updateMetronomeSettings(settings: MetronomeSettings) {
        val clamped = settings.copy(
            clickKit = settings.clickKit.coerceIn(0, MetronomeSettings.ClickKitNames.lastIndex),
            volume = settings.volume.coerceIn(0f, MetronomeSettings.MAX_VOLUME),
            pan = settings.pan.coerceIn(-1f, 1f),
        )
        preferences.metronomeSettings = clamped
        _metronomeSettings.value = clamped
        loadMetronomeVoices(clamped.language)
        applyMetronome()
    }

    /** Fader da faixa do metrônomo durante o arraste: vale na hora, gravado só no fim. */
    fun previewMetronomeVolume(volume: Float) {
        _metronomeSettings.value = _metronomeSettings.value.copy(volume = volume.coerceIn(0f, MetronomeSettings.MAX_VOLUME))
        applyMetronome()
    }

    /** R/L da faixa do metrônomo durante o arraste: vale na hora, gravado só no fim. */
    fun previewMetronomePan(pan: Float) {
        _metronomeSettings.value = _metronomeSettings.value.copy(pan = pan.coerceIn(-1f, 1f))
        applyMetronome()
    }

    fun toggleMetronomeMute() {
        _metronomeMuted.value = !_metronomeMuted.value
        applyMetronome()
    }

    // ---- Trecho tocado (Etapa 4.13) ----

    /**
     * Começo, fim e fades da música atual (alças da onda). Gravado na música e, com ela carregada,
     * aplicado na hora (fora do trecho, a posição vai para dentro dele). Uma próxima armada é
     * refeita, porque o ponto de entrada dela depende do fim da atual.
     */
    fun setSongTrim(trim: SongTrim) {
        val current = _setlist.value.current ?: return
        val status = transport.status.value
        val loaded = !needsLoading(current, status) && status.isLoaded
        val durationMs = if (loaded) status.durationMs else current.tracks.mapNotNull { it.metadata.durationMs }.maxOrNull() ?: 0
        val normalized = trim.normalized(durationMs)
        if (normalized == current.trim) return
        updateSetlist { setlist -> setlist.withSongUpdated(current.id) { it.copy(trim = normalized) } }
        if (!loaded) return
        val wasArmed = crossfadeKey != null
        crossfadeKey = null
        scope.launch {
            transport.setTrim(normalized)
            if (wasArmed) transport.cancelNext()
        }
    }

    /** Tempo e compasso do menu: gravados na música atual (os mesmos do Tom/BPM do editor). */
    fun setMetronomeTempo(bpm: Int?, timeSignature: String?) {
        val current = _setlist.value.current ?: return
        val details = current.details.copy(
            bpm = bpm?.coerceIn(SongDetails.MIN_BPM, SongDetails.MAX_BPM),
            timeSignature = timeSignature,
        )
        if (details == current.details) return
        updateSetlist { setlist -> setlist.withSongUpdated(current.id) { it.withDetails(details) } }
    }

    private fun applyMetronome() {
        val song = _setlist.value.current
        val config = MetronomeMath.config(
            _metronomeEnabled.value, _metronomeSettings.value, song?.details, song?.sections.orEmpty(), _metronomeMuted.value,
        )
        scope.launch { transport.setMetronome(config) }
    }

    /** Carrega (gerando na primeira vez) as vozes do idioma e entrega ao motor. */
    private fun loadMetronomeVoices(language: CountLanguage) {
        if (metronomeVoicesLanguage == language && _metronomeVoiceStatus.value == MetronomeVoiceStatus.Ready) return
        metronomeVoicesLanguage = language
        _metronomeVoiceStatus.value = MetronomeVoiceStatus.Loading
        scope.launch {
            val result = metronomeVoices(language)
            if (metronomeVoicesLanguage != language) return@launch  // Outro idioma escolhido nesse meio tempo.
            _metronomeVoiceStatus.value = when (result) {
                is VoiceLoadResult.Ready -> {
                    transport.setMetronomeVoices(result.clips)
                    MetronomeVoiceStatus.Ready
                }
                VoiceLoadResult.LanguageUnavailable -> MetronomeVoiceStatus.Unavailable
                VoiceLoadResult.Failed -> MetronomeVoiceStatus.Failed
            }
        }
    }

    private fun signatureOf(song: MultitrackSession): Set<String> = song.tracks.mapTo(mutableSetOf()) { it.sourceUri }

    private fun onTransportForCrossfade(status: TransportStatus) {
        if (status.transition?.phase == TransitionPhase.Running) {
            // A próxima entrou: a música carregada já é ela. A setlist acompanha (uma vez).
            val setlist = _setlist.value
            val current = setlist.current
            if (current == null || needsLoading(current, status)) {
                val entered = crossfadeKey?.takeIf { it.signature == status.loadedSignature }?.songId
                    ?: setlist.songs.firstOrNull { signatureOf(it) == status.loadedSignature }?.id
                if (entered != null) {
                    crossfadeKey = null
                    updateSetlist { it.autoAdvancedTo(entered) }
                    pushMix()  // A mixagem da nova (já no motor desde a preparação) segue valendo.
                }
            }
            return
        }
        evaluateCrossfade()
    }

    /** Mantém armada no motor a próxima certa (ou nenhuma). Chamado a cada mudança de status ou setlist. */
    private fun evaluateCrossfade() {
        if (crossfadePreparing) return
        val status = transport.status.value
        if (status.transition?.phase == TransitionPhase.Running) return
        // Pausada (pelo usuário ou por interrupção): a próxima armada continua como está.
        if (status.state == TransportState.Paused) return
        val setlist = _setlist.value
        val lengthMs = _crossfadeMs.value
        val current = setlist.current
        val target = setlist.following
        val armed = status.transition?.phase == TransitionPhase.Armed
        val wanted = when {
            lengthMs <= 0 || status.state != TransportState.Playing -> null
            current == null || needsLoading(current, status) -> null
            !setlist.continuesAtEnd || target == null || target.id == current.id || !target.hasPlayableTracks -> null
            else -> CrossfadeKey(target.id, signatureOf(target), lengthMs, target.trim, target.transpose, target.transposeFixedIds, target.splitLeftIds)
        }
        if (wanted == null) {
            // Nada deve ficar armado (desligado, desmarcada, parada). O stop já descarta no motor.
            val wasArmed = armed && status.state == TransportState.Playing
            crossfadeKey = null
            if (wasArmed) scope.launch { transport.cancelNext() }
            return
        }
        if (wanted == crossfadeKey) return  // Já armada (ou já falhou para este pedido: sem repetir).
        // Até o fim do trecho tocado, onde a atual termina.
        val remainingMs = status.playEndMs - status.positionMs
        if (remainingMs > lengthMs + CROSSFADE_LEAD_MS) return  // Ainda cedo: não ocupa memória à toa.
        crossfadeKey = wanted
        crossfadePreparing = true
        val gains = MixMath.effectiveGains(target!!.tracks, target.buses)
        val pans = target.tracks.associate { it.id to it.mix.pan }
        scope.launch {
            val result = try {
                transport.prepareNext(target, lengthMs, gains, pans)
            } finally {
                crossfadePreparing = false
            }
            // Pedido sem efeito (música mudou ou transição já começou): pode ser refeito.
            if ((result == PrepareNextResult.NoCurrent || result == PrepareNextResult.Busy) && crossfadeKey == wanted) {
                crossfadeKey = null
            }
            // A seleção pode ter mudado enquanto a próxima era montada.
            evaluateCrossfade()
        }
    }

    // ---- Mixer da música atual (Etapa 3.10) ----
    //
    // Durante o arrasto de um fader, "preview" só manda o ganho ao motor (sem gravar a setlist a cada
    // movimento); ao soltar, "set" salva. Mudo e solo salvam na hora.

    fun previewTrackFader(trackId: String, position: Float) = pushMix(trackOverride = trackId to position.coerceIn(0f, 1f))

    fun setTrackFader(trackId: String, position: Float) =
        updateCurrentTrackMix(trackId) { it.copy(fader = position.coerceIn(0f, 1f)) }

    fun previewTrackPan(trackId: String, pan: Float) = pushMix(panOverride = trackId to pan.coerceIn(-1f, 1f))

    fun setTrackPan(trackId: String, pan: Float) =
        updateCurrentTrackMix(trackId) { it.copy(pan = pan.coerceIn(-1f, 1f)) }

    fun toggleMute(trackId: String) = updateCurrentTrackMix(trackId) { it.copy(muted = !it.muted) }

    fun toggleSolo(trackId: String) = updateCurrentTrackMix(trackId) { it.copy(solo = !it.solo) }

    /** Botão TOM do mixer (Etapa 4.17.1): o "Não transpor" da faixa da música atual, na hora. */
    fun toggleTransposeFixed(trackId: String) {
        val current = _setlist.value.current ?: return
        val fixed = current.tracks.firstOrNull { it.id == trackId }?.transposeFixed ?: return
        updateSetlist { setlist -> setlist.withSongUpdated(current.id) { it.withTrackTransposeFixed(trackId, !fixed) } }
        pushTransposeIfCurrent(current.id)
    }

    fun previewMasterFader(position: Float) = pushMix(masterOverride = position.coerceIn(0f, 1f))

    // Buses no mixer (Etapa 4.11.3): mesmas regras das faixas (prévia no arrasto, grava ao soltar).

    fun previewBusFader(busId: String, position: Float) = pushMix(busOverride = busId to position.coerceIn(0f, 1f))

    fun setBusFader(busId: String, position: Float) = updateCurrentBusMix(busId) { it.copy(fader = position.coerceIn(0f, 1f)) }

    fun toggleBusMute(busId: String) = updateCurrentBusMix(busId) { it.copy(muted = !it.muted) }

    fun toggleBusSolo(busId: String) = updateCurrentBusMix(busId) { it.copy(solo = !it.solo) }

    private fun updateCurrentBusMix(busId: String, transform: (TrackMix) -> TrackMix) {
        val current = _setlist.value.current ?: return
        if (current.bus(busId) == null) return
        updateSetlist { setlist -> setlist.withSongUpdated(current.id) { it.withBusMix(busId, transform) } }
        pushMix()
    }

    fun setMasterFader(position: Float) {
        val p = position.coerceIn(0f, 1f)
        preferences.masterFader = p
        _masterFader.value = p
        pushMix()
    }

    private fun updateCurrentTrackMix(trackId: String, transform: (TrackMix) -> TrackMix) {
        val current = _setlist.value.current ?: return
        updateSetlist { setlist ->
            setlist.withSongUpdated(current.id) { song -> song.withTrackUpdated(trackId) { it.copy(mix = transform(it.mix)) } }
        }
        pushMix()
    }

    private fun currentMix(
        trackOverride: Pair<String, Float>? = null,
        busOverride: Pair<String, Float>? = null,
    ): Map<String, Float> {
        val song = _setlist.value.current
        val tracks = song?.tracks.orEmpty().map { track ->
            if (track.id == trackOverride?.first) track.copy(mix = track.mix.copy(fader = trackOverride.second)) else track
        }
        val buses = song?.buses.orEmpty().map { bus ->
            if (bus.id == busOverride?.first) bus.copy(mix = bus.mix.copy(fader = busOverride.second)) else bus
        }
        return MixMath.effectiveGains(tracks, buses)
    }

    private fun currentPans(panOverride: Pair<String, Float>? = null): Map<String, Float> {
        val song = _setlist.value.current ?: return emptyMap()
        return song.tracks.associate { track ->
            val pan = if (track.id == panOverride?.first) panOverride.second else track.mix.pan
            track.id to pan
        }
    }

    private fun pushMix(
        trackOverride: Pair<String, Float>? = null,
        panOverride: Pair<String, Float>? = null,
        masterOverride: Float? = null,
        busOverride: Pair<String, Float>? = null,
    ) {
        val gains = currentMix(trackOverride, busOverride)
        val pans = currentPans(panOverride)
        val master = FaderCurve.toGain(masterOverride ?: _masterFader.value)
        scope.launch { transport.setMix(gains, master, pans) }
    }

    /** "Encerrar" na notificação: para e libera as faixas carregadas. */
    fun onClose() {
        _interruption.value = null
        cancelSwitch()
        scope.launch {
            transport.unload()
            releaseFocus()
        }
    }

    // ---- Interrupções do sistema ----

    internal fun onFocusChange(change: FocusChange) {
        when (change) {
            FocusChange.LossTransient -> interrupt(InterruptionReason.FocusLossTransient)
            FocusChange.Loss -> {
                interrupt(InterruptionReason.FocusLoss)
                releaseFocus()
            }
            // O sistema reduz o volume sozinho; continuar tocando é o esperado ao vivo.
            FocusChange.LossTransientCanDuck -> Unit
            // Não retoma sozinho (ver política acima); o aviso continua até o usuário agir.
            FocusChange.Gain -> Unit
        }
    }

    internal fun onOutputEvent(event: OutputEvent) {
        when (event) {
            OutputEvent.BecomingNoisy -> interrupt(InterruptionReason.HeadphonesDisconnected)
            OutputEvent.OutputAdded -> _interruption.update { it?.copy(outputAvailable = true) }
            OutputEvent.OutputRemoved -> Unit  // Coberto por BecomingNoisy e pelo erro do stream.
        }
    }

    /** Pausa (com fade) só se estiver tocando, e registra o motivo. */
    private fun interrupt(reason: InterruptionReason) {
        // No meio da troca automática: a próxima carrega, mas não começa a tocar.
        if (_switching.value) {
            switchCancelled = true
            _interruption.value = PlaybackInterruption(reason)
            return
        }
        val playing = transport.status.value.state == TransportState.Playing
        if (!playing && reason != InterruptionReason.OutputLost) return
        _interruption.value = PlaybackInterruption(reason)
        if (playing) scope.launch { transport.pause() }
    }

    private fun releaseFocus() {
        if (holdsFocus) {
            focus.abandon()
            holdsFocus = false
        }
    }

    // ---- Auxiliares ----

    private fun updateSetlist(transform: (Setlist) -> Setlist) {
        _setlist.update(transform)
        publishEditor()
        scheduleConversions()
        refreshCopySizes()
    }

    // ---- Conversão (Etapa 4.19) ----

    /** Cópias apagadas por fora (dados do app limpos): a faixa volta a precisar de conversão. */
    private fun forgetMissingCopies() {
        val missing = _setlist.value.songs.flatMap { it.tracks }
            .filter { it.convertedUri != null && !converter.exists(it.convertedUri) }
            .mapTo(mutableSetOf()) { it.id }
        if (missing.isNotEmpty()) updateTracks(missing) { it.copy(convertedUri = null) }
    }

    /** Converte, uma por vez e em segundo plano, as faixas que ainda não têm cópia WAV. */
    private fun scheduleConversions() {
        if (conversionJob?.isActive == true) return
        if (nextToConvert() == null) return
        conversionJob = scope.launch {
            while (true) {
                val track = nextToConvert() ?: break
                convertTrack(track)
            }
        }
    }

    private fun nextToConvert(): SessionTrack? {
        val waiting = _session.value.formatChoice?.trackIds.orEmpty()
        return _setlist.value.songs.asSequence()
            .flatMap { it.tracks.asSequence() }
            .firstOrNull { it.needsConversion && it.id !in waiting && _conversions.value[it.id] !is TrackConversionState.Gave }
    }

    /**
     * Resposta à pergunta feita ao adicionar MP3 e outros formatos: [convert] = cópia WAV (como
     * antes); senão as faixas tocam direto, decodificadas na memória a cada carga.
     */
    fun answerFormatChoice(convert: Boolean) {
        val choice = _session.value.formatChoice ?: return
        _session.update { it.copy(formatChoice = null) }
        if (convert) scheduleConversions() else setPlayDirect(choice.trackIds, true)
    }

    /** Troca, no editor, entre a cópia WAV e a leitura direta de uma faixa em outro formato. */
    fun setTrackPlayDirect(trackId: String, direct: Boolean) {
        _conversions.update { it - trackId }  // Voltando para a cópia, tenta converter de novo.
        setPlayDirect(setOf(trackId), direct)
    }

    private fun setPlayDirect(ids: Set<String>, direct: Boolean) {
        val copies = _setlist.value.songs.flatMap { it.tracks }.filter { it.id in ids }.mapNotNull { it.convertedUri }
        updateTracks(ids) { track ->
            if (track.format == AudioFormat.WAV) track
            else if (direct) track.copy(playDirect = true, convertedUri = null)
            else track.copy(playDirect = false)
        }
        if (direct) copies.forEach(converter::delete)
        // A música atual parada: a próxima carga já usa a escolha nova.
        val current = _setlist.value.current
        if (current != null && current.tracks.any { it.id in ids } && !transport.status.value.state.isBusy) {
            scope.launch { transport.unload() }
        }
    }

    private suspend fun convertTrack(track: SessionTrack) {
        _conversions.update { it + (track.id to TrackConversionState.Converting(0f)) }
        var shown = 0f
        val result = converter.convert(track.id, track.sourceUri) { progress ->
            // Só atualiza a tela a cada 2%.
            if (progress - shown >= 0.02f || progress >= 1f) {
                shown = progress
                _conversions.update { it + (track.id to TrackConversionState.Converting(progress)) }
            }
        }
        when (result) {
            is TrackConversion.Done -> {
                _conversions.update { it - track.id }
                // Ainda na setlist e sem ter mudado para leitura direta durante a conversão.
                val stillThere = _setlist.value.songs.any { song -> song.tracks.any { it.id == track.id && !it.playDirect } }
                if (stillThere) updateTracks(setOf(track.id)) { it.copy(convertedUri = result.convertedUri) }
                else converter.delete(result.convertedUri)  // Removida durante a conversão.
            }
            is TrackConversion.NoSpace -> {
                _conversions.update { it + (track.id to TrackConversionState.NoSpace(result.neededBytes)) }
                _session.update { it.copy(message = SessionMessage.ConversionNoSpace(result.neededBytes)) }
            }
            is TrackConversion.Failed -> _conversions.update { it + (track.id to TrackConversionState.Failed(result.reason)) }
        }
    }

    /** Relê o tamanho das cópias quando o conjunto de faixas convertidas muda. */
    private fun refreshCopySizes() {
        val converted = _setlist.value.songs.flatMap { it.tracks }.filter { it.convertedUri != null }
        if (converted.mapTo(mutableSetOf()) { it.id } == _copyBytes.value.keys) return
        _copyBytes.value = converted.mapNotNull { track -> converter.sizeOf(track.convertedUri!!)?.let { track.id to it } }.toMap()
    }

    /** Muda as faixas [ids] em qualquer música da setlist. */
    private fun updateTracks(ids: Set<String>, transform: (SessionTrack) -> SessionTrack) {
        updateSetlist { setlist ->
            setlist.songs.filter { song -> song.tracks.any { it.id in ids } }.fold(setlist) { acc, song ->
                acc.withSongUpdated(song.id) { s -> s.copy(tracks = s.tracks.map { if (it.id in ids) transform(it) else it }) }
            }
        }
    }

    private fun publishEditor() {
        val song = editingId?.let { _setlist.value.song(it) }
        if (song == null) editingId = null
        _session.update { it.copy(session = song ?: NoSong) }
    }

    /** Libera a permissão de arquivos que nenhuma música da setlist usa mais. */
    private fun releaseUnused(tracks: List<SessionTrack>) {
        val used = _setlist.value.sourceUris()
        tracks.filter { it.metadata.persistentAccess && it.sourceUri !in used }
            .forEach { reader.releaseReadAccess(it.sourceUri) }
        // Cópias convertidas (Etapa 4.19) das faixas que saíram.
        val remaining = _setlist.value.songs.flatMap { it.tracks }.mapTo(mutableSetOf()) { it.id }
        tracks.filter { it.id !in remaining }.forEach { track ->
            track.convertedUri?.let(converter::delete)
            _conversions.update { it - track.id }
            _separations.update { it - track.id }  // Separando: o separador vê e cancela.
            _analyses.update { it - track.id }
            if (separator.owns(track.sourceUri) && track.sourceUri !in used) separator.delete(track.sourceUri)
        }
    }

    private fun warnIfNearPermissionLimit() {
        val used = _setlist.value.songs
            .flatMap { it.tracks }
            .filter { it.metadata.persistentAccess }
            .mapTo(mutableSetOf()) { it.sourceUri }
            .size
        if (used * 10 >= persistedUriLimit * 9) {
            _session.update { it.copy(message = SessionMessage.PermissionLimitNear(used, persistedUriLimit)) }
        }
    }

    private fun needsLoading(session: MultitrackSession, status: TransportStatus): Boolean =
        !status.isLoaded || status.loadedSignature != session.tracks.mapTo(mutableSetOf()) { it.sourceUri }

    /** Faixas adicionadas ou removidas na música atual invalidam o áudio carregado até o próximo play. */
    private suspend fun discardLoadedAudioIfOutdated() {
        val status = transport.status.value
        if (status.state == TransportState.Idle) return
        val current = _setlist.value.current
        if (current == null || needsLoading(current, status)) transport.unload()
    }

    private val TransportState.isBusy
        get() = this == TransportState.Playing || this == TransportState.Loading || this == TransportState.Finished

    private companion object {
        /** Nomes dos stems, na ordem do modelo (bateria, baixo, outros, vocais). */
        val STEM_NAMES = listOf("Bateria", "Baixo", "Outros", "Vocais")

        /** Exibida no editor quando não há música (setlist vazia). */
        val NoSong = MultitrackSession(id = "")

        /**
         * Antecedência com que a próxima é montada antes do início do crossfade: sobra tempo para abrir
         * os arquivos e pré-carregar (até 15 s no pior caso medido), sem ocupar memória a música toda.
         */
        const val CROSSFADE_LEAD_MS = 20_000L
    }
}

/** Estados em que o fade de volume volta ao normal (música parada, trocando ou sem música). */
private val VolumeFadeResetStates = setOf(
    TransportState.Stopped, TransportState.Finished, TransportState.Loading, TransportState.Idle, TransportState.Error,
)
