package com.matheus.trakvion.ui.performance

import com.matheus.trakvion.ui.LocalLayoutSize

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.matheus.trakvion.R
import com.matheus.trakvion.playback.TransitionPhase
import com.matheus.trakvion.playback.TransportState
import com.matheus.trakvion.playback.TransportStatus
import com.matheus.trakvion.session.Section
import com.matheus.trakvion.session.SongDetails
import com.matheus.trakvion.session.SongTrim
import com.matheus.trakvion.session.sectionEndingAt
import com.matheus.trakvion.ui.theme.StageShapes
import com.matheus.trakvion.waveform.SongWaveform
import androidx.compose.ui.text.style.TextOverflow
import kotlin.math.abs

/** Coluna à esquerda com o botão "+ Seção", o retorno e o "1×" (fora da área de tempo). */
private val GutterWidth = 44.dp
/** Trilho com os pontos das seções, embaixo da forma de onda. */
private val RailHeight = 14.dp
/** Distância mínima entre linhas de compasso. */
private val MinBarSpacing = 6.dp
/** Zoom máximo: a janela mostra pelo menos este trecho da música. */
private const val MinVisibleMs = 8_000L
/** Perto da borda, arrastar para buscar com zoom rola a janela junto. */
private val EdgeScrollZone = 32.dp

/**
 * Área C: forma de onda de 120 dp com seções, marcadores, linhas de compasso, cursor e trilho.
 *
 * Por padrão a música inteira cabe na largura (Etapa 4.5). Um dedo: arrastar mostra o destino e
 * soltar busca (tocar não busca, como na 4.1). Dois dedos: pinça aproxima/afasta e arrastar rola
 * a janela. Com zoom, a janela acompanha o cursor tocando e o "1×" volta à música inteira.
 */
@Composable
fun TimelinePanel(
    status: TransportStatus,
    waveform: SongWaveform,
    onSeek: (positionMs: Long) -> Unit,
    modifier: Modifier = Modifier,
    sections: List<Section> = emptyList(),
    details: SongDetails? = null,
    onAddSection: () -> Unit = {},
    onJumpToSection: (sectionId: String) -> Unit = {},
    onEditSection: (sectionId: String) -> Unit = {},
    loopSectionId: String? = null,
    onToggleLoop: (sectionId: String) -> Unit = {},
    jumpSectionId: String? = null,
    previousPositionMs: Long? = null,
    onReturnToPreviousPosition: () -> Unit = {},
    /** Trecho tocado (Etapa 4.13): desenhado sempre; editado pelo lápis. */
    trim: SongTrim = SongTrim(),
    onTrimChange: (SongTrim) -> Unit = {},
) {
    val loaded = status.isLoaded
    val durationMs = status.durationMs
    val scaleMs = if (loaded) durationMs else (waveform as? SongWaveform.Ready)?.durationMs ?: 0L
    val seekEnabled = loaded && status.state != TransportState.Loading && scaleMs > 0
    var dragMs by remember { mutableStateOf<Long?>(null) }
    val shownMs = dragMs ?: status.displayMs
    val colors = MaterialTheme.colorScheme

    // Zoom e início da janela (fração da música); outra música volta à música inteira.
    var zoom by remember(scaleMs) { mutableFloatStateOf(1f) }
    var windowStart by remember(scaleMs) { mutableFloatStateOf(0f) }
    // Lápis (Etapa 4.13): alças do trecho visíveis e arrastáveis; outra música sai do modo.
    var editingTrim by remember(scaleMs) { mutableStateOf(false) }
    var trimDrag by remember { mutableStateOf<Pair<TrimHandle, SongTrim>?>(null) }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = StageShapes.Panel,
        color = colors.surfaceContainerLow,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Row(Modifier.padding(end = 12.dp, top = 4.dp, bottom = 4.dp)) {
            Column(
                Modifier.width(GutterWidth).padding(top = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                AddSectionButton(enabled = loaded, onClick = onAddSection)
                TrimEditButton(
                    active = editingTrim,
                    enabled = scaleMs > 0,
                    onClick = { editingTrim = !editingTrim },
                )
                if (editingTrim && !trim.isDefault) {
                    GutterIconButton(
                        icon = Icons.Filled.Refresh,
                        description = stringResource(R.string.timeline_trim_restore),
                        onClick = { onTrimChange(SongTrim()) },
                    )
                }
                if (previousPositionMs != null && loaded) {
                    GutterButton(
                        label = null,
                        description = stringResource(R.string.timeline_return_description, formatRulerLabel(previousPositionMs)),
                        onClick = onReturnToPreviousPosition,
                    )
                }
                if (zoom > 1.01f) {
                    GutterButton(
                        label = "1×",
                        description = stringResource(R.string.timeline_zoom_reset_description),
                        onClick = { zoom = 1f; windowStart = 0f },
                    )
                }
            }
            Column(Modifier.weight(1f)) {
                SeekableWaveform(
                    waveform = waveform,
                    sections = sections,
                    details = details,
                    scaleMs = scaleMs,
                    loaded = loaded,
                    shownMs = shownMs,
                    dragMs = dragMs,
                    seekEnabled = seekEnabled,
                    zoom = zoom,
                    windowStart = windowStart,
                    onView = { z, start -> zoom = z; windowStart = start },
                    onDrag = { dragMs = it },
                    onRelease = { target ->
                        dragMs = null
                        target?.let(onSeek)
                    },
                    onJumpToSection = onJumpToSection,
                    onEditSection = onEditSection,
                    loopSectionId = loopSectionId,
                    loopAvailable = loaded && status.transition?.phase != TransitionPhase.Running,
                    exitingStartMs = status.loop?.takeIf { it.exiting }
                        ?.let { loop -> sections.sectionEndingAt(loop.endMs, scaleMs)?.startMs },
                    onToggleLoop = onToggleLoop,
                    jumpSectionId = jumpSectionId.takeIf { status.jump != null },
                    isPlaying = status.state == TransportState.Playing,
                    trim = trim,
                    editingTrim = editingTrim,
                    trimDrag = trimDrag,
                    onTrimDragging = { handle, draft -> trimDrag = if (handle != null && draft != null) handle to draft else null },
                    onTrimCommit = onTrimChange,
                )
                SectionRail(
                    sections = sections,
                    scaleMs = scaleMs,
                    playedMs = if (loaded) shownMs else null,
                    zoom = zoom,
                    windowStart = windowStart,
                )
            }
        }
    }
}

