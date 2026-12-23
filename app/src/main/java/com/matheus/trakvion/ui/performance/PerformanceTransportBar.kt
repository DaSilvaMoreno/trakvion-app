package com.matheus.trakvion.ui.performance

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.text.style.TextOverflow
import com.matheus.trakvion.ui.LocalLayoutSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.matheus.trakvion.R
import com.matheus.trakvion.playback.PlaybackInterruption
import com.matheus.trakvion.playback.PlaybackPreferences
import com.matheus.trakvion.playback.TransportError
import com.matheus.trakvion.playback.TransitionPhase
import com.matheus.trakvion.playback.TransportState
import com.matheus.trakvion.playback.TransportStatus
import com.matheus.trakvion.session.sectionEndingAt
import com.matheus.trakvion.session.MultitrackSession
import com.matheus.trakvion.session.Section
import com.matheus.trakvion.session.SongDetails
import com.matheus.trakvion.ui.session.ExcludedTracksText
import com.matheus.trakvion.ui.session.FadeRampIcon
import com.matheus.trakvion.ui.session.InterruptionText
import com.matheus.trakvion.ui.session.PauseIcon
import com.matheus.trakvion.ui.session.ReturnToStartIcon
import com.matheus.trakvion.ui.session.SessionAudioInfo
import com.matheus.trakvion.ui.session.SetlistIcon
import com.matheus.trakvion.ui.session.TransportErrorText
import com.matheus.trakvion.ui.session.formatClock
import com.matheus.trakvion.ui.session.stateLabel
import com.matheus.trakvion.ui.theme.StageColors
import com.matheus.trakvion.ui.theme.StageShapes
import java.text.NumberFormat
import kotlin.math.roundToInt

/** Altura útil dos controles da barra (a barra tem 64 dp). */
private val ControlHeight = 52.dp
/** Relógio em tela estreita (Etapa 4.18): o estado é cortado com "…" quando não cabe. */
private val ClockCompactWidth = 130.dp

/**
 * Área A (Etapa 4.1, organização da referência): BPM/compasso, relógio (com a seção atual), voltar
 * ao início, Play largo, Fade (toque longo escolhe 2/4/8 s), EDITAR, setlist e menu ⋮ (duração do
 * fade, informações da sessão e configuração do metrônomo).
 */
