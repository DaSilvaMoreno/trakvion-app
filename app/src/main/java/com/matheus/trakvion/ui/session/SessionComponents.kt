package com.matheus.trakvion.ui.session

import kotlin.math.roundToLong
import com.matheus.trakvion.audio.convert.TrackConversionState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.matheus.trakvion.ui.theme.StageShapes
import com.matheus.trakvion.R
import com.matheus.trakvion.session.ImportReport
import com.matheus.trakvion.analysis.AnalysisState
import com.matheus.trakvion.separation.SeparationState
import com.matheus.trakvion.session.SessionMessage
import com.matheus.trakvion.session.SessionTrack
import com.matheus.trakvion.session.TrackValidation
import com.matheus.trakvion.ui.library.EmptyTracksIllustration
import com.matheus.trakvion.ui.library.ErrorCard
import com.matheus.trakvion.ui.library.InfoTag
import com.matheus.trakvion.ui.library.PanelShape
import com.matheus.trakvion.ui.library.trackCountText
import java.text.NumberFormat
import java.util.Locale

/** Barra superior da sessão: voltar, nome editável, contagem de faixas e limpeza. */
@Composable
fun SessionTopBar(
    sessionName: String?,
    trackCount: Int,
    onBack: () -> Unit,
    onRename: () -> Unit,
    onClear: () -> Unit,
    /** Tom, BPM e compasso já definidos, ex.: "Ab · 72 BPM · 4/4" (nulo se nenhum). */
    detailsSummary: String? = null,
    /** "Excluir música" (tira da setlist, com confirmação); nulo sem o botão. */
    onDelete: (() -> Unit)? = null,
) {
    Surface(color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.windowInsetsPadding(
                WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
            )
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.action_back))
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        text = sessionName ?: stringResource(R.string.session_unnamed),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = listOfNotNull(trackCountText(trackCount), detailsSummary).joinToString(" · "),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                IconButton(onClick = onRename) {
                    Icon(Icons.Filled.Edit, contentDescription = stringResource(R.string.action_rename_session))
                }
                TextButton(
                    onClick = onClear,
                    enabled = trackCount > 0,
                ) {
                    Text(
                        text = stringResource(R.string.action_clear_session),
                        color = if (trackCount > 0) MaterialTheme.colorScheme.error else Color.Unspecified,
                    )
                }
                if (onDelete != null) {
                    TextButton(onClick = onDelete) {
                        Icon(Icons.Filled.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.action_delete_song), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

/** Capa do card (Etapa 4.10): sem capa, o botão abre o seletor; com capa, trocar ou remover. */
@Composable
internal fun CoverButton(hasCover: Boolean, onPick: () -> Unit, onRemove: () -> Unit) {
    var menuOpen by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { if (hasCover) menuOpen = true else onPick() }) {
            Text(stringResource(if (hasCover) R.string.action_cover_change else R.string.action_cover_pick))
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_cover_change)) },
                onClick = { menuOpen = false; onPick() },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_cover_remove), color = MaterialTheme.colorScheme.error) },
                onClick = { menuOpen = false; onRemove() },
            )
        }
    }
}

@Composable
fun ImportingRow(modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.5.dp)
        Spacer(Modifier.width(12.dp))
        Text(
            text = stringResource(R.string.importing_tracks),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** Resultado da última importação: faixas adicionadas e arquivos recusados, com o motivo. */
@Composable
fun ImportReportCard(report: ImportReport, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    val accent = if (report.hasProblems) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = PanelShape,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, accent.copy(alpha = 0.5f)),
    ) {
        Row(Modifier.padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 16.dp)) {
            Icon(
                if (report.hasProblems) Icons.Filled.Warning else Icons.Filled.CheckCircle,
                contentDescription = null,
                tint = accent,
                modifier = Modifier
                    .padding(top = 12.dp)
                    .size(22.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column(
                Modifier
                    .weight(1f)
                    .padding(top = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = if (report.addedCount > 0) {
                        pluralStringResource(R.plurals.report_added, report.addedCount, report.addedCount)
                    } else {
                        stringResource(R.string.report_none_added)
                    },
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                ReportSection(stringResource(R.string.report_duplicates), report.duplicates)
                ReportSection(stringResource(R.string.report_unsupported), report.unsupported)
                ReportSection(stringResource(R.string.report_inaccessible), report.inaccessible)
            }
            IconButton(onClick = onDismiss) {
                Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.action_dismiss))
            }
        }
    }
}

