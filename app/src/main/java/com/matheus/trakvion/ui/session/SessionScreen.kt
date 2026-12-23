package com.matheus.trakvion.ui.session

import com.matheus.trakvion.audio.convert.TrackConversionState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.material3.Button
import com.matheus.trakvion.ui.CoverImage
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.matheus.trakvion.R
import com.matheus.trakvion.audio.AudioFormat
import com.matheus.trakvion.session.EndAction
import com.matheus.trakvion.analysis.AnalysisState
import com.matheus.trakvion.separation.SeparationState
import com.matheus.trakvion.session.MultitrackSession
import com.matheus.trakvion.session.SessionMessage
import com.matheus.trakvion.session.SessionUiState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import com.matheus.trakvion.session.SessionTrack
import com.matheus.trakvion.session.SongDetails
import com.matheus.trakvion.ui.theme.StageShapes
import com.matheus.trakvion.session.TrackMetadata
import com.matheus.trakvion.session.TrackValidation
import com.matheus.trakvion.ui.LocalLayoutSize
import com.matheus.trakvion.ui.library.ImportAudioButton
import com.matheus.trakvion.ui.library.InfoTag
import com.matheus.trakvion.ui.library.trackCountText
import com.matheus.trakvion.ui.theme.TrakvionTheme

/**
 * Editor da música (Etapa 4.17.2): no tablet deitado, duas colunas, a música à esquerda (capa,
 * tom/BPM/compasso, seguir na setlist, buses) e as faixas à direita, uma linha por faixa. Em tela
 * estreita, tudo numa coluna. Sem player: a música toca pela tela principal.
 */
