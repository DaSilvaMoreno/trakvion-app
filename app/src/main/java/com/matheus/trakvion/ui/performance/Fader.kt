package com.matheus.trakvion.ui.performance

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.matheus.trakvion.session.FaderCurve
import com.matheus.trakvion.ui.theme.StageColors
import kotlin.math.roundToInt

/**
 * Fader vertical de mesa. O arrasto é relativo (tocar não faz o fader saltar para o dedo, o que
 * evita mudanças bruscas ao vivo); [onPreview] acompanha o movimento e [onCommit] vem ao soltar.
 * Dois toques voltam para 0 dB. [position] é a posição salva (0 a 1).
 */
@Composable
fun VerticalFader(
    position: Float,
    accent: Color,
    description: String,
    onPreview: (Float) -> Unit,
    onCommit: (Float) -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    var dragging by remember { mutableStateOf<Float?>(null) }
    val shown = dragging ?: position
    val currentPosition by rememberUpdatedState(position)
    val preview by rememberUpdatedState(onPreview)
    val commit by rememberUpdatedState(onCommit)
    val reset by rememberUpdatedState(onReset)
    val track = MaterialTheme.colorScheme.outlineVariant
    val thumb = StageColors.FaderThumb
    val tick = MaterialTheme.colorScheme.outline

    Canvas(
        modifier
            .width(56.dp)
            .fillMaxHeight()
            .semantics { contentDescription = description }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectVerticalDragGestures(
                    onDragStart = { dragging = currentPosition },
                    onDragEnd = { dragging?.let(commit); dragging = null },
                    onDragCancel = { dragging?.let(commit); dragging = null },
                ) { change, dragAmount ->
                    change.consume()
                    val usable = (size.height - ThumbHeightPx).coerceAtLeast(1f)
                    val next = ((dragging ?: currentPosition) - dragAmount / usable).coerceIn(0f, 1f)
                    dragging = next
                    preview(next)
                }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures(onDoubleTap = { reset() })
            },
    ) {
        // Visual de mesa (Etapa 4.1, referência): trilho fino sem preenchimento, botão cinza com uma
        // linha na cor de destaque no meio e marca de 0 dB.
        val thumbHeight = ThumbHeightPx
        val usable = size.height - thumbHeight
        val centerX = size.width / 2f
        val railWidth = 3.dp.toPx()
        val thumbY = (1f - shown) * usable
        drawRoundRect(track, Offset(centerX - railWidth / 2, thumbHeight / 2), Size(railWidth, usable), CornerRadius(railWidth / 2))
        // Escala de mesa dos dois lados do trilho (Etapa 4.7, referência): marcas a cada 10% do curso.
        val scale = track.copy(alpha = 0.8f)
        val gap = 6.dp.toPx()
        val tickLength = 7.dp.toPx()
        for (step in 0..ScaleSteps) {
            val y = (step.toFloat() / ScaleSteps) * usable + thumbHeight / 2
            drawLine(scale, Offset(centerX - gap - tickLength, y), Offset(centerX - gap, y), strokeWidth = 1.dp.toPx())
            drawLine(scale, Offset(centerX + gap, y), Offset(centerX + gap + tickLength, y), strokeWidth = 1.dp.toPx())
        }
        val unityY = (1f - FaderCurve.UNITY) * usable + thumbHeight / 2
        drawLine(tick, Offset(centerX - 12.dp.toPx(), unityY), Offset(centerX + 12.dp.toPx(), unityY), strokeWidth = 1.5.dp.toPx())
        val thumbWidth = size.width - 12.dp.toPx()
        drawRoundRect(
            if (enabled) thumb else thumb.copy(alpha = 0.4f),
            Offset(centerX - thumbWidth / 2, thumbY),
            Size(thumbWidth, thumbHeight),
            CornerRadius(3.dp.toPx()),
        )
        drawLine(
            if (enabled) accent else accent.copy(alpha = 0.3f),
            Offset(centerX - thumbWidth / 2 + 4.dp.toPx(), thumbY + thumbHeight / 2),
            Offset(centerX + thumbWidth / 2 - 4.dp.toPx(), thumbY + thumbHeight / 2),
            strokeWidth = 2.dp.toPx(),
        )
    }
}

