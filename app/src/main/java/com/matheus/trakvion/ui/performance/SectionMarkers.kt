package com.matheus.trakvion.ui.performance

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.matheus.trakvion.ui.theme.StageColors
import com.matheus.trakvion.ui.theme.StageShapes
import com.matheus.trakvion.R
import com.matheus.trakvion.session.Section
import com.matheus.trakvion.session.SectionKind
import com.matheus.trakvion.session.loopRange
import com.matheus.trakvion.ui.session.LoopIcon

/** Marcador dentro da forma de onda: diâmetro (largura mínima) e recuo da borda da seção. */
private val MarkerSize = 26.dp
private val MarkerInset = 4.dp

/** Uma cor por tipo de seção, usada no marcador e na faixa de fundo. */
fun sectionColor(kind: SectionKind): Color = when (kind) {
    SectionKind.Intro -> StageColors.SectionIntro
    SectionKind.Verse -> StageColors.SectionVerse
    SectionKind.PreChorus -> StageColors.SectionPreChorus
    SectionKind.Chorus -> StageColors.SectionChorus
    SectionKind.Bridge -> StageColors.SectionBridge
    SectionKind.Instrumental -> StageColors.SectionInstrumental
    SectionKind.Interlude -> StageColors.SectionInterlude
    SectionKind.Solo -> StageColors.SectionSolo
    SectionKind.Break -> StageColors.SectionBreak
    SectionKind.Outro -> StageColors.SectionOutro
    SectionKind.Custom -> StageColors.SectionCustom
}

/** Nome completo: "Intro", "Verso 2", "Refrão", ou o nome livre. */
@Composable
fun sectionDisplayName(section: Section): String = when (section.kind) {
    SectionKind.Intro -> stringResource(R.string.section_intro)
    SectionKind.Verse -> section.number?.let { stringResource(R.string.section_verse_number, it) }
        ?: stringResource(R.string.section_verse)
    SectionKind.PreChorus -> stringResource(R.string.section_pre_chorus)
    SectionKind.Chorus -> stringResource(R.string.section_chorus)
    SectionKind.Bridge -> stringResource(R.string.section_bridge)
    SectionKind.Instrumental -> stringResource(R.string.section_instrumental)
    SectionKind.Interlude -> stringResource(R.string.section_interlude)
    SectionKind.Solo -> stringResource(R.string.section_solo)
    SectionKind.Break -> stringResource(R.string.section_break)
    SectionKind.Outro -> stringResource(R.string.section_outro)
    SectionKind.Custom -> section.customName.orEmpty()
}

/**
 * Marcadores das seções dentro da forma de onda (Etapa 4.5, como a referência): um círculo com
 * contorno na cor da seção e a sigla dentro, no canto superior esquerdo de cada seção (siglas longas
 * viram uma pílula). Toque simples salta para a seção (só com a música carregada); toque longo edita.
 * Fica sobre a área de arrasto: o toque é do marcador, o arrasto horizontal continua buscando.
 * O destino de um salto armado (Etapa 4.9, [jumpSectionId]) pisca com um anel branco.
 */
@Composable
fun SectionMarkerOverlay(
    sections: List<Section>,
    totalMs: Long,
    jumpEnabled: Boolean,
    onJump: (sectionId: String) -> Unit,
    onEdit: (sectionId: String) -> Unit,
    modifier: Modifier = Modifier,
    jumpSectionId: String? = null,
) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        if (totalMs <= 0) return@BoxWithConstraints
        val width = maxWidth
        val pulse by rememberInfiniteTransition(label = "salto").animateFloat(
            initialValue = 1f,
            targetValue = 0.25f,
            animationSpec = infiniteRepeatable(tween(450), RepeatMode.Reverse),
            label = "anel",
        )
        sections.forEach { section ->
            val fraction = (section.startMs.toFloat() / totalMs).coerceIn(0f, 1f)
            // Logo depois do início da seção; perto do fim, encosta na borda direita.
            val x = (width * fraction + MarkerInset).coerceAtMost(width - MarkerSize)
            val color = sectionColor(section.kind)
            val name = sectionDisplayName(section)
            val target = section.id == jumpSectionId
            val description = if (target) stringResource(R.string.section_marker_jump_armed, name)
            else stringResource(R.string.section_marker_description, name)
            Box(
                Modifier
                    .offset(x = x, y = MarkerInset)
                    .widthIn(min = MarkerSize)
                    .height(MarkerSize)
                    .background(color, CircleShape)  // Círculo cheio na cor da seção (Etapa 4.7, referência).
                    .then(if (target) Modifier.border(2.dp, Color.White.copy(alpha = pulse), CircleShape) else Modifier)
                    .semantics {
                        contentDescription = description
                        onClick { if (jumpEnabled) onJump(section.id); true }
                        onLongClick { onEdit(section.id); true }
                    }
                    .markerGestures(
                        key = section.id to jumpEnabled,
                        onTap = { if (jumpEnabled) onJump(section.id) },
                        onLongPress = { onEdit(section.id) },
                    )
                    .padding(horizontal = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = section.shortLabel,
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                    color = StageColors.OnColored,
                    maxLines = 1,
                )
            }
        }
    }
}