@Composable
private fun AddSectionButton(enabled: Boolean, onClick: () -> Unit) {
    val description = stringResource(R.string.action_add_section)
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(width = 34.dp, height = 24.dp).semantics { contentDescription = description },
        shape = StageShapes.Small,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
    ) {
        Box(contentAlignment = Alignment.Center) { Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(16.dp)) }
    }
}

/** Lápis: liga e desliga a edição do começo, do fim e dos fades (aceso quando ligado). */
@Composable
private fun TrimEditButton(active: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val description = stringResource(if (active) R.string.timeline_trim_done else R.string.timeline_trim_edit)
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(width = 34.dp, height = 24.dp).semantics { contentDescription = description },
        shape = StageShapes.Small,
        color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = when {
            active -> MaterialTheme.colorScheme.onPrimary
            enabled -> MaterialTheme.colorScheme.primary
            else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
        },
    ) {
        Box(contentAlignment = Alignment.Center) { Icon(Icons.Filled.Edit, contentDescription = null, modifier = Modifier.size(16.dp)) }
    }
}

@Composable
private fun GutterIconButton(icon: ImageVector, description: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier.size(width = 34.dp, height = 24.dp).semantics { contentDescription = description },
        shape = StageShapes.Small,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.primary,
    ) {
        Box(contentAlignment = Alignment.Center) { Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp)) }
    }
}

@Composable
private fun GutterButton(label: String?, description: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier.size(width = 34.dp, height = 24.dp).semantics { contentDescription = description },
        shape = StageShapes.Small,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.primary,
    ) {
        Box(contentAlignment = Alignment.Center) {
            // Sem texto: seta de voltar (o "↩" vira emoji colorido em alguns aparelhos).
            if (label == null) Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, modifier = Modifier.size(16.dp))
            else Text(label, style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold))
        }
    }
}

/** Zoom máximo para a música: a janela nunca fica menor que [MinVisibleMs]. */
internal fun maxTimelineZoom(scaleMs: Long): Float = (scaleMs.toFloat() / MinVisibleMs).coerceAtLeast(1f)

/** Início da janela (fração) limitado para a janela caber na música. */
internal fun clampWindowStart(start: Float, zoom: Float): Float = start.coerceIn(0f, (1f - 1f / zoom).coerceAtLeast(0f))

