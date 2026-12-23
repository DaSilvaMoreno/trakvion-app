package com.matheus.trakvion.ui.session

import com.matheus.trakvion.audio.convert.TrackConversionState
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.matheus.trakvion.cover.CoverStore
import com.matheus.trakvion.cover.OnlineCoverFinder
import com.matheus.trakvion.metronome.MetronomeSettings
import com.matheus.trakvion.metronome.MetronomeVoiceStatus
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.matheus.trakvion.playback.PlaybackController
import com.matheus.trakvion.playback.PlaybackInterruption
import com.matheus.trakvion.playback.MeterLevels
import com.matheus.trakvion.playback.TransportStatus
import com.matheus.trakvion.session.EndAction
import com.matheus.trakvion.session.SectionKind
import com.matheus.trakvion.session.SessionUiState
import com.matheus.trakvion.session.SongDetails
import com.matheus.trakvion.setlist.Setlist
import com.matheus.trakvion.waveform.SongWaveform
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Ponte entre a tela e o PlaybackController (dono da sessão e do motor, um por processo). O
 * ViewModel não é mais dono de nada: fechar a tela não interrompe o áudio nem descarta a sessão,
 * e ao voltar a tela mostra o mesmo estado.
 */
class SessionViewModel(
    private val controller: PlaybackController,
    /** Forma de onda da música atual (Etapa 3.7). */
    val waveform: StateFlow<SongWaveform> = MutableStateFlow(SongWaveform.None),
    /** Capas dos cards (Etapa 4.10); nulo nos testes e prévias. */
    private val covers: CoverStore? = null,
    /** Capa automática pela internet ao dar nome à música; nulo nos testes e prévias. */
    private val coverFinder: OnlineCoverFinder? = null,
) : ViewModel() {

    /** Pasta das capas, para a tela ler as imagens. */
    val coverDir: File? = covers?.dir

    /** Capa da música em edição a partir da foto escolhida no seletor (cópia reduzida, guardada pelo app). */
    fun setCover(uri: String) {
        val store = covers ?: return
        viewModelScope.launch {
            val name = withContext(Dispatchers.IO) { store.import(uri) }
            if (name == null) {
                controller.onCoverFailed()
            } else {
                val previous = controller.setSongCover(name)
                withContext(Dispatchers.IO) { store.delete(previous) }
            }
        }
    }

    fun removeCover() {
        val previous = controller.setSongCover(null)
        val store = covers ?: return
        viewModelScope.launch(Dispatchers.IO) { store.delete(previous) }
    }


    val setlist: StateFlow<Setlist> = controller.setlist
    val uiState: StateFlow<SessionUiState> = controller.session
    val transportStatus: StateFlow<TransportStatus> = controller.transport.status
    /** Medidores de sinal (Etapa 4.8), lidos junto com a posição enquanto toca. */
    val meters: StateFlow<MeterLevels> = controller.transport.meters
    /** Faixas em conversão para WAV (Etapa 4.19). */
    val conversions: StateFlow<Map<String, TrackConversionState>> = controller.conversions
    /** Tamanho das cópias WAV por faixa (Etapa 4.19.3). */
    val copyBytes: StateFlow<Map<String, Long>> = controller.copyBytes
    /** Separações por IA em andamento ou que falharam, por faixa. */
    val separations: StateFlow<Map<String, com.matheus.trakvion.separation.SeparationState>> = controller.separations
    val separatorAvailable: Boolean get() = controller.separatorAvailable

    /** Análises de estrutura por IA, por faixa. */
    val analyses: StateFlow<Map<String, com.matheus.trakvion.analysis.AnalysisState>> = controller.analyses
    val analyzerAvailable: Boolean get() = controller.analyzerAvailable
    /** Leitura da voz guia (partes pelos anúncios falados). */
    val guideAvailable: Boolean get() = controller.guideAvailable
    val interruption: StateFlow<PlaybackInterruption?> = controller.interruption
    val fadeDurationMs: StateFlow<Int> = controller.fadeDurationMs
    val switching: StateFlow<Boolean> = controller.switching
    val crossfadeMs: StateFlow<Int> = controller.crossfadeMs
    val loopSectionId: StateFlow<String?> = controller.loopSectionId
    /** Destino do salto armado (Etapa 4.9). */
    val jumpSectionId: StateFlow<String?> = controller.jumpSectionId
    val previousPositionMs: StateFlow<Long?> = controller.previousPositionMs
    val metronomeEnabled: StateFlow<Boolean> = controller.metronomeEnabled
    val volumeFaded: StateFlow<Boolean> = controller.volumeFaded
    val metronomeSettings: StateFlow<MetronomeSettings> = controller.metronomeSettings
    val metronomeVoiceStatus: StateFlow<MetronomeVoiceStatus> = controller.metronomeVoiceStatus
    val metronomeMuted: StateFlow<Boolean> = controller.metronomeMuted

    fun onNewSong(uris: List<String>) = controller.onNewSong(uris)
    fun selectSong(songId: String) = controller.selectSong(songId)
    fun removeSong(songId: String) = controller.removeSong(songId)
    fun editSong(songId: String) {
        controller.editSong(songId)
        // Música com nome e sem capa (a busca pode ter falhado sem internet): tenta de novo.
        fetchCover(uiState.value.session.name)
    }

    fun onSourcesPicked(uris: List<String>) = controller.onSourcesPicked(uris)
    fun onPickerUnavailable() = controller.onPickerUnavailable()
    fun removeTrack(trackId: String) = controller.removeTrack(trackId)
    fun clearSession() = controller.clearSession()
    /** Nomes que a busca de capa respondeu sem resultado (não pergunta de novo nesta execução). */
    private val coverNotFound = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    fun renameSession(name: String?) {
        controller.renameSession(name)
        fetchCover(name)
    }

    /**
     * Música sem capa recebeu um nome: procura a capa na internet e coloca sozinha. Não troca uma
     * capa escolhida pelo usuário (nem uma escolhida enquanto a busca acontecia).
     */
    private fun fetchCover(name: String?) {
        val store = covers ?: return
        val finder = coverFinder ?: return
        val song = uiState.value.session
        if (song.cover != null || name.isNullOrBlank() || name in coverNotFound) return
        viewModelScope.launch {
            val file = withContext(Dispatchers.IO) {
                when (val result = finder.find(name)) {
                    is OnlineCoverFinder.Result.Found -> store.importBytes(result.bytes)
                    OnlineCoverFinder.Result.NotFound -> null.also { coverNotFound += name }
                    OnlineCoverFinder.Result.Offline -> null  // Tenta de novo na próxima vez que abrir o editor.
                }
            } ?: return@launch
            val now = uiState.value.session
            if (now.id != song.id || now.cover != null) {
                withContext(Dispatchers.IO) { store.delete(file) }
                return@launch
            }
            controller.setSongCover(file)
        }
    }
    fun renameTrack(trackId: String, name: String?) = controller.renameTrack(trackId, name)
    fun separateTrack(trackId: String) = controller.separateTrack(trackId)

    fun analyzeTrack(trackId: String) = controller.analyzeTrack(trackId)

    fun readGuide(trackId: String) = controller.readGuide(trackId)

    /** Faixa de origem de um stem da separação (nulo para as outras faixas). */
    fun separationOriginalId(uri: String): String? = controller.separationOriginalId(uri)

    fun applyAnalysis(trackId: String, chosen: List<com.matheus.trakvion.analysis.SectionSuggestion>, applyTempo: Boolean) =
        controller.applyAnalysis(trackId, chosen, applyTempo)

    fun dismissAnalysis(trackId: String) = controller.dismissAnalysis(trackId)
    fun updateSongDetails(details: SongDetails) = controller.updateSongDetails(details)
    fun setEndAction(action: EndAction) = controller.setEndAction(action)
    fun moveTrack(trackId: String, offset: Int) = controller.moveTrack(trackId, offset)
    fun addBus(name: String) = controller.addBus(name)
    fun renameBus(busId: String, name: String) = controller.renameBus(busId, name)
    fun removeBus(busId: String) = controller.removeBus(busId)
    fun setTrackBus(trackId: String, busId: String?) = controller.setTrackBus(trackId, busId)
    fun setTrackTransposeFixed(trackId: String, fixed: Boolean) = controller.setTrackTransposeFixed(trackId, fixed)
    fun setTrackSplitLeft(trackId: String, left: Boolean) = controller.setTrackSplitLeft(trackId, left)
    fun setTrackPlayDirect(trackId: String, direct: Boolean) = controller.setTrackPlayDirect(trackId, direct)
    fun answerFormatChoice(convert: Boolean) = controller.answerFormatChoice(convert)
    fun transposeUp() = controller.transposeUp()
    fun transposeDown() = controller.transposeDown()
    fun dismissMessage() = controller.dismissMessage()

    fun onPlay() = controller.onPlay()
    fun onPause() = controller.onPause()
    fun onStop() = controller.onStop()
    fun onSeek(positionMs: Long) = controller.onSeek(positionMs)
    fun currentSectionPosition() = controller.currentSectionPosition()
    fun addSection(startMs: Long, kind: SectionKind, number: Int?, customName: String?) =
        controller.addSection(startMs, kind, number, customName)
    fun updateSection(sectionId: String, kind: SectionKind, number: Int?, customName: String?) =
        controller.updateSection(sectionId, kind, number, customName)
    fun moveSectionToCurrentPosition(sectionId: String) = controller.moveSectionToCurrentPosition(sectionId)
    fun nudgeSection(sectionId: String, deltaMs: Long) = controller.nudgeSection(sectionId, deltaMs)
    fun removeSection(sectionId: String) = controller.removeSection(sectionId)
    fun jumpToSection(sectionId: String) = controller.jumpToSection(sectionId)
    fun returnToPreviousPosition() = controller.returnToPreviousPosition()
    fun setSongTrim(trim: com.matheus.trakvion.session.SongTrim) = controller.setSongTrim(trim)
    fun onFadeOut() = controller.onFadeOut()
    val masterFader: StateFlow<Float> = controller.masterFader
    fun previewTrackFader(trackId: String, position: Float) = controller.previewTrackFader(trackId, position)
    fun setTrackFader(trackId: String, position: Float) = controller.setTrackFader(trackId, position)
    fun previewTrackPan(trackId: String, pan: Float) = controller.previewTrackPan(trackId, pan)
    fun setTrackPan(trackId: String, pan: Float) = controller.setTrackPan(trackId, pan)
    fun toggleMute(trackId: String) = controller.toggleMute(trackId)
    fun toggleSolo(trackId: String) = controller.toggleSolo(trackId)
    fun toggleTransposeFixed(trackId: String) = controller.toggleTransposeFixed(trackId)
    fun previewMasterFader(position: Float) = controller.previewMasterFader(position)
    fun previewBusFader(busId: String, position: Float) = controller.previewBusFader(busId, position)
    fun setBusFader(busId: String, position: Float) = controller.setBusFader(busId, position)
    fun toggleBusMute(busId: String) = controller.toggleBusMute(busId)
    fun toggleBusSolo(busId: String) = controller.toggleBusSolo(busId)
    fun setMasterFader(position: Float) = controller.setMasterFader(position)
    fun setFadeDuration(durationMs: Int) = controller.setFadeDuration(durationMs)
    fun setCrossfade(durationMs: Int) = controller.setCrossfade(durationMs)
    fun toggleLoop(sectionId: String) = controller.toggleLoop(sectionId)
    fun toggleMetronome() = controller.toggleMetronome()
    fun toggleVolumeFade() = controller.toggleVolumeFade()
    fun updateMetronomeSettings(settings: MetronomeSettings) = controller.updateMetronomeSettings(settings)
    fun setMetronomeTempo(bpm: Int?, timeSignature: String?) = controller.setMetronomeTempo(bpm, timeSignature)
    fun previewMetronomeVolume(volume: Float) = controller.previewMetronomeVolume(volume)
    fun commitMetronomeVolume(volume: Float) =
        controller.updateMetronomeSettings(controller.metronomeSettings.value.copy(volume = volume))
    fun toggleMetronomeMute() = controller.toggleMetronomeMute()
    fun previewMetronomePan(pan: Float) = controller.previewMetronomePan(pan)
    fun commitMetronomePan(pan: Float) =
        controller.updateMetronomeSettings(controller.metronomeSettings.value.copy(pan = pan))
    fun toggleContinueAtEnd() = controller.toggleContinueAtEnd()
}
