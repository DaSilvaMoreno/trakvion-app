package com.matheus.trakvion.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.matheus.trakvion.cover.OnlineCoverFinder
import com.matheus.trakvion.desktop.DesktopApp
import com.matheus.trakvion.desktop.DesktopNative
import com.matheus.trakvion.desktop.uriOf
import com.matheus.trakvion.playback.TransportState
import com.matheus.trakvion.playback.probeAudioOutput
import com.matheus.trakvion.ui.performance.AudioOutputsDialog
import com.matheus.trakvion.ui.performance.MetronomeMenu
import com.matheus.trakvion.ui.performance.MetronomeStrip
import com.matheus.trakvion.ui.performance.MidiDialog
import com.matheus.trakvion.ui.performance.MixerActions
import com.matheus.trakvion.ui.performance.PerformanceScreen
import com.matheus.trakvion.ui.performance.SectionActions
import com.matheus.trakvion.ui.session.BusActions
import com.matheus.trakvion.ui.session.SessionScreen
import com.matheus.trakvion.ui.session.SessionViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.FileDialog
import java.awt.Frame
import java.io.File

private enum class AppScreen { Performance, EditSong }

/** O que fazer com os arquivos escolhidos no seletor. */
private enum class PickTarget { NewSong, AddTracks }

/** Extensões aceitas no seletor de faixas do Windows. */
private val trackExtensions = setOf("wav", "wave", "mp3")
private val imageExtensions = setOf("jpg", "jpeg", "png", "bmp", "gif")

/** Seletor de arquivos do sistema; lista vazia se cancelar. */
private fun pickFiles(title: String, multiple: Boolean, extensions: Set<String>): List<File> {
    val dialog = FileDialog(null as Frame?, title, FileDialog.LOAD).apply {
        isMultipleMode = multiple
        // No Windows o filtro do FileDialog vem do "file" (padrão *.ext;*.ext); no Mac, só do FilenameFilter.
        if (!com.matheus.trakvion.desktop.DesktopPlatform.isMac) file = extensions.joinToString(";") { "*.$it" }
        setFilenameFilter { _, name -> name.substringAfterLast('.', "").lowercase() in extensions }
        isVisible = true
    }
    return dialog.files.orEmpty().filter { it.isFile && it.extension.lowercase() in extensions }
}

/**
 * Versão PC de ui/TrakvionApp.kt: as mesmas telas (Central de Performance e editor), com o seletor
 * de arquivos do sistema e a busca do pedal Bluetooth do PC no lugar das janelas do Android.
 */