@Composable
private fun SeekableWaveform(
    waveform: SongWaveform,
    sections: List<Section>,
    details: SongDetails?,
    scaleMs: Long,
    loaded: Boolean,
    shownMs: Long,
    dragMs: Long?,
    seekEnabled: Boolean,
    zoom: Float,
    windowStart: Float,
    onView: (zoom: Float, windowStart: Float) -> Unit,
    onDrag: (Long) -> Unit,
    onRelease: (Long?) -> Unit,
    onJumpToSection: (String) -> Unit,
    onEditSection: (String) -> Unit,
    loopSectionId: String?,
    loopAvailable: Boolean,
    exitingStartMs: Long?,
    onToggleLoop: (String) -> Unit,
    jumpSectionId: String?,
    isPlaying: Boolean,
    trim: SongTrim,
    editingTrim: Boolean,
    trimDrag: Pair<TrimHandle, SongTrim>?,
    onTrimDragging: (TrimHandle?, SongTrim?) -> Unit,
    onTrimCommit: (SongTrim) -> Unit,
) {
    val cursor = MaterialTheme.colorScheme.onSurface
    val description = stringResource(R.string.timeline_seek_description)
    val drag by rememberUpdatedState(onDrag)
    val release by rememberUpdatedState(onRelease)
    val view by rememberUpdatedState(onView)
    val currentZoom by rememberUpdatedState(zoom)
    val currentStart by rememberUpdatedState(windowStart)
    var touching by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val edgeZonePx = with(density) { EdgeScrollZone.toPx() }

    // Tocando com zoom: quando o cursor sai da janela, ela pula para mostrá-lo (a 20% da borda).
    if (isPlaying && !touching && zoom > 1.01f && scaleMs > 0) {
        val cursorFraction = shownMs.toFloat() / scaleMs
        val windowEnd = windowStart + 1f / zoom
        if (cursorFraction < windowStart || cursorFraction > windowEnd) {
            LaunchedEffect(cursorFraction > windowEnd, cursorFraction < windowStart, zoom) {
                view(zoom, clampWindowStart(cursorFraction - 0.2f / zoom, zoom))
            }
        }
    }

    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .height(LocalLayoutSize.current.waveformHeight)
            .clipToBounds()
            .semantics { contentDescription = description }
            .pointerInput(seekEnabled, scaleMs) {
                if (!seekEnabled) return@pointerInput
                val width = size.width.toFloat()
                // Posição da música sob o dedo, na janela atual.
                fun msAt(x: Float): Long {
                    val fraction = currentStart + (x / width).coerceIn(0f, 1f) / currentZoom
                    return (scaleMs * fraction.coerceIn(0f, 1f)).toLong()
                }
                awaitEachGesture {
                    // Marcadores e botões de loop ficam com o próprio toque (já consumido).
                    val down = awaitFirstDown()
                    touching = true
                    var seeking = false
                    var twoFingers = false
                    var lastX = down.position.x
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        if (pressed.size >= 2) {
                            // Dois dedos: pinça e rolagem; uma busca em andamento é cancelada.
                            twoFingers = true
                            val zoomChange = event.calculateZoom()
                            val centroid = event.calculateCentroid(useCurrent = true).x
                            val pan = event.calculatePan().x
                            val oldZoom = currentZoom
                            val newZoom = (oldZoom * zoomChange).coerceIn(1f, maxTimelineZoom(scaleMs))
                            // O ponto sob os dedos fica no lugar ao aproximar ou afastar.
                            val anchor = currentStart + (centroid / width) / oldZoom
                            val start = anchor - (centroid / width) / newZoom - (pan / width) / newZoom
                            view(newZoom, clampWindowStart(start, newZoom))
                            event.changes.forEach { it.consume() }
                            continue
                        }
                        if (twoFingers) continue  // Depois da pinça, o dedo que sobrou não busca.
                        val change = pressed.first()
                        if (!seeking && abs(change.position.x - down.position.x) > viewConfiguration.touchSlop) seeking = true
                        if (seeking) {
                            change.consume()
                            lastX = change.position.x
                            // Com zoom, encostar na borda rola a janela para continuar buscando.
                            if (currentZoom > 1.01f) {
                                val step = 0.01f / currentZoom
                                if (lastX < edgeZonePx) view(currentZoom, clampWindowStart(currentStart - step, currentZoom))
                                if (lastX > width - edgeZonePx) view(currentZoom, clampWindowStart(currentStart + step, currentZoom))
                            }
                            drag(msAt(lastX))
                        }
                    }
                    touching = false
                    // Soltar depois de arrastar com um dedo busca; tocar ou pinçar não.
                    release(if (seeking && !twoFingers) msAt(lastX) else null)
                }
            },
    ) {
        val viewportPx = constraints.maxWidth.toFloat()
        val contentWidthDp = with(density) { (viewportPx * zoom).toDp() }
        val offsetPx = viewportPx * zoom * windowStart

        Box(
            Modifier
                .fillMaxHeight()
                .width(contentWidthDp)
                .graphicsLayer { translationX = -offsetPx },
        ) {
            SectionBands(sections, scaleMs, Modifier.matchParentSize())
            BarLines(scaleMs, barDurationMs(details?.bpm, details?.timeSignature), Modifier.matchParentSize())
            WaveformView(
                waveform = waveform,
                totalMs = scaleMs,
                playedMs = if (loaded) shownMs else null,
                modifier = Modifier.matchParentSize(),
            )
            // Trecho tocado: sombra fora dele e curvas dos fades; com o lápis, as alças.
            TrimOverlay(
                trim = trim,
                scaleMs = scaleMs,
                editing = editingTrim,
                onDragging = onTrimDragging,
                onCommit = onTrimCommit,
                modifier = Modifier.matchParentSize(),
            )
            if (loaded && scaleMs > 0) {
                val dragging = dragMs != null
                Canvas(Modifier.fillMaxSize()) {
                    // Cursor branco com uma marca no topo, como na referência.
                    val x = (size.width * shownMs / scaleMs).coerceIn(0f, size.width)
                    drawLine(cursor, Offset(x, 0f), Offset(x, size.height), strokeWidth = (if (dragging) 3 else 2).dp.toPx())
                    val capWidth = 6.dp.toPx()
                    drawRoundRect(
                        cursor,
                        Offset((x - capWidth / 2).coerceIn(0f, size.width - capWidth), 0f),
                        Size(capWidth, 10.dp.toPx()),
                        CornerRadius(2.dp.toPx()),
                    )
                }
            }
            SectionMarkerOverlay(
                sections = if (scaleMs > 0) sections else emptyList(),
                totalMs = scaleMs,
                jumpEnabled = seekEnabled,
                onJump = onJumpToSection,
                onEdit = onEditSection,
                jumpSectionId = jumpSectionId,
            )
            SectionLoopOverlay(
                sections = if (scaleMs > 0 && loaded) sections else emptyList(),
                totalMs = scaleMs,
                available = loopAvailable,
                loopSectionId = loopSectionId,
                exitingStartMs = exitingStartMs,
                onToggle = onToggleLoop,
            )
        }
        if (dragMs != null && scaleMs > 0) {
            // Destino da busca junto ao dedo, na janela visível.
            val fraction = ((dragMs.toFloat() / scaleMs - windowStart) * zoom).coerceIn(0f, 1f)
            Text(
                text = formatRulerLabel(dragMs),
                style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .align(BiasAlignment(horizontalBias = 2f * fraction - 1f, verticalBias = 1f))
                    .padding(bottom = 4.dp)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest, StageShapes.Small)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        if (trimDrag != null) {
            // O que está sendo ajustado, no alto e no meio da onda.
            val (handle, draft) = trimDrag
            val text = when (handle) {
                TrimHandle.Start -> stringResource(R.string.timeline_trim_start, formatRulerLabel(draft.startMs))
                TrimHandle.End -> stringResource(R.string.timeline_trim_end, formatRulerLabel(draft.endIn(scaleMs)))
                TrimHandle.FadeIn -> stringResource(R.string.timeline_trim_fade_in, formatSeconds(draft.fadeInMs))
                TrimHandle.FadeOut -> stringResource(R.string.timeline_trim_fade_out, formatSeconds(draft.fadeOutMs))
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 18.dp)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest, StageShapes.Small)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        } else if (editingTrim) {
            Text(
                text = stringResource(R.string.timeline_trim_hint),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 2.dp),
            )
        }
        // Durante "Gerando forma de onda…" o aviso sairia por cima do progresso (celular, Etapa 4.18).
        if (!loaded && waveform !is SongWaveform.Preparing) {
            Text(
                text = stringResource(R.string.timeline_load_hint),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.align(Alignment.BottomStart).padding(start = 4.dp, bottom = 2.dp),
            )
        }
    }
}