@Composable
private fun ReportSection(title: String, names: List<String?>) {
    if (names.isEmpty()) return
    val unknown = stringResource(R.string.unknown_file_name)
    Column {
        Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            text = names.joinToString(separator = "\n") { "• ${it ?: unknown}" },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
fun OrderNotice(modifier: Modifier = Modifier) {
    Row(modifier.padding(horizontal = 4.dp)) {
        Icon(
            Icons.Outlined.Info,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(18.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.order_notice),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
fun EmptySessionCard(modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = StageShapes.Panel,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 28.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            EmptyTracksIllustration(
                Modifier
                    .widthIn(max = 280.dp)
                    .fillMaxWidth()
                    .height(80.dp)
            )
            Spacer(Modifier.height(24.dp))
            Text(
                text = stringResource(R.string.session_empty_title),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.session_empty_body),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = 460.dp),
            )
        }
    }
}

/**
 * Uma faixa da lista (Etapa 4.17.2): número, nome com os dados do arquivo numa linha cinza, bus,
 * "Não transpor", "Vai para o L", setas e lixeira. [singleLine]: tudo numa linha (tablet deitado);
 * senão, os controles descem para uma segunda linha. O aviso do arquivo só aparece com problema.
 */
@Composable
fun TrackRow(
    position: Int,
    track: SessionTrack,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
    /** Escolha do bus da faixa (Etapa 4.11); nulo quando a música não tem buses. */
    busSlot: (@Composable () -> Unit)? = null,
    /** "Não transpor" (Etapa 4.14): a faixa fica no tom original (click, guia falada). */
    transposeFixed: Boolean = false,
    onTransposeFixedChange: ((Boolean) -> Unit)? = null,
    /** "Vai para o L (banda)" (Etapa 4.16.3): no modo dividido, sai em mono no L. */
    splitLeft: Boolean = false,
    onSplitLeftChange: ((Boolean) -> Unit)? = null,
    /** Outro formato: "Sem WAV"; nulo para WAV. */
    onPlayDirectChange: ((Boolean) -> Unit)? = null,
    /** Lápis ao lado do nome: renomear a faixa; nulo sem o botão. */
    onRename: (() -> Unit)? = null,
    singleLine: Boolean = true,
    /** Conversão para WAV desta faixa (Etapa 4.19); nula = não está na fila. */
    conversion: TrackConversionState? = null,
    /** Tamanho da cópia WAV (Etapa 4.19.3); nulo sem cópia. */
    copyBytes: Long? = null,
    /** Separação por IA desta faixa em andamento ou que falhou; nula fora da fila. */
    separation: SeparationState? = null,
    /**
     * Análise de estrutura ou leitura da voz guia desta faixa (em andamento, pronta ou com falha), com as ações da
     * linha de status. As ações em si ficam no cabeçalho do editor (ações da música).
     */
    analysis: AnalysisState? = null,
    onReviewAnalysis: () -> Unit = {},
    onDismissAnalysis: () -> Unit = {},
) {
    val options: @Composable () -> Unit = {
        busSlot?.invoke()
        if (onTransposeFixedChange != null) {
            TrackOption(R.string.track_transpose_fixed, transposeFixed) { onTransposeFixedChange(!transposeFixed) }
        }
        if (onSplitLeftChange != null) {
            // L e R se excluem: toda faixa começa no R (VS); o L manda para a banda.
            TrackOption(R.string.track_split_left, splitLeft) { onSplitLeftChange(!splitLeft) }
            TrackOption(R.string.track_split_right, !splitLeft) { onSplitLeftChange(false) }
        }
        if (onPlayDirectChange != null) {
            TrackOption(R.string.track_play_direct, track.playDirect) { onPlayDirectChange(!track.playDirect) }
        }
    }
    val order: @Composable () -> Unit = {
        if (onRename != null) {
            IconButton(onClick = onRename) {
                Icon(Icons.Filled.Edit, contentDescription = stringResource(R.string.action_rename_track))
            }
        }
        IconButton(onClick = onMoveUp, enabled = canMoveUp) {
            Icon(Icons.Filled.KeyboardArrowUp, contentDescription = stringResource(R.string.action_move_up))
        }
        IconButton(onClick = onMoveDown, enabled = canMoveDown) {
            Icon(Icons.Filled.KeyboardArrowDown, contentDescription = stringResource(R.string.action_move_down))
        }
        IconButton(onClick = onRemove) {
            Icon(
                Icons.Filled.Delete,
                contentDescription = stringResource(R.string.action_remove_track),
                tint = MaterialTheme.colorScheme.error,
            )
        }
    }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = StageShapes.Control,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = position.toString(),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.primary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.width(28.dp),
                )
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = track.title ?: stringResource(R.string.unknown_file_name),
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = listOfNotNull(
                            trackDetailsLine(track),
                            // Renomeada: o arquivo de origem continua visível na linha cinza.
                            track.displayName.takeIf { track.customName != null },
                            copyBytes?.let { stringResource(R.string.track_copy_size, formatBytes(it)) },
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    when {
                        analysis != null -> AnalysisStatus(analysis, onReviewAnalysis, onDismissAnalysis)
                        separation != null -> SeparationStatus(separation)
                        conversion != null -> ConversionStatus(conversion)
                        track.needsConversion -> ConversionStatus(TrackConversionState.Converting(0f))
                        track.validation != TrackValidation.Decodable -> ValidationStatus(track.validation)
                    }
                }
                if (singleLine) options()
                order()
            }
            if (!singleLine) {
                FlowRow(
                    modifier = Modifier.padding(start = 36.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.Center,
                ) { options() }
            }
        }
    }
}

