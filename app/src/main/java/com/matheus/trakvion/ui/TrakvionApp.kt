package com.matheus.trakvion.ui

import android.content.ActivityNotFoundException
import com.matheus.trakvion.midi.BluetoothMidi
import androidx.activity.result.IntentSenderRequest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import com.matheus.trakvion.ui.performance.AudioOutputsDialog
import com.matheus.trakvion.ui.performance.MidiDialog
import com.matheus.trakvion.playback.probeAudioOutput
import com.matheus.trakvion.audio.output.AudioOutputChange
import com.matheus.trakvion.TrakvionApplication
import com.matheus.trakvion.R
import androidx.compose.ui.platform.LocalContext
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.matheus.trakvion.audio.AudioFormat
import com.matheus.trakvion.playback.TransportState
import com.matheus.trakvion.ui.performance.MetronomeMenu
import com.matheus.trakvion.ui.performance.MetronomeStrip
import com.matheus.trakvion.ui.performance.PerformanceScreen
import com.matheus.trakvion.ui.performance.MixerActions
import com.matheus.trakvion.ui.performance.SectionActions
import com.matheus.trakvion.ui.session.BusActions
import com.matheus.trakvion.ui.session.FormatChoiceDialog
import com.matheus.trakvion.ui.session.SessionScreen
import com.matheus.trakvion.ui.session.SessionViewModel
import com.matheus.trakvion.ui.session.SessionViewModelFactory

private enum class AppScreen { Performance, EditSong }

/** O que fazer com os arquivos escolhidos no seletor. */
private enum class PickTarget { NewSong, AddTracks }

/**
 * Raiz da interface: Central de Performance (tela inicial) e editor da música; concentra o seletor
 * de arquivos e mantém a tela ligada enquanto a música toca.
 */