/**
 * Controle horizontal de panorama estéreo (L/R).
 */
@Composable
fun HorizontalPanSlider(
    pan: Float,
    accent: Color,
    description: String,
    onPreview: (Float) -> Unit,
    onCommit: (Float) -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    var dragging by remember { mutableStateOf<Float?>(null) }
    val shown = dragging ?: pan
    val currentPan by rememberUpdatedState(pan)
    val preview by rememberUpdatedState(onPreview)
    val commit by rememberUpdatedState(onCommit)
    val reset by rememberUpdatedState(onReset)
    val trackColor = MaterialTheme.colorScheme.outlineVariant
    val thumbColor = StageColors.FaderThumb
    val centerTickColor = MaterialTheme.colorScheme.outline

    Canvas(
        modifier
            .fillMaxWidth()
            .height(26.dp)
            .semantics { contentDescription = description }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectHorizontalDragGestures(
                    onDragStart = { dragging = currentPan },
                    onDragEnd = { dragging?.let(commit); dragging = null },
                    onDragCancel = { dragging?.let(commit); dragging = null },
                ) { change, dragAmount ->
                    change.consume()
                    val usable = (size.width - 20f).coerceAtLeast(1f)
                    val next = ((dragging ?: currentPan) + (dragAmount / usable) * 2f).coerceIn(-1f, 1f)
                    dragging = next
                    preview(next)
                }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures(onDoubleTap = { reset() })
            },
    ) {
        val thumbWidth = 18f
        val usable = size.width - thumbWidth
        val centerY = size.height / 2f
        val railHeight = 3.dp.toPx()
        val thumbX = ((shown + 1f) / 2f) * usable

        // Rail
        drawRoundRect(trackColor, Offset(thumbWidth / 2, centerY - railHeight / 2), Size(usable, railHeight), CornerRadius(railHeight / 2))

        // Center tick (C)
        val centerX = size.width / 2f
        drawLine(centerTickColor, Offset(centerX, centerY - 6.dp.toPx()), Offset(centerX, centerY + 6.dp.toPx()), strokeWidth = 1.5.dp.toPx())

        // Thumb
        val thumbHeight = size.height - 4.dp.toPx()
        drawRoundRect(
            if (enabled) thumbColor else thumbColor.copy(alpha = 0.4f),
            Offset(thumbX, centerY - thumbHeight / 2),
            Size(thumbWidth, thumbHeight),
            CornerRadius(3.dp.toPx()),
        )
        drawLine(
            if (enabled) accent else accent.copy(alpha = 0.3f),
            Offset(thumbX + thumbWidth / 2, centerY - thumbHeight / 2 + 3.dp.toPx()),
            Offset(thumbX + thumbWidth / 2, centerY + thumbHeight / 2 - 3.dp.toPx()),
            strokeWidth = 2.dp.toPx(),
        )
    }
}

internal const val ThumbHeightPx = 42f
/** Divisões da escala desenhada ao lado do trilho. */
private const val ScaleSteps = 10

/** "0,0 dB", "−12,5 dB", "+6,0 dB" ou "−∞" (desligado). */
fun faderLabel(position: Float): String {
    val db = FaderCurve.toDb(position) ?: return "−∞"
    val rounded = Math.round(db * 10f) / 10f
    val text = "%.1f".format(java.util.Locale.ROOT, kotlin.math.abs(rounded)).replace('.', ',')
    return when {
        rounded > 0f -> "+$text dB"
        rounded < 0f -> "−$text dB"
        else -> "0,0 dB"
    }
}

/** Exibe "L 100%", "L 50%", "C", "R 50%" ou "R 100%". */
fun panLabel(pan: Float): String {
    val p = pan.coerceIn(-1f, 1f)
    val percentage = (kotlin.math.abs(p) * 100f).roundToInt()
    return when {
        p <= -0.01f -> "L $percentage%"
        p >= 0.01f -> "R $percentage%"
        else -> "C"
    }
}
