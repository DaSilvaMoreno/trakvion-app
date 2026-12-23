package com.matheus.trakvion.ui.performance

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.matheus.trakvion.session.SongTrim
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** Linha e alças do trecho (vermelho, como na referência). */
private val TrimRed = Color(0xFFFF4D4D)
/** Raio das bolinhas de começo e fim e das alças de fade. */
private val HandleRadius = 8.dp
private val FadeHandleRadius = 6.dp
/** Distância do dedo até a alça que ainda conta como toque nela. */
private val HandleTouch = 28.dp

/** O que o dedo está arrastando no modo de edição do trecho. */
enum class TrimHandle { Start, End, FadeIn, FadeOut }

/**
 * Novo trecho ao arrastar [handle] até [ms] numa música de [scaleMs] (Etapa 4.13). As bolinhas
 * mudam começo e fim (os fades mantêm o tamanho enquanto couberem); as alças de fade mudam o tamanho
 * do fade, do começo (fade in) ou até o fim (fade out). O resultado já vem nos limites.
 */
internal fun dragTrim(trim: SongTrim, handle: TrimHandle, ms: Long, scaleMs: Long): SongTrim {
    if (scaleMs <= 0) return trim
    val at = ms.coerceIn(0, scaleMs)
    val end = trim.endIn(scaleMs)
    val moved = when (handle) {
        TrimHandle.Start -> trim.copy(startMs = at.coerceAtMost(end - SongTrim.MIN_LENGTH_MS))
        TrimHandle.End -> trim.copy(endMs = at.coerceAtLeast(trim.startMs + SongTrim.MIN_LENGTH_MS))
        TrimHandle.FadeIn -> trim.copy(fadeInMs = (at - trim.startMs).coerceIn(0, end - trim.startMs - trim.fadeOutMs))
        TrimHandle.FadeOut -> trim.copy(fadeOutMs = (end - at).coerceIn(0, end - trim.startMs - trim.fadeInMs))
    }
    return moved.normalized(scaleMs)
}

/** Ganho do desenho no ponto [ms] (mesmas curvas do motor: entra sen, sai cos). */
internal fun trimCurveGain(trim: SongTrim, scaleMs: Long, ms: Double): Double {
    val end = trim.endIn(scaleMs)
    var gain = 1.0
    if (trim.fadeInMs > 0 && ms < trim.startMs + trim.fadeInMs) {
        gain *= sin(((ms - trim.startMs) / trim.fadeInMs).coerceIn(0.0, 1.0) * PI / 2)
    }
    if (trim.fadeOutMs > 0 && ms > end - trim.fadeOutMs) {
        gain *= sin(((end - ms) / trim.fadeOutMs).coerceIn(0.0, 1.0) * PI / 2)
    }
    return gain
}

/**
 * Trecho tocado sobre a onda (Etapa 4.13), na largura com zoom: fora do trecho fica escurecido e os
 * fades aparecem como a curva vermelha. Em [editing], as bolinhas de começo e fim (embaixo) e as
 * alças dos fades (em cima) podem ser arrastadas; [onDragging] mostra o trecho durante o arraste e
 * [onCommit] grava ao soltar. Um toque fora das alças segue para a onda (busca e pinça).
 */
