package com.matheus.trakvion.ui.performance

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.matheus.trakvion.playback.MeterLevels
import kotlinx.coroutines.flow.StateFlow
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import com.matheus.trakvion.ui.LocalLayoutSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.matheus.trakvion.R
import com.matheus.trakvion.audio.AudioFormat
import com.matheus.trakvion.playback.PlaybackInterruption
import com.matheus.trakvion.playback.TransitionPhase
import com.matheus.trakvion.playback.TransportState
import com.matheus.trakvion.playback.TransportStatus
import com.matheus.trakvion.session.MultitrackSession
import com.matheus.trakvion.session.EndAction
import com.matheus.trakvion.session.loopRange
import com.matheus.trakvion.session.nextVerseNumber
import com.matheus.trakvion.session.sectionAt
import com.matheus.trakvion.session.SessionMessage
import com.matheus.trakvion.session.SessionTrack
import com.matheus.trakvion.session.SongDetails
import com.matheus.trakvion.session.TrackMetadata
import com.matheus.trakvion.session.TrackValidation
import com.matheus.trakvion.setlist.Setlist
import com.matheus.trakvion.ui.library.PanelShape
import com.matheus.trakvion.ui.session.SessionNoticeCard
import com.matheus.trakvion.ui.theme.StageShapes
import com.matheus.trakvion.ui.theme.TrakvionTheme
import com.matheus.trakvion.waveform.SongWaveform

/** A partir desta largura, a barra de palco cabe numa linha só (Tab A em paisagem: 1280 dp). */