@Composable
fun SessionScreen(
    uiState: SessionUiState,
    onBack: () -> Unit,
    onAddTracks: () -> Unit,
    onRenameSession: (String?) -> Unit,
    onClearSession: () -> Unit,
    onRemoveTrack: (String) -> Unit,
    onMoveTrack: (trackId: String, offset: Int) -> Unit,
    onDismissMessage: () -> Unit,
    modifier: Modifier = Modifier,
    onUpdateDetails: (SongDetails) -> Unit = {},
    onSetEndAction: (EndAction) -> Unit = {},
    /** Capa do card (Etapa 4.10). */
    onPickCover: () -> Unit = {},
    onRemoveCover: () -> Unit = {},
    /** Buses (Etapa 4.11). */
    busActions: BusActions = BusActions.None,
    /** "Não transpor" de cada faixa (Etapa 4.14). */
    onTrackTransposeFixed: (trackId: String, fixed: Boolean) -> Unit = { _, _ -> },
    /** "Vai para o L (banda)" de cada faixa (Etapa 4.16.3). */
    onTrackSplitLeft: (trackId: String, left: Boolean) -> Unit = { _, _ -> },
    /** Faixa em outro formato: tocar direto (sem cópia WAV) ou converter. */
    onTrackPlayDirect: (trackId: String, direct: Boolean) -> Unit = { _, _ -> },
    /** Nome da faixa dado pelo usuário (nulo ou vazio = nome do arquivo). */
    onRenameTrack: (trackId: String, name: String?) -> Unit = { _, _ -> },
    /** Excluir a música em edição da setlist; nulo sem o botão. */
    onDeleteSong: ((songId: String) -> Unit)? = null,
    /** A música em edição é a que está tocando: excluir só depois de parar. */
    deleteBlocked: Boolean = false,
    /** "Separar com IA" de cada faixa; nulo onde não há separador (Android, por enquanto). */
    onSeparateTrack: ((trackId: String) -> Unit)? = null,
    /** Separações por IA em andamento ou que falharam, por faixa. */
    separations: Map<String, SeparationState> = emptyMap(),
    /** Análise de estrutura por IA; nula onde não há analisador. */
    analysisActions: AnalysisActions? = null,
    /** Faixas em conversão para WAV ou que falharam (Etapa 4.19). */
    conversions: Map<String, TrackConversionState> = emptyMap(),
    /** Tamanho das cópias WAV por faixa, de todas as músicas (Etapa 4.19.3). */
    copyBytes: Map<String, Long> = emptyMap(),
    /** Faixa de origem de um stem da separação (nulo nas outras): a análise junta os 4 stems numa entrada. */
    separationOriginalId: (uri: String) -> String? = { null },
) {
    val session = uiState.session
    var showRenameDialog by rememberSaveable { mutableStateOf(false) }
    var showClearDialog by rememberSaveable { mutableStateOf(false) }
    var renamingTrackId by rememberSaveable { mutableStateOf<String?>(null) }
    var reviewingTrackId by rememberSaveable { mutableStateOf<String?>(null) }
    var songTask by rememberSaveable { mutableStateOf<SongTask?>(null) }
    // Ações da música no cabeçalho, só as disponíveis neste aparelho.
    val songTasks = buildSet {
        if (onSeparateTrack != null) add(SongTask.Separate)
        if (analysisActions?.start != null) add(SongTask.Analyze)
        if (analysisActions?.readGuide != null) add(SongTask.Guide)
    }
    var showDeleteDialog by rememberSaveable { mutableStateOf(false) }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            SessionTopBar(
                sessionName = session.name,
                trackCount = session.trackCount,
                onBack = onBack,
                onRename = { showRenameDialog = true },
                onClear = { showClearDialog = true },
                detailsSummary = songDetailsSummary(session.details),
                onDelete = onDeleteSong?.let { { showDeleteDialog = true } },
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            // Etapa 4.18: duas colunas a partir de 840 dp. A faixa sempre em duas linhas: o nome com a
            // linha toda e os botões embaixo (numa linha só, o nome ficava cortado).
            val wide = LocalLayoutSize.current.wide
            val songPanel: @Composable () -> Unit = {
                SongPanel(
                    session = session,
                    onUpdateDetails = onUpdateDetails,
                    onSetEndAction = onSetEndAction,
                    onPickCover = onPickCover,
                    onRemoveCover = onRemoveCover,
                    busActions = busActions,
                    copyBytes = copyBytes,
                )
            }
            val tracks: LazyListScope.() -> Unit = {
                trackItems(uiState, conversions, copyBytes, false, onAddTracks, onRemoveTrack, onMoveTrack, onDismissMessage, busActions, onTrackTransposeFixed, onTrackSplitLeft, onTrackPlayDirect, separations,
                    analysisActions, songTasks, { songTask = it }, { reviewingTrackId = it }) { renamingTrackId = it }
            }
            if (wide) {
                Row(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    Column(
                        modifier = Modifier
                            .width(SongPanelWidth)
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState())
                            .padding(vertical = 16.dp),
                    ) { songPanel() }
                    LazyColumn(
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        contentPadding = PaddingValues(vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        content = tracks,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item(key = "song") { songPanel() }
                    tracks()
                }
            }
        }
    }

    if (showRenameDialog) {
        RenameSessionDialog(
            currentName = session.name,
            onConfirm = {
                onRenameSession(it)
                showRenameDialog = false
            },
            onDismiss = { showRenameDialog = false },
        )
    }
    if (showDeleteDialog && onDeleteSong != null) {
        val name = session.name ?: stringResource(R.string.session_unnamed)
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text(stringResource(R.string.delete_song_dialog_title, name)) },
            text = {
                Text(
                    if (deleteBlocked) stringResource(R.string.remove_song_blocked)
                    else stringResource(R.string.remove_song_dialog_body, name),
                )
            },
            confirmButton = {
                if (deleteBlocked) {
                    TextButton(onClick = { showDeleteDialog = false }) { Text(stringResource(R.string.action_ok)) }
                } else {
                    TextButton(onClick = {
                        showDeleteDialog = false
                        onDeleteSong(session.id)
                    }) { Text(stringResource(R.string.action_delete_song), color = MaterialTheme.colorScheme.error) }
                }
            },
            dismissButton = {
                if (!deleteBlocked) TextButton(onClick = { showDeleteDialog = false }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
    songTask?.let { task ->
        val stemsLabel = stringResource(R.string.song_task_stems)
        val candidates = remember(task, session.tracks) {
            songTaskCandidates(task, session.tracks, separationOriginalId) { names -> stemsLabel.format(names) }
        }
        SongTaskDialog(
            task = task,
            candidates = candidates,
            onStart = { ids ->
                songTask = null
                // Em fila: a separação, a análise e a voz guia nunca rodam juntas (uma faixa de cada vez).
                when (task) {
                    SongTask.Separate -> onSeparateTrack?.let { ids.forEach(it) }
                    SongTask.Analyze -> analysisActions?.start?.let { ids.forEach(it) }
                    SongTask.Guide -> analysisActions?.readGuide?.let { ids.forEach(it) }
                }
            },
            onDismiss = { songTask = null },
        )
    }
    reviewingTrackId?.let { trackId ->
        val ready = analysisActions?.states?.get(trackId) as? AnalysisState.Ready
        if (ready == null) {
            reviewingTrackId = null
        } else {
            AnalysisReviewDialog(
                analysis = ready.analysis,
                currentSections = session.sections,
                source = ready.source,
                onApply = { chosen, tempo ->
                    reviewingTrackId = null
                    analysisActions.apply(trackId, chosen, tempo)
                },
                onDismiss = {
                    reviewingTrackId = null
                    analysisActions.dismiss(trackId)
                },
            )
        }
    }
    renamingTrackId?.let { trackId ->
        val track = session.tracks.firstOrNull { it.id == trackId }
        if (track == null) {
            renamingTrackId = null
        } else {
            RenameSessionDialog(
                currentName = track.title,
                onConfirm = {
                    onRenameTrack(trackId, it)
                    renamingTrackId = null
                },
                onDismiss = { renamingTrackId = null },
                title = R.string.rename_track_title,
                placeholder = R.string.rename_track_placeholder,
                hint = R.string.rename_track_hint,
            )
        }
    }
    if (showClearDialog) {
        ClearSessionDialog(
            trackCount = session.trackCount,
            onConfirm = {
                onClearSession()
                showClearDialog = false
            },
            onDismiss = { showClearDialog = false },
        )
    }
}

private val SongPanelWidth = 380.dp

/** Coluna das faixas: título com "Adicionar faixas", avisos e uma linha por faixa. */
private fun LazyListScope.trackItems(
    uiState: SessionUiState,
    conversions: Map<String, TrackConversionState>,
    copyBytes: Map<String, Long>,
    singleLine: Boolean,
    onAddTracks: () -> Unit,
    onRemoveTrack: (String) -> Unit,
    onMoveTrack: (trackId: String, offset: Int) -> Unit,
    onDismissMessage: () -> Unit,
    busActions: BusActions,
    onTrackTransposeFixed: (trackId: String, fixed: Boolean) -> Unit,
    onTrackSplitLeft: (trackId: String, left: Boolean) -> Unit,
    onTrackPlayDirect: (trackId: String, direct: Boolean) -> Unit,
    separations: Map<String, SeparationState>,
    analysisActions: AnalysisActions?,
    songTasks: Set<SongTask>,
    onSongTask: (SongTask) -> Unit,
    onReviewAnalysis: (trackId: String) -> Unit,
    onRenameTrack: (trackId: String) -> Unit,
) {
    val session = uiState.session
    item(key = "tracks-header") {
        TracksHeader(
            session.trackCount, enabled = !uiState.isImporting, onAddTracks = onAddTracks,
            songTasks = songTasks.takeIf { session.tracks.any { it.playable } }.orEmpty(), onSongTask = onSongTask,
        )
    }
    item(key = "tracks-progress") {
        SongTasksProgress(session.tracks, separations, analysisActions?.states.orEmpty())
    }
    when (val message = uiState.message) {
        is SessionMessage.ImportFinished -> item(key = "report") {
            ImportReportCard(report = message.report, onDismiss = onDismissMessage)
        }
        null -> Unit
        else -> item(key = "notice") { SessionNoticeCard(message, onDismissMessage) }
    }
    if (uiState.isImporting) {
        item(key = "importing") { ImportingRow() }
    }
    if (session.tracks.isEmpty() && !uiState.isImporting) {
        item(key = "empty") { EmptySessionCard() }
    }
    itemsIndexed(session.tracks, key = { _, track -> track.id }) { index, track ->
        TrackRow(
            position = index + 1,
            track = track,
            canMoveUp = index > 0,
            canMoveDown = index < session.tracks.lastIndex,
            onMoveUp = { onMoveTrack(track.id, -1) },
            onMoveDown = { onMoveTrack(track.id, 1) },
            onRemove = { onRemoveTrack(track.id) },
            modifier = Modifier.animateItem(),
            busSlot = if (session.buses.isEmpty()) null else {
                { BusSelector(session.buses, track.busId, { busActions.assign(track.id, it) }) }
            },
            transposeFixed = track.transposeFixed,
            onTransposeFixedChange = { onTrackTransposeFixed(track.id, it) },
            splitLeft = track.splitLeft,
            onSplitLeftChange = { onTrackSplitLeft(track.id, it) },
            onPlayDirectChange = if (track.format == AudioFormat.WAV) null else { direct -> onTrackPlayDirect(track.id, direct) },
            onRename = { onRenameTrack(track.id) },
            separation = separations[track.id],
            analysis = analysisActions?.states?.get(track.id),
            onReviewAnalysis = { onReviewAnalysis(track.id) },
            onDismissAnalysis = { analysisActions?.dismiss?.invoke(track.id) },
            singleLine = singleLine,
            conversion = conversions[track.id],
            copyBytes = copyBytes[track.id],
        )
    }
    if (session.trackCount >= 2) {
        item(key = "order-notice") { OrderNotice() }
    }
}

/**
 * Cabeçalho das faixas: título, contagem, as ações da música (separar com IA, analisar estrutura, ler voz guia,
 * que escolhem as faixas e as processam em fila) e adicionar faixas. Em tela estreita, as ações descem de linha.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TracksHeader(
    trackCount: Int,
    enabled: Boolean,
    onAddTracks: () -> Unit,
    songTasks: Set<SongTask> = emptySet(),
    onSongTask: (SongTask) -> Unit = {},
) {
    Column(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.editor_tracks_title), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.width(12.dp))
            InfoTag(trackCountText(trackCount))
            Spacer(Modifier.weight(1f))
            ImportAudioButton(label = stringResource(R.string.action_add_tracks), onClick = onAddTracks, enabled = enabled)
        }
        if (songTasks.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SongTaskButtons(songTasks, enabled, onSongTask)
            }
        }
    }
}

/** Coluna da música: capa, tom/BPM/compasso editáveis ali mesmo, seguir na setlist e buses. */
@Composable
private fun SongPanel(
    session: MultitrackSession,
    onUpdateDetails: (SongDetails) -> Unit,
    onSetEndAction: (EndAction) -> Unit,
    onPickCover: () -> Unit,
    onRemoveCover: () -> Unit,
    busActions: BusActions,
    copyBytes: Map<String, Long>,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        EditorCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CoverThumb(session.cover, session.name ?: stringResource(R.string.session_unnamed))
                Spacer(Modifier.width(14.dp))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.action_cover), style = MaterialTheme.typography.titleMedium)
                    CoverButton(session.cover != null, onPickCover, onRemoveCover)
                }
            }
        }
        EditorCard {
            DetailsEditor(session.details, onUpdateDetails)
        }
        EndActionRow(action = session.endAction, onChange = onSetEndAction)
        CopiesCard(session, copyBytes)
        if (session.tracks.isNotEmpty()) {
            BusesCard(
                buses = session.buses,
                trackCounts = session.tracks.mapNotNull { it.busId }.groupingBy { it }.eachCount(),
                onAdd = busActions.add,
                onRename = busActions.rename,
                onRemove = busActions.remove,
            )
        }
    }
}