@Composable
fun PerformanceTransportBar(
    current: MultitrackSession?,
    status: TransportStatus,
    onPlay: () -> Unit,
    onPause: () -> Unit,
    onStop: () -> Unit,
    fadeDurationMs: Int,
    onFadeOut: () -> Unit,
    onFadeDurationChange: (Int) -> Unit,
    onEdit: () -> Unit,
    onOpenSetlist: () -> Unit,
    modifier: Modifier = Modifier,
    /** Seção em que a posição ouvida está; nula sem seções ou antes da primeira. */
    currentSection: Section? = null,
    /** Avanço automático em andamento (Etapa 4.2). */
    switching: Boolean = false,
    /** Crossfade entre músicas (Etapa 4.4): duração global, 0 = desligado. */
    crossfadeMs: Int = 0,
    onCrossfadeChange: (Int) -> Unit = {},
    /** Destino do salto armado (Etapa 4.9). */
    jumpSectionId: String? = null,
    onOpenMetronomeConfig: () -> Unit = {},
    /** Menu "Placa de áudio" (Etapa 4.16). */
    onOpenAudioOutputs: () -> Unit = {},
    /** Menu MIDI (Etapa 4.15). */
    onOpenMidi: () -> Unit = {},
    /** Transpose (Etapa 4.14): sobe e desce um semitom na música atual. */
    onTransposeUp: () -> Unit = {},
    onTransposeDown: () -> Unit = {},
) {
    val state = status.state
    val playing = state == TransportState.Playing
    val canPlay = current != null && current.tracks.isNotEmpty() && state != TransportState.Loading
    // Stop durante a troca automática cancela: a próxima fica carregada no início.
    val canStop = playing || state == TransportState.Paused || switching
    val colors = MaterialTheme.colorScheme
    var showInfo by remember { mutableStateOf(false) }

    // Etapa 4.18 (só paisagem): sempre uma linha. Em telas estreitas (abaixo de 840 dp) a caixa de
    // tempo, o tom e o relógio encolhem e EDITAR e a setlist entram no menu da engrenagem; |◀, Play
    // e Fade dividem o que sobra (até 150 dp cada).
    val layout = LocalLayoutSize.current
    val compact = !layout.wide
    // Seção em loop (Etapa 4.6): achada pelo início do trecho pedido.
    // Pelo fim do trecho: com BPM, o início do loop fica ajustado à batida, perto do marcador.
    val loopSection = status.loop?.let { loop -> current?.sections?.sectionEndingAt(loop.endMs, status.durationMs) }
    val jumpSection = status.jump?.let { current?.sections?.firstOrNull { it.id == jumpSectionId } }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = StageShapes.Panel,
        color = colors.surfaceContainerLow,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        BoxWithConstraints(Modifier.padding(6.dp)) {
            // Larguras fixas: tempo + tom + relógio, e EDITAR/setlist/engrenagem (ou só a engrenagem).
            val infoWidth = if (compact) 48.dp + 4.dp + 94.dp + 6.dp + ClockCompactWidth else 60.dp + 4.dp + 108.dp + 6.dp + 176.dp
            val toolsWidth = if (compact) 6.dp + ControlHeight else 6.dp + 76.dp + 6.dp + ControlHeight + 6.dp + ControlHeight
            val big = ((maxWidth - infoWidth - toolsWidth - 18.dp) / 3).coerceIn(52.dp, 150.dp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                TempoBox(current?.details, compact)
                Spacer(Modifier.width(4.dp))
                TransposeBox(current, onTransposeDown, onTransposeUp, compact)
                Spacer(Modifier.width(6.dp))
                ClockBox(
                    status, currentSection, switching, loopSection, jumpSection,
                    if (compact) Modifier.width(ClockCompactWidth) else Modifier.widthIn(min = 176.dp),
                )
                Spacer(Modifier.weight(1f).widthIn(min = 6.dp))
                // Três botões grandes e iguais, com as cores da referência: |◀ laranja, Play branco, Fade amarelo.
                BarButton(
                    icon = ReturnToStartIcon,
                    description = stringResource(R.string.transport_return_to_start),
                    enabled = canStop,
                    width = big,
                    onClick = onStop,
                    tint = StageColors.TransportReturn,
                )
                Spacer(Modifier.width(6.dp))
                PlayButton(playing = playing, enabled = playing || canPlay, width = big, onPlay = onPlay, onPause = onPause)
                Spacer(Modifier.width(6.dp))
                FadeButton(
                    playing = playing,
                    durationMs = fadeDurationMs,
                    remainingMs = status.fadeRemainingMs,
                    onFade = onFadeOut,
                    onDurationChange = onFadeDurationChange,
                    width = big,
                )
                Spacer(Modifier.width(6.dp))
                if (!compact) {
                    BoxedButton(enabled = current != null, onClick = onEdit, width = 76.dp) {
                        Text(stringResource(R.string.action_edit_short), style = MaterialTheme.typography.labelLarge)
                    }
                    Spacer(Modifier.width(6.dp))
                    BoxedButton(enabled = true, onClick = onOpenSetlist, width = ControlHeight) {
                        Icon(SetlistIcon, contentDescription = stringResource(R.string.action_open_setlist))
                    }
                    Spacer(Modifier.width(6.dp))
                }
                OverflowMenu(
                    fadeDurationMs = fadeDurationMs,
                    onFadeDurationChange = onFadeDurationChange,
                    crossfadeMs = crossfadeMs,
                    onCrossfadeChange = onCrossfadeChange,
                    onShowInfo = { showInfo = true },
                    onOpenMetronomeConfig = onOpenMetronomeConfig,
                    onOpenAudioOutputs = onOpenAudioOutputs,
                    onOpenMidi = onOpenMidi,
                    onEdit = if (compact && current != null) onEdit else null,
                    onOpenSetlist = if (compact) onOpenSetlist else null,
                )
            }
        }
    }

    if (showInfo) {
        AlertDialog(
            onDismissRequest = { showInfo = false },
            title = { Text(stringResource(R.string.session_info_title)) },
            text = {
                if (status.isLoaded) SessionAudioInfo(status)
                else Text(stringResource(R.string.transport_state_idle), color = colors.onSurfaceVariant)
            },
            confirmButton = { TextButton(onClick = { showInfo = false }) { Text(stringResource(R.string.action_done)) } },
        )
    }
}