/** Linhas de compasso bem discretas; só existem com BPM e compasso digitados. */
@Composable
private fun BarLines(scaleMs: Long, barMs: Double?, modifier: Modifier = Modifier) {
    if (scaleMs <= 0 || barMs == null) return
    val line = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f)
    Canvas(modifier) {
        val barPx = (size.width * barMs / scaleMs).toFloat()
        val every = barLineEvery(barPx, MinBarSpacing.toPx())
        barLinePositionsMs(scaleMs, barMs, every).forEach { ms ->
            val x = size.width * ms / scaleMs
            drawLine(line, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1f)
        }
    }
}

/** Trilho fino com a música inteira: pontos das seções e, com zoom, a janela visível. */
@Composable
private fun SectionRail(
    sections: List<Section>,
    scaleMs: Long,
    playedMs: Long?,
    zoom: Float,
    windowStart: Float,
) {
    val idle = MaterialTheme.colorScheme.outlineVariant
    val played = MaterialTheme.colorScheme.primary
    val window = MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)
    Canvas(Modifier.fillMaxWidth().height(RailHeight)) {
        if (scaleMs <= 0) return@Canvas
        val y = size.height / 2
        drawLine(idle, Offset(0f, y), Offset(size.width, y), strokeWidth = 1.dp.toPx())
        val playedX = playedMs?.let { (size.width * it / scaleMs).coerceIn(0f, size.width) }
        if (playedX != null && playedX > 0f) {
            drawLine(played, Offset(0f, y), Offset(playedX, y), strokeWidth = 2.dp.toPx())
        }
        val radius = 3.dp.toPx()
        sections.forEach { section ->
            val x = (size.width * section.startMs / scaleMs).coerceIn(radius, size.width - radius)
            val passed = playedMs != null && section.startMs <= playedMs
            drawCircle(if (passed) played else idle, radius, Offset(x, y))
        }
        if (zoom > 1.01f) {
            drawRect(
                color = window,
                topLeft = Offset(size.width * windowStart, y - 4.dp.toPx()),
                size = Size((size.width / zoom).coerceAtLeast(4.dp.toPx()), 8.dp.toPx()),
            )
        }
    }
}