/**
 * Espaço das cópias WAV (Etapa 4.19.3): só aparece quando a música tem faixas em outro formato já
 * convertidas. Mostra esta música e o total do app.
 */
@Composable
private fun CopiesCard(session: MultitrackSession, copyBytes: Map<String, Long>) {
    val songBytes = session.tracks.mapNotNull { copyBytes[it.id] }
    if (songBytes.isEmpty()) return
    EditorCard {
        Text(stringResource(R.string.editor_copies_title), style = MaterialTheme.typography.titleMedium)
        Text(
            pluralStringResource(
                R.plurals.editor_copies_body,
                songBytes.size,
                songBytes.size,
                formatBytes(songBytes.sum()),
                formatBytes(copyBytes.values.sum()),
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun EditorCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = StageShapes.Control,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

@Composable
private fun CoverThumb(cover: String?, name: String) {
    Box(
        modifier = Modifier
            .size(88.dp)
            .clip(StageShapes.Control)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center,
    ) {
        val shown = cover?.let { CoverImage(it, stringResource(R.string.song_cover_description, name), Modifier.fillMaxSize()) } ?: false
        if (!shown) {
            Text(
                stringResource(R.string.editor_no_cover),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Tom, BPM e compasso na própria tela (antes numa janela): cada campo é opcional e validado; o
 * Salvar aparece quando algo mudou. Mudanças vindas de fora (menu do metrônomo) recarregam os campos.
 */
@Composable
private fun DetailsEditor(current: SongDetails, onSave: (SongDetails) -> Unit) {
    var key by rememberSaveable(current) { mutableStateOf(current.key.orEmpty()) }
    var bpm by rememberSaveable(current) { mutableStateOf(current.bpm?.toString().orEmpty()) }
    var signature by rememberSaveable(current) { mutableStateOf(current.timeSignature.orEmpty()) }
    val parsed = SongDetails.parse(key, bpm, signature)
    val errors = parsed.errors
    // O tempo medido (beatGrid) não aparece nos campos: não conta como mudança.
    val changed = parsed.isValid && parsed.details != current.copy(beatGrid = null)
    Text(stringResource(R.string.song_details_title), style = MaterialTheme.typography.titleMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DetailsField(key, { key = it }, R.string.song_key_label, R.string.song_key_placeholder, SongDetails.Field.Key in errors, R.string.song_key_error, modifier = Modifier.weight(1f))
        DetailsField(bpm, { bpm = it }, R.string.song_bpm_label, R.string.song_bpm_placeholder, SongDetails.Field.Bpm in errors, R.string.song_bpm_error, KeyboardType.Number, Modifier.weight(1f))
        DetailsField(signature, { signature = it }, R.string.song_signature_label, R.string.song_signature_placeholder, SongDetails.Field.TimeSignature in errors, R.string.song_signature_error, modifier = Modifier.weight(1.4f))
    }
    if (changed) {
        Button(onClick = { onSave(parsed.details) }) { Text(stringResource(R.string.action_save)) }
    }
}

/**
 * "Ao terminar" (Etapa 4.2), quando não há próxima marcada: desligado = para e volta ao início
 * (padrão); ligado = segue sozinho para a seguinte na ordem. Com marcada, ela sempre toca em seguida.
 */
@Composable
private fun EndActionRow(action: EndAction, onChange: (EndAction) -> Unit) {
    val continues = action == EndAction.Continue
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = StageShapes.Control,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.end_action_title), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(2.dp))
                Text(
                    stringResource(if (continues) R.string.end_action_continue else R.string.end_action_stop),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = continues,
                onCheckedChange = { onChange(if (it) EndAction.Continue else EndAction.Stop) },
            )
        }
    }
}

/** "Ab · 72 BPM · 4/4"; nulo quando nada foi digitado. */
@Composable
internal fun songDetailsSummary(details: SongDetails): String? {
    val parts = listOfNotNull(
        details.key,
        details.bpm?.let { stringResource(R.string.song_bpm_value, it) },
        details.timeSignature,
    )
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

@Composable
private fun DetailsField(
    value: String,
    onChange: (String) -> Unit,
    label: Int,
    placeholder: Int,
    isError: Boolean,
    error: Int,
    keyboard: KeyboardType = KeyboardType.Text,
    modifier: Modifier = Modifier,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(stringResource(label), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        placeholder = { Text(stringResource(placeholder)) },
        isError = isError,
        supportingText = if (isError) ({ Text(stringResource(error)) }) else null,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        modifier = modifier,
    )
}

@Composable
private fun RenameSessionDialog(
    currentName: String?,
    onConfirm: (String?) -> Unit,
    onDismiss: () -> Unit,
    /** Também usado para renomear uma faixa, com outro título, exemplo e dica. */
    title: Int = R.string.rename_dialog_title,
    placeholder: Int = R.string.rename_dialog_placeholder,
    hint: Int? = null,
) {
    // Nome atual todo selecionado e o campo já focado: digitar substitui o nome.
    var text by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        val initial = currentName.orEmpty()
        mutableStateOf(TextFieldValue(initial, TextRange(0, initial.length)))
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                placeholder = { Text(stringResource(placeholder)) },
                supportingText = hint?.let { { Text(stringResource(it)) } },
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(text.text) }) { Text(stringResource(R.string.action_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
private fun ClearSessionDialog(
    trackCount: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.clear_dialog_title)) },
        text = { Text(pluralStringResource(R.plurals.clear_dialog_body, trackCount, trackCount)) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.action_clear), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Preview(name = "Celular", widthDp = 390, heightDp = 844, showBackground = true, backgroundColor = 0xFF050505)
@Preview(name = "Tablet", widthDp = 1100, heightDp = 760, showBackground = true, backgroundColor = 0xFF050505)
@Composable
private fun SessionScreenPreview() {
    val tracks = listOf(
        SessionTrack("1", "content://preview/1", "Bateria.wav", AudioFormat.WAV,
            TrackMetadata(durationMs = 245_000, sampleRateHz = 44_100, channelCount = 2), TrackValidation.Decodable),
        SessionTrack("2", "content://preview/2", "Baixo.flac", AudioFormat.FLAC, validation = TrackValidation.Pending),
        SessionTrack("3", "content://preview/3", "Guia.mp3", AudioFormat.MP3,
            validation = TrackValidation.NoDecoder("audio/mpeg")),
    )
    TrakvionTheme {
        SessionScreen(
            uiState = SessionUiState(session = MultitrackSession(id = "preview", name = "Ensaio", tracks = tracks)),
            onBack = {},
            onAddTracks = {},
            onRenameSession = {},
            onClearSession = {},
            onRemoveTrack = {},
            onMoveTrack = { _, _ -> },
            onDismissMessage = {},
        )
    }
}

/** Ações de bus do editor (Etapa 4.11), repassadas da tela ao controlador. */
class BusActions(
    val add: (name: String) -> Unit,
    val rename: (busId: String, name: String) -> Unit,
    val remove: (busId: String) -> Unit,
    val assign: (trackId: String, busId: String?) -> Unit,
) {
    companion object {
        val None = BusActions({}, { _, _ -> }, {}, { _, _ -> })
    }
}