/** "5:43 · WAV · 44,1 kHz · Estéreo": só o que se sabe do arquivo. */
@Composable
private fun trackDetailsLine(track: SessionTrack): String = listOfNotNull(
    track.metadata.durationMs?.let { formatDuration(it) },
    track.format.label,
    track.metadata.sampleRateHz?.let { stringResource(R.string.sample_rate_khz, formatKhz(it)) },
    track.metadata.channelCount?.let { channelsLabel(it) },
).joinToString(" · ")

@Composable
private fun TrackOption(label: Int, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(stringResource(label), maxLines = 1) },
        leadingIcon = if (selected) {
            { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
        } else null,
        modifier = Modifier.padding(horizontal = 3.dp),
    )
}

/** "Convertendo para WAV… 40%", "Sem espaço…" ou o motivo da falha (Etapa 4.19). */
@Composable
private fun ConversionStatus(state: TrackConversionState) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        when (state) {
            is TrackConversionState.Converting -> {
                CircularProgressIndicator(progress = { state.progress }, modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                StatusText(stringResource(R.string.status_converting, (state.progress * 100).toInt()), MaterialTheme.colorScheme.primary)
            }
            is TrackConversionState.NoSpace -> {
                StatusIcon(Icons.Filled.Warning, MaterialTheme.colorScheme.error)
                StatusText(stringResource(R.string.status_conversion_no_space, state.neededBytes / (1024 * 1024)), MaterialTheme.colorScheme.error)
            }
            is TrackConversionState.Failed -> {
                StatusIcon(Icons.Filled.Warning, MaterialTheme.colorScheme.error)
                StatusText(stringResource(R.string.status_conversion_failed, state.reason), MaterialTheme.colorScheme.error)
            }
        }
    }
}