@Composable
fun TrimOverlay(
    trim: SongTrim,
    scaleMs: Long,
    editing: Boolean,
    onDragging: (TrimHandle?, SongTrim?) -> Unit,
    onCommit: (SongTrim) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (scaleMs <= 0 || (!editing && trim.isDefault)) return
    var draft by remember(trim) { mutableStateOf(trim) }
    val current by rememberUpdatedState(draft)
    val commit by rememberUpdatedState(onCommit)
    val dragging by rememberUpdatedState(onDragging)
    val shown = draft
    val handleColor = MaterialTheme.colorScheme.onSurface

    Box(
        modifier
            .fillMaxSize()
            .then(
                if (!editing) Modifier
                else Modifier.pointerInput(scaleMs, trim) {
                    val touch = HandleTouch.toPx()
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val w = size.width.toFloat()
                        fun xOf(ms: Long) = w * ms / scaleMs
                        val t = current
                        val end = t.endIn(scaleMs)
                        val top = down.position.y < size.height / 2f
                        // Em cima, as alças dos fades; embaixo, as bolinhas. A mais perto do dedo.
                        val candidates = if (top) {
                            listOf(TrimHandle.FadeIn to xOf(t.startMs + t.fadeInMs), TrimHandle.FadeOut to xOf(end - t.fadeOutMs))
                        } else {
                            listOf(TrimHandle.Start to xOf(t.startMs), TrimHandle.End to xOf(end))
                        }
                        val hit = candidates.minByOrNull { abs(it.second - down.position.x) }
                            ?.takeIf { abs(it.second - down.position.x) <= touch }?.first
                            ?: return@awaitEachGesture  // Fora das alças: a onda cuida do toque.
                        down.consume()
                        dragging(hit, t)
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            change.consume()
                            val ms = (scaleMs * (change.position.x / w).coerceIn(0f, 1f)).toLong()
                            draft = dragTrim(t, hit, ms, scaleMs)
                            dragging(hit, draft)
                        }
                        dragging(null, null)
                        if (current != trim) commit(current)
                    }
                },
            ),
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            fun xOf(ms: Long) = w * ms / scaleMs
            val end = shown.endIn(scaleMs)
            val xStart = xOf(shown.startMs)
            val xEnd = xOf(end)
            // Fora do trecho: escurecido (não toca).
            val shade = Color.Black.copy(alpha = 0.55f)
            if (xStart > 0f) drawRect(shade, Offset.Zero, Size(xStart, h))
            if (xEnd < w) drawRect(shade, Offset(xEnd, 0f), Size(w - xEnd, h))
            // Curvas dos fades, com a parte cortada levemente tingida.
            if (shown.fadeInMs > 0) drawFade(shown, scaleMs, shown.startMs, shown.startMs + shown.fadeInMs, w, h)
            if (shown.fadeOutMs > 0) drawFade(shown, scaleMs, end - shown.fadeOutMs, end, w, h)
            if (editing) {
                val line = TrimRed.copy(alpha = 0.8f)
                drawLine(line, Offset(xStart, 0f), Offset(xStart, h), strokeWidth = 2.dp.toPx())
                drawLine(line, Offset(xEnd, 0f), Offset(xEnd, h), strokeWidth = 2.dp.toPx())
                val r = HandleRadius.toPx()
                val y = h - r - 3.dp.toPx()
                for (x in listOf(xStart, xEnd)) {
                    val cx = x.coerceIn(r, w - r)
                    drawCircle(handleColor, r, Offset(cx, y))
                    drawCircle(TrimRed, r, Offset(cx, y), style = Stroke(2.5.dp.toPx()))
                }
                val fr = FadeHandleRadius.toPx()
                for (x in listOf(xOf(shown.startMs + shown.fadeInMs), xOf(end - shown.fadeOutMs))) {
                    val cx = x.coerceIn(fr, w - fr)
                    drawCircle(TrimRed, fr, Offset(cx, fr + 2.dp.toPx()))
                }
            }
        }
    }
}

/** Curva de um fade entre [fromMs] e [toMs]: vai do topo (volume cheio) à base (zero). */
private fun DrawScope.drawFade(trim: SongTrim, scaleMs: Long, fromMs: Long, toMs: Long, w: Float, h: Float) {
    val steps = 40
    val curve = Path()
    val tint = Path()
    tint.moveTo(w * fromMs / scaleMs, 0f)
    for (i in 0..steps) {
        val ms = fromMs + (toMs - fromMs) * i / steps.toDouble()
        val x = (w * ms / scaleMs).toFloat()
        val y = (h * (1.0 - trimCurveGain(trim, scaleMs, ms))).toFloat()
        if (i == 0) curve.moveTo(x, y) else curve.lineTo(x, y)
        tint.lineTo(x, y)
    }
    tint.lineTo(w * toMs / scaleMs, 0f)
    tint.close()
    drawPath(tint, TrimRed.copy(alpha = 0.18f))
    drawPath(curve, TrimRed, style = Stroke(2.dp.toPx()))
}