/** Quanto o dedo pode escorregar num toque no marcador e ainda contar como toque (palco). */
private val MarkerTapSlop = 40.dp

/**
 * Toque e toque longo no marcador (Etapa 4.9). O marcador fica com o gesto inteiro: um toque em que
 * o dedo escorrega um pouco continua sendo toque e nunca vira arrasto da linha do tempo (que buscaria
 * com fade e cortaria a música). Escorregar muito cancela sem fazer nada.
 */
private fun Modifier.markerGestures(key: Any, onTap: () -> Unit, onLongPress: () -> Unit): Modifier =
    pointerInput(key) {
        val slop = MarkerTapSlop.toPx()
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            var moved = false
            val up = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                while (true) {
                    val event = awaitPointerEvent()
                    event.changes.forEach { it.consume() }
                    val change = event.changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull null
                    if ((change.position - down.position).getDistance() > slop) moved = true
                    if (!change.pressed) return@withTimeoutOrNull change
                }
            }
            if (up == null && !moved) {
                onLongPress()
            } else if (up != null && !moved) {
                onTap()
            }
            // Segura o resto do gesto (até soltar) para a linha do tempo não ver um arrasto.
            while (currentEvent.changes.any { it.pressed }) {
                awaitPointerEvent().changes.forEach { it.consume() }
            }
        }
    }

/** Faixas de cor suaves de cada seção até a próxima, atrás da forma de onda, com uma linha no início. */
@Composable
fun SectionBands(sections: List<Section>, totalMs: Long, modifier: Modifier = Modifier) {
    if (totalMs <= 0 || sections.isEmpty()) return
    Canvas(modifier.fillMaxSize()) {
        sections.forEachIndexed { index, section ->
            val start = size.width * (section.startMs.toFloat() / totalMs).coerceIn(0f, 1f)
            val endMs = sections.getOrNull(index + 1)?.startMs ?: totalMs
            val end = size.width * (endMs.toFloat() / totalMs).coerceIn(0f, 1f)
            if (end > start) {
                drawRect(sectionColor(section.kind).copy(alpha = 0.18f), Offset(start, 0f), Size(end - start, size.height))
                drawRect(sectionColor(section.kind).copy(alpha = 0.7f), Offset(start, 0f), Size(1.dp.toPx(), size.height))
            }
        }
    }
}

private val LoopButtonSize = 26.dp

/**
 * Botões de loop (Etapa 4.6), no canto superior direito de cada seção, dentro da forma de onda, como
 * na referência. Verde: em loop; verde apagado: desligado, ainda fazendo a última volta; cinza:
 * desligado; bem apagado: indisponível (seção com menos de 1 s, música não carregada ou crossfade em
 * andamento). Tocar liga; tocar no que está em loop desliga (a volta atual termina).
 */
@Composable
fun SectionLoopOverlay(
    sections: List<Section>,
    totalMs: Long,
    available: Boolean,
    loopSectionId: String?,
    /** Início do trecho que ainda faz a última volta depois de desligado; nulo sem isso. */
    exitingStartMs: Long?,
    onToggle: (sectionId: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        if (totalMs <= 0) return@BoxWithConstraints
        val width = maxWidth
        val colors = MaterialTheme.colorScheme
        sections.forEach { section ->
            val range = sections.loopRange(section.id, totalMs)
            val endMs = sections.filter { it.startMs > section.startMs }.minOfOrNull { it.startMs } ?: totalMs
            val startX = width * (section.startMs.toFloat() / totalMs).coerceIn(0f, 1f)
            val endX = width * (endMs.toFloat() / totalMs).coerceIn(0f, 1f)
            // No fim da seção, sem cobrir o marcador do início dela.
            val x = maxOf(endX - LoopButtonSize - MarkerInset, startX + MarkerInset + MarkerSize + 2.dp)
                .coerceAtMost(width - LoopButtonSize)
            val active = section.id == loopSectionId
            val exiting = !active && exitingStartMs == section.startMs
            val enabled = available && range != null
            val tint = when {
                active -> colors.primary
                exiting -> colors.primary.copy(alpha = 0.5f)
                enabled -> colors.onSurfaceVariant
                else -> colors.onSurfaceVariant.copy(alpha = 0.3f)
            }
            val name = sectionDisplayName(section)
            val description = stringResource(if (active) R.string.loop_section_off else R.string.loop_section_on, name)
            Box(
                Modifier
                    .offset(x = x, y = MarkerInset)
                    .size(LoopButtonSize)
                    .background(
                        if (active) colors.primary.copy(alpha = 0.2f) else Color.Transparent,
                        StageShapes.Small,
                    )
                    .border(1.dp, if (active) tint else Color.Transparent, StageShapes.Small)  // Desligado: só o ícone.
                    .semantics { contentDescription = description }
                    .clickable(enabled = enabled || active) { onToggle(section.id) },
                contentAlignment = Alignment.Center,
            ) {
                Icon(LoopIcon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
            }
        }
    }
}