/**
 * Avisos que antes ficavam dentro da barra (interrupção, erro, faixas excluídas). Só ocupam espaço
 * quando existem.
 */
@Composable
fun TransportNotices(status: TransportStatus, interruption: PlaybackInterruption?, modifier: Modifier = Modifier) {
    val error = status.error?.takeUnless { interruption != null && it == TransportError.OutputDisconnected }
    if (interruption == null && error == null && status.excluded.isEmpty()) return
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = StageShapes.Panel,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            interruption?.let { InterruptionText(it) }
            error?.let { TransportErrorText(it) }
            if (status.excluded.isNotEmpty()) ExcludedTracksText(status.excluded)
        }
    }
}

/** BPM e compasso digitados pelo usuário; sem dado, só um traço. */
@Composable
private fun TempoBox(details: SongDetails?, compact: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = StageShapes.Control,
        color = colors.surfaceContainerLow,  // Sem caixa, como na referência.
        modifier = Modifier.size(width = if (compact) 48.dp else 60.dp, height = ControlHeight),
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Text(
                text = details?.bpm?.toString() ?: "—",
                style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
                color = colors.onSurface,
            )
            Text(
                text = details?.timeSignature ?: "—",
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

/**
 * Transpose (Etapa 4.14): − e + mudam um semitom; no meio, só o número (sem nome de nota), aceso
 * quando a música está fora do tom original.
 */
@Composable
private fun TransposeBox(current: MultitrackSession?, onDown: () -> Unit, onUp: () -> Unit, compact: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val semitones = current?.transpose ?: 0
    val value = when {
        semitones > 0 -> "+$semitones"
        semitones < 0 -> "−${-semitones}"
        else -> "0"
    }
    val description = stringResource(R.string.transpose_description, value)
    Row(
        Modifier.height(ControlHeight).semantics { contentDescription = description },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TransposeStep("−", stringResource(R.string.transpose_down), current != null && semitones > MultitrackSession.MIN_TRANSPOSE, onDown, compact)
        Column(Modifier.width(if (compact) 34.dp else 40.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
                color = if (semitones != 0) colors.primary else colors.onSurface,
            )
            Text(stringResource(R.string.transpose_label), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        }
        TransposeStep("+", stringResource(R.string.transpose_up), current != null && semitones < MultitrackSession.MAX_TRANSPOSE, onUp, compact)
    }
}

@Composable
private fun TransposeStep(label: String, description: String, enabled: Boolean, onClick: () -> Unit, compact: Boolean = false) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(width = if (compact) 30.dp else 34.dp, height = ControlHeight).semantics { contentDescription = description },
        shape = StageShapes.Control,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(label, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold))
        }
    }
}