/** "Separando com IA… 40%", pausada enquanto a música toca, ou o motivo da falha. */
@Composable
private fun SeparationStatus(state: SeparationState) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        when (state) {
            is SeparationState.Running -> {
                CircularProgressIndicator(progress = { state.progress }, modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                val percent = (state.progress * 100).toInt()
                StatusText(
                    stringResource(if (state.waiting) R.string.status_separating_waiting else R.string.status_separating, percent),
                    MaterialTheme.colorScheme.primary,
                )
            }
            is SeparationState.Failed -> {
                StatusIcon(Icons.Filled.Warning, MaterialTheme.colorScheme.error)
                StatusText(stringResource(R.string.status_separation_failed, state.reason), MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
internal fun ValidationStatus(validation: TrackValidation) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        when (validation) {
            TrackValidation.Pending -> {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                StatusText(stringResource(R.string.status_validating), MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TrackValidation.Decodable -> {
                StatusIcon(Icons.Filled.CheckCircle, MaterialTheme.colorScheme.primary)
                StatusText(stringResource(R.string.status_decodable), MaterialTheme.colorScheme.primary)
            }
            is TrackValidation.NoDecoder -> {
                StatusIcon(Icons.Filled.Warning, MaterialTheme.colorScheme.error)
                val text = validation.codecMime?.let { stringResource(R.string.status_no_decoder_codec, it) }
                    ?: stringResource(R.string.status_no_decoder)
                StatusText(text, MaterialTheme.colorScheme.error)
            }
            TrackValidation.Unreadable -> {
                StatusIcon(Icons.Filled.Warning, MaterialTheme.colorScheme.error)
                StatusText(stringResource(R.string.status_unreadable), MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
internal fun StatusIcon(icon: ImageVector, tint: Color) {
    Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
}

@Composable
internal fun StatusText(text: String, color: Color) {
    Spacer(Modifier.width(6.dp))
    Text(text, style = MaterialTheme.typography.bodyMedium, color = color)
}

@Composable
internal fun channelsLabel(count: Int): String = when (count) {
    1 -> stringResource(R.string.channels_mono)
    2 -> stringResource(R.string.channels_stereo)
    else -> stringResource(R.string.channels_many, count)
}

/** "42 MB", "1,2 GB" (Etapa 4.19.3). */
internal fun formatBytes(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb < 1000) "${mb.roundToLong()} MB"
    else NumberFormat.getNumberInstance().apply { maximumFractionDigits = 1 }.format(mb / 1024.0) + " GB"
}

internal fun formatKhz(hz: Int): String =
    NumberFormat.getNumberInstance().apply { maximumFractionDigits = 1 }.format(hz / 1000.0)

/** Durações curtas (amostras, clicks) aparecem em segundos com décimos para não virarem "0:00". */
internal fun formatDuration(durationMs: Long, locale: Locale = Locale.getDefault()): String {
    if (durationMs < 10_000) {
        val seconds = NumberFormat.getNumberInstance(locale).apply {
            minimumFractionDigits = 1
            maximumFractionDigits = 1
        }.format(durationMs / 1000.0)
        return "$seconds s"
    }
    val totalSeconds = durationMs / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds) else "%d:%02d".format(minutes, seconds)
}

/**
 * Avisos da setlist e do seletor (o relatório de importação tem cartão próprio). Retorna sem
 * desenhar nada para mensagens que não são deste tipo.
 */
@Composable
internal fun SessionNoticeCard(message: SessionMessage, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    val (title, body) = when (message) {
        SessionMessage.PickerUnavailable ->
            stringResource(R.string.error_title) to stringResource(R.string.error_picker_unavailable)
        is SessionMessage.SetlistUnreadable -> stringResource(R.string.setlist_unreadable_title) to (
            message.backupName?.let { stringResource(R.string.setlist_unreadable_body, it) }
                ?: stringResource(R.string.setlist_unreadable_body_no_backup)
            )
        SessionMessage.CoverFailed ->
            stringResource(R.string.cover_failed_title) to stringResource(R.string.cover_failed_body)
        SessionMessage.SetlistSaveFailed ->
            stringResource(R.string.setlist_save_failed_title) to stringResource(R.string.setlist_save_failed_body)
        is SessionMessage.PermissionLimitNear -> stringResource(R.string.permission_limit_title) to
            stringResource(R.string.permission_limit_body, message.used, message.limit)
        is SessionMessage.StillConverting -> stringResource(R.string.still_converting_title) to
            pluralStringResource(R.plurals.still_converting_body, message.tracks, message.tracks)
        is SessionMessage.ConversionNoSpace -> stringResource(R.string.conversion_no_space_title) to
            stringResource(R.string.conversion_no_space_body, message.neededBytes / (1024 * 1024))
        is SessionMessage.ImportFinished -> return
    }
    ErrorCard(title = title, message = body, onDismiss = onDismiss, modifier = modifier)
}