@Composable
fun TrakvionApp(
    viewModel: SessionViewModel = viewModel(factory = SessionViewModelFactory),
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
    var screen by rememberSaveable { mutableStateOf(AppScreen.Performance) }
    var pickTarget by rememberSaveable { mutableStateOf(PickTarget.NewSong) }

    // Ao vivo a tela não pode apagar no meio da música. Fora da reprodução, vale o tempo do sistema.
    val playing = transportStatus.state == TransportState.Playing || transportStatus.state == TransportState.Loading ||
        transportStatus.state == TransportState.Finished
    val view = LocalView.current
    DisposableEffect(view, playing) {
        view.keepScreenOn = playing
        onDispose { view.keepScreenOn = false }
    }

    // OpenMultipleDocuments usa ACTION_OPEN_DOCUMENT com seleção múltipla: o usuário escolhe
    // um ou vários arquivos e o app recebe acesso apenas a eles. Cancelar devolve lista vazia.
    val pickTracks = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            val picked = uris.map { it.toString() }
            when (pickTarget) {
                PickTarget.NewSong -> viewModel.onNewSong(picked)
                PickTarget.AddTracks -> viewModel.onSourcesPicked(picked)
            }
            screen = AppScreen.EditSong
        }
    }
    val launchPicker: (PickTarget) -> Unit = { target ->
        pickTarget = target
        try {
            pickTracks.launch(AudioFormat.pickerMimeTypes)
        } catch (_: ActivityNotFoundException) {
            viewModel.onPickerUnavailable()
        }
    }

    // Capa escolhida no seletor de fotos do sistema (sem permissão de armazenamento): o app guarda
    // uma cópia reduzida (Etapa 4.10).
    val pickCover = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let { viewModel.setCover(it.toString()) }
    }
    var showMetronomeConfig by remember { mutableStateOf(false) }
    var showAudioOutputs by remember { mutableStateOf(false) }
    var showMidi by remember { mutableStateOf(false) }
    // Placas e saídas (Etapa 4.16): aviso ao plugar ou desplugar.
    val context = LocalContext.current
    val app = context.applicationContext as TrakvionApplication
    val outputsDirectory = app.outputs
    // Criado na abertura: a placa lembrada já recebe o som (Etapa 4.16.2).
    val outputRouting = app.outputRouting
    // Pedal Bluetooth (Etapa 4.15.3): janela de escolha do Android e, no Android 12+, a permissão.
    val pairLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            BluetoothMidi.deviceFrom(result.data)?.let { app.midi.connectBluetooth(it) }
        }
    }
    var pendingShowAll by remember { mutableStateOf(false) }
    val enableBluetooth = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        // Ligou o Bluetooth: segue para a busca.
        if (BluetoothMidi.isBluetoothOn(context)) {
            (context as? android.app.Activity)?.let { activity ->
                BluetoothMidi.startPairing(
                    activity, pendingShowAll,
                    onChooser = { sender -> pairLauncher.launch(IntentSenderRequest.Builder(sender).build()) },
                    onFailure = { Toast.makeText(context, context.getString(R.string.midi_bt_failed), Toast.LENGTH_SHORT).show() },
                )
            }
        }
    }
    val startPairing: (Boolean) -> Unit = { showAll ->
        val activity = context as? android.app.Activity
        if (activity != null && !BluetoothMidi.isBluetoothOn(context)) {
            pendingShowAll = showAll
            try {
                enableBluetooth.launch(BluetoothMidi.enableRequest())
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(context, context.getString(R.string.midi_bt_failed), Toast.LENGTH_SHORT).show()
            } catch (_: SecurityException) {
                Toast.makeText(context, context.getString(R.string.midi_bt_failed), Toast.LENGTH_SHORT).show()
            }
        } else if (activity != null) {
            BluetoothMidi.startPairing(
                activity, showAll,
                onChooser = { sender -> pairLauncher.launch(IntentSenderRequest.Builder(sender).build()) },
                onFailure = { Toast.makeText(context, context.getString(R.string.midi_bt_failed), Toast.LENGTH_SHORT).show() },
            )
        }
    }
    val connectPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startPairing(pendingShowAll)
    }
    LaunchedEffect(outputsDirectory) {
        outputsDirectory.changes.collect { change ->
            val text = when (change) {
                is AudioOutputChange.Connected -> context.getString(R.string.outputs_connected, change.output.name)
                is AudioOutputChange.Disconnected -> context.getString(R.string.outputs_disconnected, change.output.name)
            }
            Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
        }
    }

    // Etapa 4.18: as telas se ajustam ao tamanho da janela (celular a tablet grande, em pé).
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
                onOpenAudioOutputs = { showAudioOutputs = true },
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
                // A música em edição foi removida (ou a setlist está vazia): volta para a Central.
                LaunchedEffect(editing.id) {
                    if (editing.id.isEmpty()) screen = AppScreen.Performance
                }
                BackHandler { screen = AppScreen.Performance }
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
                        try {
                            pickCover.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        } catch (_: ActivityNotFoundException) {
                            viewModel.onPickerUnavailable()
                        }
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
                    // Ao excluir, a música some do editor e a tela volta sozinha para a Central.
                    onDeleteSong = viewModel::removeSong,
                    deleteBlocked = playing && viewModel.setlist.collectAsStateWithLifecycle().value.currentId == editing.id,
                    // Separação de faixas por IA (HT-Demucs): só em aparelhos de 64 bits com memória para ela.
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

        // MP3 e outros formatos recém-adicionados: converter para WAV ou tocar direto.
        uiState.formatChoice?.let { choice ->
            FormatChoiceDialog(choice, onAnswer = viewModel::answerFormatChoice)
        }

        if (showMidi) {
            MidiDialog(
                state = app.midi.state.collectAsStateWithLifecycle().value,
                onLearn = app.midi::startLearning,
                onCancelLearning = app.midi::cancelLearning,
                onClear = app.midi::clear,
                onDismiss = { showMidi = false },
                onPairBluetooth = { showAll ->
                    if (BluetoothMidi.needsConnectPermission(context)) {
                        pendingShowAll = showAll
                        connectPermission.launch(BluetoothMidi.CONNECT_PERMISSION)
                    } else {
                        startPairing(showAll)
                    }
                },
                onForgetBluetooth = app.midi::forgetBluetooth,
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