/** Posição em destaque; abaixo, a seção atual (na cor dela) ou o estado, e a duração. */
@Composable
private fun ClockBox(
    status: TransportStatus,
    section: Section?,
    switching: Boolean,
    loopSection: Section?,
    jumpSection: Section?,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val state = status.state
    val preparing = status.buffering && state == TransportState.Playing
    // Crossfade em andamento: a música que entra já é a mostrada; a anterior ainda soa.
    val transitioning = status.transition?.phase == TransitionPhase.Running
    Surface(
        shape = StageShapes.Control,
        color = colors.surfaceContainerHigh,
        modifier = modifier.height(ControlHeight),
    ) {
        Column(Modifier.padding(horizontal = 10.dp), verticalArrangement = Arrangement.Center) {
            Text(
                text = if (status.isLoaded) formatClock(status.displayMs) else "–:––",
                style = MaterialTheme.typography.titleLarge.copy(fontFamily = FontFamily.Monospace),
                color = colors.onSurface,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (state == TransportState.Loading || preparing || switching) {
                    CircularProgressIndicator(modifier = Modifier.size(10.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(4.dp))
                }
                val label = when {
                    switching -> stringResource(R.string.transport_state_switching).uppercase()
                    transitioning -> stringResource(R.string.transport_state_crossfade).uppercase()
                    status.jump != null && jumpSection != null ->
                        stringResource(R.string.jump_label, sectionDisplayName(jumpSection)).uppercase()
                    status.loop?.exiting == true -> stringResource(R.string.loop_exiting_label).uppercase()
                    status.loop != null && loopSection != null ->
                        stringResource(R.string.loop_label, sectionDisplayName(loopSection)).uppercase()
                    preparing -> stringResource(R.string.transport_state_buffering).uppercase()
                    section != null && state == TransportState.Playing -> sectionDisplayName(section)
                    else -> stateLabel(state).uppercase()
                }
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = when {
                        switching -> colors.primary
                        transitioning -> colors.primary
                        status.loop != null || status.jump != null -> colors.primary
                        section != null && state == TransportState.Playing && !preparing -> sectionColor(section.kind)
                        state == TransportState.Playing -> colors.primary
                        state == TransportState.Error -> colors.error
                        else -> colors.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (status.isLoaded) {
                    Text(
                        text = " / " + formatClock(status.durationMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun BarButton(
    icon: ImageVector,
    description: String,
    enabled: Boolean,
    width: Dp,
    onClick: () -> Unit,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.width(width).height(ControlHeight).semantics { contentDescription = description },
        shape = StageShapes.Control,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = if (enabled) tint else tint.copy(alpha = 0.35f),
    ) {
        Box(contentAlignment = Alignment.Center) { Icon(icon, contentDescription = null, modifier = Modifier.size(28.dp)) }
    }
}

/** Caixa escura da barra (EDITAR, setlist, ajustes), como na referência. */
@Composable
private fun BoxedButton(enabled: Boolean, onClick: () -> Unit, width: Dp, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(width = width, height = ControlHeight),
        shape = StageShapes.Control,
        color = colors.surfaceContainerHigh,
        contentColor = if (enabled) colors.onSurfaceVariant else colors.onSurfaceVariant.copy(alpha = 0.35f),
    ) {
        Box(contentAlignment = Alignment.Center) { content() }
    }
}

/** Play largo como na referência: ícone branco numa caixa escura. */
@Composable
private fun PlayButton(playing: Boolean, enabled: Boolean, width: Dp, onPlay: () -> Unit, onPause: () -> Unit, modifier: Modifier = Modifier) {
    val white = MaterialTheme.colorScheme.onSurface
    Surface(
        onClick = if (playing) onPause else onPlay,
        enabled = enabled,
        modifier = modifier.width(width).height(ControlHeight),
        shape = StageShapes.Control,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = if (enabled) white else white.copy(alpha = 0.35f),
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (playing) {
                Icon(PauseIcon, contentDescription = stringResource(R.string.transport_pause), modifier = Modifier.size(34.dp))
            } else {
                Icon(Icons.Filled.PlayArrow, contentDescription = stringResource(R.string.transport_play), modifier = Modifier.size(40.dp))
            }
        }
    }
}

/**
 * Fade de performance: toque inicia (só tocando); toque longo escolhe 2, 4 ou 8 s. Durante o fade
 * mostra o tempo que falta; um segundo toque é ignorado (Stop e Pausa continuam agindo na hora).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FadeButton(
    playing: Boolean,
    durationMs: Int,
    remainingMs: Int?,
    onFade: () -> Unit,
    onDurationChange: (Int) -> Unit,
    width: Dp = 76.dp,
    modifier: Modifier = Modifier,
) {
    val fading = remainingMs != null
    val colors = MaterialTheme.colorScheme
    val description = fadeDescription(durationMs, remainingMs)
    var choosing by remember { mutableStateOf(false) }
    // Amarelo da referência; durante o fade, verde (estado funcional).
    val yellow = StageColors.FadeYellow
    val content = when {
        fading -> colors.primary
        playing -> yellow
        else -> yellow.copy(alpha = 0.35f)
    }
    Box(modifier) {
        Surface(
            modifier = Modifier
                .width(width)
                .height(ControlHeight)
                .semantics { contentDescription = description }
                .combinedClickable(
                    role = Role.Button,
                    onClick = { if (playing && !fading) onFade() },
                    onLongClick = { choosing = true },
                ),
            shape = StageShapes.Control,
            color = if (fading) colors.primaryContainer else colors.surfaceContainerHigh,
            contentColor = content,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Icon(FadeRampIcon, contentDescription = null, modifier = Modifier.size(22.dp))
                Text(
                    text = if (fading) formatSeconds(remainingMs ?: 0, decimals = 1) else formatSeconds(durationMs, decimals = 0),
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                )
            }
        }
        DropdownMenu(expanded = choosing, onDismissRequest = { choosing = false }) {
            FadeDurationItems(durationMs) {
                onDurationChange(it)
                choosing = false
            }
        }
    }
}

@Composable
private fun OverflowMenu(
    fadeDurationMs: Int,
    onFadeDurationChange: (Int) -> Unit,
    crossfadeMs: Int,
    onCrossfadeChange: (Int) -> Unit,
    onShowInfo: () -> Unit,
    onOpenMetronomeConfig: () -> Unit,
    onOpenAudioOutputs: () -> Unit,
    onOpenMidi: () -> Unit,
    /** Celular (Etapa 4.18): EDITAR e a setlist entram no menu; nulos, ficam na barra. */
    onEdit: (() -> Unit)? = null,
    onOpenSetlist: (() -> Unit)? = null,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        // Engrenagem, como na referência (antes ⋮): duração do fade, crossfade e informações.
        BoxedButton(enabled = true, onClick = { open = true }, width = ControlHeight) {
            Icon(Icons.Filled.Settings, contentDescription = stringResource(R.string.action_more))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            onEdit?.let { edit ->
                DropdownMenuItem(text = { Text(stringResource(R.string.menu_edit_song)) }, onClick = { open = false; edit() })
            }
            onOpenSetlist?.let { openSetlist ->
                DropdownMenuItem(text = { Text(stringResource(R.string.action_open_setlist)) }, onClick = { open = false; openSetlist() })
            }
            if (onEdit != null || onOpenSetlist != null) HorizontalDivider()
            DropdownMenuItem(
                text = { Text(stringResource(R.string.metronome_menu_item)) },
                onClick = {
                    open = false
                    onOpenMetronomeConfig()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.outputs_menu_item)) },
                onClick = {
                    open = false
                    onOpenAudioOutputs()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.midi_menu_item)) },
                onClick = {
                    open = false
                    onOpenMidi()
                },
            )
            HorizontalDivider()
            FadeDurationItems(fadeDurationMs) {
                onFadeDurationChange(it)
                open = false
            }
            HorizontalDivider()
            CrossfadeItems(crossfadeMs) {
                onCrossfadeChange(it)
                open = false
            }
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text(stringResource(R.string.session_info_title)) },
                onClick = {
                    open = false
                    onShowInfo()
                },
            )
        }
    }
}