@Composable
fun TrakvionApp(
    viewModel: SessionViewModel = remember {
        SessionViewModel(DesktopApp.playback, DesktopApp.waveforms.current, DesktopApp.covers, OnlineCoverFinder())
    },
) {
    val setlist by viewModel.setlist.collectAsStateWithLifecycle()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val transportStatus by viewModel.transportStatus.collectAsStateWithLifecycle()
    val interruption by viewModel.interruption.collectAsStateWithLifecycle()
    val switching by viewModel.switching.collectAsStateWithLifecycle()
    val crossfadeMs by viewModel.crossfadeMs.collectAsStateWithLifecycle()
    val loopSectionId by viewModel.loopSectionId.collectAsStateWithLifecycle()
    val jumpSectionId by viewModel.jumpSectionId.collectAsStateWithLifecycle()
    val fadeDurationMs by viewModel.fadeDurationMs.collectAsStateWithLifecycle()
    val waveform by viewModel.waveform.collectAsStateWithLifecycle()
    val masterFader by viewModel.masterFader.collectAsStateWithLifecycle()
    var screen by remember { mutableStateOf(AppScreen.Performance) }

    val playing = transportStatus.state == TransportState.Playing || transportStatus.state == TransportState.Loading ||
        transportStatus.state == TransportState.Finished

    val launchPicker: (PickTarget) -> Unit = { target ->
        val picked = pickFiles("Escolher faixas (WAV ou MP3)", multiple = true, extensions = trackExtensions).map(::uriOf)
        if (picked.isNotEmpty()) {
            when (target) {
                PickTarget.NewSong -> viewModel.onNewSong(picked)
                PickTarget.AddTracks -> viewModel.onSourcesPicked(picked)
            }
            screen = AppScreen.EditSong
        }
    }

    var showMetronomeConfig by remember { mutableStateOf(false) }
    var showAudioOutputs by remember { mutableStateOf(false) }
    var showMidi by remember { mutableStateOf(false) }
    /** Janela de pareamento do pedal Bluetooth aberta; o valor é o "mostrar todos". */
    var bluetoothPicker by remember { mutableStateOf<Boolean?>(null) }
    val outputsDirectory = DesktopApp.outputs
    val outputRouting = DesktopApp.outputRouting
    val midi = DesktopApp.midi

    CompositionLocalProvider(LocalCoverDir provides viewModel.coverDir) { ProvideLayoutSize {
        when (screen) {
            AppScreen.Performance -> PerformanceScreen(
                setlist = setlist,
                message = uiState.message,
                isImporting = uiState.isImporting,
                transportStatus = transportStatus,
                waveform = waveform,
                interruption = interruption,
                onPlay = viewModel::onPlay,
                onPause = viewModel::onPause,
                onStop = viewModel::onStop,
                onSeek = viewModel::onSeek,
                fadeDurationMs = fadeDurationMs,
                onFadeOut = viewModel::onFadeOut,
                onFadeDurationChange = viewModel::setFadeDuration,
                onSelectSong = viewModel::selectSong,
                onEditSong = { songId ->
                    viewModel.editSong(songId)
                    screen = AppScreen.EditSong
                },
                onRemoveSong = viewModel::removeSong,
                onNewSong = { launchPicker(PickTarget.NewSong) },
                onDismissMessage = viewModel::dismissMessage,
                sectionActions = SectionActions(
                    capturePosition = viewModel::currentSectionPosition,
                    add = viewModel::addSection,
                    update = viewModel::updateSection,
                    moveHere = viewModel::moveSectionToCurrentPosition,
                    nudge = viewModel::nudgeSection,
                    remove = viewModel::removeSection,
                    jump = viewModel::jumpToSection,
                ),
                masterFader = masterFader,
                mixerActions = MixerActions(
                    previewTrack = viewModel::previewTrackFader,
                    commitTrack = viewModel::setTrackFader,
                    previewPan = viewModel::previewTrackPan,
                    commitPan = viewModel::setTrackPan,
                    toggleMute = viewModel::toggleMute,
                    toggleSolo = viewModel::toggleSolo,
                    toggleTransposeFixed = viewModel::toggleTransposeFixed,
                    previewMaster = viewModel::previewMasterFader,
                    commitMaster = viewModel::setMasterFader,
                    previewBus = viewModel::previewBusFader,
                    commitBus = viewModel::setBusFader,
                    toggleBusMute = viewModel::toggleBusMute,
                    toggleBusSolo = viewModel::toggleBusSolo,
                ),
                switching = switching,
                crossfadeMs = crossfadeMs,
                onCrossfadeChange = viewModel::setCrossfade,
                loopSectionId = loopSectionId,
                onToggleLoop = viewModel::toggleLoop,
                onToggleContinue = viewModel::toggleContinueAtEnd,
                meters = viewModel.meters,
                jumpSectionId = jumpSectionId,
                previousPositionMs = viewModel.previousPositionMs.collectAsStateWithLifecycle().value,
                onReturnToPreviousPosition = viewModel::returnToPreviousPosition,
                onTrimChange = viewModel::setSongTrim,
                onTransposeUp = viewModel::transposeUp,
                onTransposeDown = viewModel::transposeDown,
                metronomeActive = viewModel.metronomeEnabled.collectAsStateWithLifecycle().value,
                onToggleMetronome = viewModel::toggleMetronome,
                volumeFadeActive = viewModel.volumeFaded.collectAsStateWithLifecycle().value,
                onToggleVolumeFade = viewModel::toggleVolumeFade,
                onOpenMetronomeConfig = { showMetronomeConfig = true },
                onOpenAudioOutputs = {
                    outputsDirectory.refresh()
                    showAudioOutputs = true
                },
                onOpenMidi = { showMidi = true },
                metronomeStrip = MetronomeStrip(
                    volume = viewModel.metronomeSettings.collectAsStateWithLifecycle().value.volume,
                    muted = viewModel.metronomeMuted.collectAsStateWithLifecycle().value,
                    onPreview = viewModel::previewMetronomeVolume,
                    onCommit = viewModel::commitMetronomeVolume,
                    onToggleMute = viewModel::toggleMetronomeMute,
                    pan = viewModel.metronomeSettings.collectAsStateWithLifecycle().value.pan,
                    onPanPreview = viewModel::previewMetronomePan,
                    onPanCommit = viewModel::commitMetronomePan,
                ),
            )
            AppScreen.EditSong -> {
                val editing = uiState.session
                LaunchedEffect(editing.id) {
                    if (editing.id.isEmpty()) screen = AppScreen.Performance
                }
                SessionScreen(
                    uiState = uiState,
                    conversions = viewModel.conversions.collectAsStateWithLifecycle().value,
                    copyBytes = viewModel.copyBytes.collectAsStateWithLifecycle().value,
                    onBack = { screen = AppScreen.Performance },
                    onAddTracks = { launchPicker(PickTarget.AddTracks) },
                    onRenameSession = viewModel::renameSession,
                    onClearSession = viewModel::clearSession,
                    onRemoveTrack = viewModel::removeTrack,
                    onMoveTrack = viewModel::moveTrack,
                    onDismissMessage = viewModel::dismissMessage,
                    onUpdateDetails = viewModel::updateSongDetails,
                    onSetEndAction = viewModel::setEndAction,
                    onPickCover = {
                        pickFiles("Escolher capa", multiple = false, extensions = imageExtensions).firstOrNull()
                            ?.let { viewModel.setCover(uriOf(it)) }
                    },
                    onRemoveCover = viewModel::removeCover,
                    busActions = BusActions(
                        add = { viewModel.addBus(it) },
                        rename = viewModel::renameBus,
                        remove = viewModel::removeBus,
                        assign = viewModel::setTrackBus,
                    ),
                    onTrackTransposeFixed = viewModel::setTrackTransposeFixed,
                    onTrackSplitLeft = viewModel::setTrackSplitLeft,
                    onTrackPlayDirect = viewModel::setTrackPlayDirect,
                    onRenameTrack = viewModel::renameTrack,
                    onDeleteSong = viewModel::removeSong,
                    deleteBlocked = playing && viewModel.setlist.collectAsStateWithLifecycle().value.currentId == editing.id,
                    // Separação de faixas por IA (HT-Demucs), quando o motor está instalado.
                    onSeparateTrack = if (viewModel.separatorAvailable) viewModel::separateTrack else null,
                    separations = viewModel.separations.collectAsStateWithLifecycle().value,
                    separationOriginalId = viewModel::separationOriginalId,
                    // Análise de estrutura por IA e leitura da voz guia: só onde estão instaladas e validadas.
                    analysisActions = if (viewModel.analyzerAvailable || viewModel.guideAvailable) {
                        com.matheus.trakvion.ui.session.AnalysisActions(
                            states = viewModel.analyses.collectAsStateWithLifecycle().value,
                            start = if (viewModel.analyzerAvailable) viewModel::analyzeTrack else null,
                            apply = viewModel::applyAnalysis,
                            dismiss = viewModel::dismissAnalysis,
                            readGuide = if (viewModel.guideAvailable) viewModel::readGuide else null,
                        )
                    } else null,
                )
            }
        }

        // No PC não há conversão para WAV: MP3 sempre toca direto (o motor decodifica tocando).
        uiState.formatChoice?.let { choice ->
            LaunchedEffect(choice) { viewModel.answerFormatChoice(false) }
        }

        if (showMidi) {
            MidiDialog(
                state = midi.state.collectAsStateWithLifecycle().value,
                onLearn = midi::startLearning,
                onCancelLearning = midi::cancelLearning,
                onClear = midi::clear,
                onDismiss = { showMidi = false },
                onPairBluetooth = { showAll -> bluetoothPicker = showAll },
                onForgetBluetooth = midi::forgetBluetooth,
            )
        }

        bluetoothPicker?.let { showAll ->
            BluetoothPickerDialog(
                scan = midi.scan.collectAsStateWithLifecycle().value,
                showAll = showAll,
                onStart = midi::startBluetoothScan,
                onStop = midi::stopBluetoothScan,
                onChoose = {
                    midi.connectBluetooth(it)
                    bluetoothPicker = null
                },
                onDismiss = { bluetoothPicker = null },
            )
        }

        if (showAudioOutputs) {
            AudioOutputsDialog(
                outputs = outputsDirectory.outputs.collectAsStateWithLifecycle().value,
                chosenName = outputRouting.chosen.collectAsStateWithLifecycle().value,
                onChoose = outputRouting::choose,
                splitOn = outputRouting.chosen.collectAsStateWithLifecycle().value in
                    outputRouting.splitOutputs.collectAsStateWithLifecycle().value,
                onSplitChange = outputRouting::setSplit,
                onProbe = { output -> withContext(Dispatchers.IO) { probeAudioOutput(output) } },
                onDismiss = { showAudioOutputs = false },
                onDriverPanel = { output ->
                    Thread { DesktopNative.nativeAsioControlPanel(output.id - DesktopNative.ASIO_FIRST_ID) }.start()
                },
            )
        }

        if (showMetronomeConfig) {
            val current = setlist.current
            MetronomeMenu(
                enabled = viewModel.metronomeEnabled.collectAsStateWithLifecycle().value,
                onToggle = viewModel::toggleMetronome,
                songName = current?.let { it.name ?: "" },
                details = current?.details,
                firstSectionMs = current?.sections?.minOfOrNull { it.startMs },
                settings = viewModel.metronomeSettings.collectAsStateWithLifecycle().value,
                voiceStatus = viewModel.metronomeVoiceStatus.collectAsStateWithLifecycle().value,
                onTempo = viewModel::setMetronomeTempo,
                onSettings = viewModel::updateMetronomeSettings,
                onDismiss = { showMetronomeConfig = false },
            )
        }
    } }
}