/**
 * Central de Performance, layout de palco (Etapa 3.8): barra de transporte no topo, setlist em
 * cards logo abaixo, linha do tempo em largura total e as faixas da música atual embaixo. O mesmo
 * arranjo vale em retrato; só o seletor de duração do fade desce para uma segunda linha.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PerformanceScreen(
    setlist: Setlist,
    message: SessionMessage?,
    isImporting: Boolean,
    transportStatus: TransportStatus,
    waveform: SongWaveform,
    interruption: PlaybackInterruption?,
    onPlay: () -> Unit,
    onPause: () -> Unit,
    onStop: () -> Unit,
    onSeek: (positionMs: Long) -> Unit,
    fadeDurationMs: Int,
    onFadeOut: () -> Unit,
    onFadeDurationChange: (Int) -> Unit,
    onSelectSong: (songId: String) -> Unit,
    onEditSong: (songId: String) -> Unit,
    onRemoveSong: (songId: String) -> Unit,
    onNewSong: () -> Unit,
    onDismissMessage: () -> Unit,
    modifier: Modifier = Modifier,
    sectionActions: SectionActions = SectionActions.None,
    masterFader: Float = com.matheus.trakvion.session.FaderCurve.UNITY,
    mixerActions: MixerActions = MixerActions.None,
    /** Avanço automático em andamento: "Trocando…" na barra. */
    switching: Boolean = false,
    /** Crossfade (Etapa 4.4): duração global (0 = desligado) e a escolha no menu ⋮. */
    crossfadeMs: Int = 0,
    onCrossfadeChange: (Int) -> Unit = {},
    /** Loop de seção (Etapa 4.6). */
    loopSectionId: String? = null,
    onToggleLoop: (sectionId: String) -> Unit = {},
    /** "∞" do Master: seguir na ordem da música atual (Etapa 4.7). */
    onToggleContinue: () -> Unit = {},
    /** Medidores de sinal (Etapa 4.8); coletados só no mixer, que é o único a redesenhar. */
    meters: StateFlow<MeterLevels> = MeterLevels.SilentFlow,
    /** Destino do salto armado (Etapa 4.9). */
    jumpSectionId: String? = null,
    /** Posição anterior para retorno na linha do tempo. */
    previousPositionMs: Long? = null,
    onReturnToPreviousPosition: () -> Unit = {},
    /** Menu "Placa de áudio" (Etapa 4.16). */
    onOpenAudioOutputs: () -> Unit = {},
    /** Menu MIDI (Etapa 4.15). */
    onOpenMidi: () -> Unit = {},
    /** Transpose da música atual (Etapa 4.14). */
    onTransposeUp: () -> Unit = {},
    onTransposeDown: () -> Unit = {},
    /** Começo, fim e fades da música atual (lápis da onda, Etapa 4.13). */
    onTrimChange: (com.matheus.trakvion.session.SongTrim) -> Unit = {},
    /** Metrônomo (Etapa 4.11). */
    metronomeActive: Boolean = false,
    onToggleMetronome: () -> Unit = {},
    /** Fade de volume junto do Master (abaixa sem parar). */
    volumeFadeActive: Boolean = false,
    onToggleVolumeFade: () -> Unit = {},
    onOpenMetronomeConfig: () -> Unit = {},
    /** Faixa do metrônomo no mixer (aparece com o MET ligado). */
    metronomeStrip: MetronomeStrip? = null,
) {
    val state = transportStatus.state
    val busy = state == TransportState.Playing || state == TransportState.Loading
    var showSetlist by rememberSaveable { mutableStateOf(false) }
    // Posição capturada no toque em "+ Seção" (a escolha do tipo vem depois) e seção em edição.
    var pendingSectionMs by rememberSaveable { mutableStateOf<Long?>(null) }
    var editingSectionId by rememberSaveable { mutableStateOf<String?>(null) }
    val sections = setlist.current?.sections.orEmpty()
    val currentSection = if (transportStatus.isLoaded) sections.sectionAt(transportStatus.displayMs) else null
    // Etapa 4.18: abaixo de 700 dp de altura a setlist vira uma fileira fina de nomes.
    val slimSetlist = LocalLayoutSize.current.slimSetlist

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
    ) { innerPadding ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            // Proporções da referência: barra (64 dp), setlist (faixa escura), forma de onda no centro
            // e o mixer com o resto da altura.
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                PerformanceTransportBar(
                    current = setlist.current,
                    jumpSectionId = jumpSectionId,
                    status = transportStatus,
                    onPlay = onPlay,
                    onPause = onPause,
                    onStop = onStop,
                    fadeDurationMs = fadeDurationMs,
                    onFadeOut = onFadeOut,
                    onFadeDurationChange = onFadeDurationChange,
                    onEdit = { setlist.currentId?.let(onEditSong) },
                    onOpenSetlist = { showSetlist = true },
                    currentSection = currentSection,
                    switching = switching,
                    crossfadeMs = crossfadeMs,
                    onCrossfadeChange = onCrossfadeChange,
                    onOpenMetronomeConfig = onOpenMetronomeConfig,
                    onTransposeUp = onTransposeUp,
                    onTransposeDown = onTransposeDown,
                    onOpenAudioOutputs = onOpenAudioOutputs,
                    onOpenMidi = onOpenMidi,
                )
                // Interrupção, erro e faixas excluídas: só ocupam espaço quando existem.
                TransportNotices(transportStatus, interruption)
                // O relatório de importação aparece no editor; aqui só avisos da setlist.
                message?.takeUnless { it is SessionMessage.ImportFinished }?.let {
                    SessionNoticeCard(it, onDismissMessage)
                }
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = StageShapes.Panel,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    val strip: @Composable (Modifier) -> Unit = { stripModifier ->
                        SetlistStrip(
                            setlist = setlist,
                            newSongEnabled = !isImporting,
                            onSelect = onSelectSong,
                            onEdit = onEditSong,
                            onNewSong = onNewSong,
                            modifier = stripModifier,
                            crossfadeMs = crossfadeMs,
                            onRemove = onRemoveSong,
                            removeBlockedId = setlist.currentId.takeIf { busy || switching },
                            slim = slimSetlist,
                        )
                    }
                    if (slimSetlist) {
                        strip(Modifier.padding(horizontal = 6.dp, vertical = 4.dp))
                    } else {
                        strip(Modifier.padding(horizontal = 8.dp, vertical = 6.dp))
                    }
                }
                TimelinePanel(
                    status = transportStatus,
                    waveform = waveform,
                    onSeek = onSeek,
                    sections = sections,
                    details = setlist.current?.details,
                    onAddSection = { sectionActions.capturePosition()?.let { pendingSectionMs = it } },
                    onJumpToSection = sectionActions.jump,
                    onEditSection = { editingSectionId = it },
                    loopSectionId = loopSectionId,
                    jumpSectionId = jumpSectionId,
                    onToggleLoop = onToggleLoop,
                    previousPositionMs = previousPositionMs,
                    onReturnToPreviousPosition = onReturnToPreviousPosition,
                    trim = setlist.current?.trim ?: com.matheus.trakvion.session.SongTrim(),
                    onTrimChange = onTrimChange,
                )
                // Painel do Master (Etapa 4.7): Loop da seção que está tocando e ∞ (seguir) da música atual.
                var showPanControls by rememberSaveable { mutableStateOf(false) }
                // BUSES (Etapa 4.11.3): o mixer mostra os buses; sem buses, as faixas.
                var showBuses by rememberSaveable { mutableStateOf(false) }
                val hasBuses = setlist.current?.buses?.isNotEmpty() == true
                val loopableSection = currentSection?.takeIf {
                    transportStatus.transition?.phase != TransitionPhase.Running &&
                        sections.loopRange(it.id, transportStatus.playEndMs) != null
                }
                val masterControls = MasterControls(
                    loopActive = loopSectionId != null,
                    loopAvailable = loopableSection != null,
                    onLoop = { (loopSectionId ?: loopableSection?.id)?.let(onToggleLoop) },
                    metronomeActive = metronomeActive,
                    metronomeAvailable = setlist.current != null,
                    // Sem BPM na música não há o que tocar: o toque abre o menu para definir o tempo.
                    onToggleMetronome = { if (setlist.current?.details?.bpm == null && !metronomeActive) onOpenMetronomeConfig() else onToggleMetronome() },
                    onMetronomeMenu = onOpenMetronomeConfig,
                    metronomeStrip = metronomeStrip,
                    continueActive = setlist.current?.endAction == EndAction.Continue,
                    continueAvailable = setlist.current != null,
                    onContinue = onToggleContinue,
                    rlActive = showPanControls,
                    busesActive = showBuses && hasBuses,
                    busesAvailable = hasBuses,
                    onToggleBuses = { showBuses = !showBuses },
                    onToggleRl = { showPanControls = !showPanControls },
                    volumeFadeActive = volumeFadeActive,
                    volumeFadeAvailable = setlist.current != null,
                    onVolumeFade = onToggleVolumeFade,
                )
                TracksArea(Modifier.fillMaxSize()) {
                    val levels by meters.collectAsStateWithLifecycle()
                    TracksPanel(setlist.current, masterFader, mixerActions, masterControls = masterControls, meters = levels)
                }
            }
        }
    }

    pendingSectionMs?.let { position ->
        SectionPickerDialog(
            positionMs = position,
            nextVerseNumber = sections.nextVerseNumber(),
            onPick = { kind, number, name ->
                sectionActions.add(position, kind, number, name)
                pendingSectionMs = null
            },
            onDismiss = { pendingSectionMs = null },
        )
    }

    editingSectionId?.let { id ->
        val section = sections.firstOrNull { it.id == id }
        if (section == null) {
            editingSectionId = null
        } else {
            SectionEditDialog(
                section = section,
                canMoveHere = transportStatus.isLoaded,
                onChange = { kind, number, name -> sectionActions.update(id, kind, number, name) },
                onMoveHere = { sectionActions.moveHere(id) },
                onNudge = { delta -> sectionActions.nudge(id, delta) },
                onDelete = {
                    sectionActions.remove(id)
                    editingSectionId = null
                },
                onDismiss = { editingSectionId = null },
            )
        }
    }

    if (showSetlist) {
        ModalBottomSheet(onDismissRequest = { showSetlist = false }) {
            SetlistPanel(
                setlist = setlist,
                transportBusy = busy,
                newSongEnabled = !isImporting,
                onSelect = onSelectSong,
                onEdit = {
                    showSetlist = false
                    onEditSong(it)
                },
                onRemove = onRemoveSong,
                onNewSong = {
                    showSetlist = false
                    onNewSong()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 560.dp)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}

/**
 * Área D: faixas da música atual. Volume, mudo e solo (o mixer) entram em etapa própria, quando o
 * motor tiver suporte; até lá não há fader decorativo.
 */
@Composable
private fun TracksArea(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Surface(
        modifier = modifier,
        shape = PanelShape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        // Sem título: a altura toda vai para os faders (o mixer fala por si).
        content()
    }
}

@Preview(name = "Tab A paisagem", widthDp = 1280, heightDp = 752, showBackground = true, backgroundColor = 0xFF050505)
@Preview(name = "Tab A retrato", widthDp = 800, heightDp = 1208, showBackground = true, backgroundColor = 0xFF050505)
@Composable
private fun PerformanceScreenPreview() {
    fun track(id: String, name: String) = SessionTrack(
        id, "content://preview/$id", name, AudioFormat.WAV,
        TrackMetadata(durationMs = 340_000, sampleRateHz = 44_100, channelCount = 2), TrackValidation.Decodable,
    )
    val songs = listOf(
        MultitrackSession(
            "1", "Abertura", listOf(track("a", "Click.wav"), track("b", "Guia.wav"), track("c", "Pad.wav")),
            SongDetails(key = "C", bpm = 75, timeSignature = "4/4"),
        ),
        MultitrackSession("2", "Grande é o Senhor", listOf(track("d", "Bateria.wav")), SongDetails(key = "Ab")),
        MultitrackSession("3", null, emptyList()),
    )
    TrakvionTheme {
        PerformanceScreen(
            setlist = Setlist(songs, currentId = "1", nextId = "2"),
            message = null,
            isImporting = false,
            transportStatus = TransportStatus(
                state = TransportState.Playing,
                positionFrames = 2_646_000,
                totalFrames = 14_994_000,
                sampleRate = 44_100,
            ),
            waveform = SongWaveform.None,
            interruption = null,
            onPlay = {},
            onPause = {},
            onStop = {},
            onSeek = {},
            fadeDurationMs = 4_000,
            onFadeOut = {},
            onFadeDurationChange = {},
            onSelectSong = {},
            onEditSong = {},
            onRemoveSong = {},
            onNewSong = {},
            onDismissMessage = {},
        )
    }
}