/** Título "Duração do fade" e as opções 2, 4 e 8 s (a atual com ✓). */
@Composable
private fun FadeDurationItems(selectedMs: Int, onSelect: (Int) -> Unit) {
    Text(
        text = stringResource(R.string.fade_duration_label),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
    )
    PlaybackPreferences.FadeDurationsMs.forEach { ms ->
        DropdownMenuItem(
            text = { Text(formatSeconds(ms, decimals = 0)) },
            onClick = { onSelect(ms) },
            trailingIcon = {
                if (ms == selectedMs) Icon(Icons.Filled.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            },
        )
    }
}

/** Título "Crossfade entre músicas" e as opções desligado, 3, 5 e 8 s (a atual com ✓). */
@Composable
private fun CrossfadeItems(selectedMs: Int, onSelect: (Int) -> Unit) {
    Text(
        text = stringResource(R.string.crossfade_label),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
    )
    PlaybackPreferences.CrossfadeDurationsMs.forEach { ms ->
        DropdownMenuItem(
            text = { Text(if (ms == 0) stringResource(R.string.crossfade_off) else formatSeconds(ms, decimals = 0)) },
            onClick = { onSelect(ms) },
            trailingIcon = {
                if (ms == selectedMs) Icon(Icons.Filled.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            },
        )
    }
}

@Composable
private fun fadeDescription(durationMs: Int, remainingMs: Int?): String =
    if (remainingMs != null) stringResource(R.string.fade_in_progress, formatSeconds(remainingMs, decimals = 1))
    else stringResource(R.string.fade_action_long_press, formatSeconds(durationMs, decimals = 0))

/** "4 s", "2,3 s" (vírgula do idioma do aparelho). */
private fun formatSeconds(ms: Int, decimals: Int): String {
    val format = NumberFormat.getNumberInstance().apply {
        minimumFractionDigits = decimals
        maximumFractionDigits = decimals
    }
    return "${format.format(ms / 1000.0)} s"
}