internal fun timelinePositionMs(x: Float, width: Float, durationMs: Long): Long {
    if (width <= 0f || durationMs <= 0) return 0
    return (durationMs * (x / width).coerceIn(0f, 1f)).toLong()
}

internal fun barDurationMs(bpm: Int?, timeSignature: String?): Double? {
    if (bpm == null || bpm <= 0) return null
    timeSignature?.substringBefore('/')?.toIntOrNull()?.takeIf { it > 0 } ?: return null
    return com.matheus.trakvion.metronome.MetronomeMath.beatsPerBar(timeSignature) * 60_000.0 / bpm
}

internal fun barLineEvery(barPx: Float, minPx: Float): Int {
    if (barPx <= 0f) return 0
    var every = 1
    while (barPx * every < minPx && every < MAX_BAR_STEP) every *= 2
    return every
}

private const val MAX_BAR_STEP = 1 shl 16

internal fun barLinePositionsMs(durationMs: Long, barMs: Double, every: Int): List<Long> {
    if (durationMs <= 0 || barMs <= 0.0 || every <= 0) return emptyList()
    val step = barMs * every
    val count = ((durationMs - 1) / step).toInt()
    return (1..count).map { (it * step).toLong() }
}

internal fun rulerStepMs(durationMs: Long): Long =
    listOf(5_000L, 10_000L, 15_000L, 30_000L, 60_000L, 120_000L, 300_000L, 600_000L)
        .firstOrNull { durationMs / it <= 8 } ?: 1_800_000L

/** Duração curta em segundos com uma casa, como "2,5 s". */
internal fun formatSeconds(ms: Long): String =
    "%.1f s".format(java.util.Locale.ROOT, ms / 1000.0).replace('.', ',')

internal fun formatRulerLabel(ms: Long): String {
    val totalSeconds = ms / 1000
    return "%d:%02d".format(java.util.Locale.ROOT, totalSeconds / 60, totalSeconds % 60)
}
