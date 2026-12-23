package com.matheus.trakvion.ui.performance

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.log10

/** Faixa mostrada pelo medidor: de −60 dBFS (vazio) a 0 dBFS (cheio). */
private const val MeterFloorDb = -60f
/** Acima de −12 dBFS o medidor fica amarelo; acima de −3 dBFS, vermelho. */
private const val MeterYellowDb = -12f
private const val MeterRedDb = -3f
/** Pico a partir do qual o aviso vermelho do topo acende (≈ −0,2 dBFS). */
private const val ClipPeak = 0.977f
private const val ClipHoldMs = 1500L
/** Descida do medidor do cheio ao vazio (a subida é imediata). */
private const val ReleaseMs = 900

private val MeterGreen = Color(0xFF55DDA0)
private val MeterYellow = Color(0xFFE8C12E)
private val MeterRed = Color(0xFFE0544C)

/** Posição (0 a 1) de um pico linear na escala do medidor. */
internal fun meterFraction(peak: Float): Float {
    if (peak <= 0f) return 0f
    val db = 20f * log10(peak)
    return ((db - MeterFloorDb) / -MeterFloorDb).coerceIn(0f, 1f)
}

private fun dbFraction(db: Float) = (db - MeterFloorDb) / -MeterFloorDb

/**
 * Medidor de sinal vertical (Etapa 4.8), ao lado do fader: verde, amarelo a partir de −12 dBFS e
 * vermelho a partir de −3 dBFS, com aviso no topo quando o sinal chega a 0 dBFS. [peak] é o pico
 * linear mais recente lido do motor; sobe na hora e desce devagar. O trilho fica na mesma altura do
 * trilho do fader.
 */
@Composable
fun SignalMeter(peak: Float, description: String, modifier: Modifier = Modifier) {
    val level = remember { Animatable(0f) }
    val target = meterFraction(peak)
    LaunchedEffect(target) {
        if (target >= level.value) {
            level.snapTo(target)
        } else {
            // Descida com velocidade constante, como num medidor de mesa.
            val duration = ((level.value - target) * ReleaseMs).toInt().coerceAtLeast(1)
            level.animateTo(target, tween(duration, easing = LinearEasing))
        }
    }
    var clipping by remember { mutableStateOf(false) }
    val clipped = peak >= ClipPeak
    LaunchedEffect(clipped) {
        if (clipped) {
            clipping = true
            delay(ClipHoldMs)
            clipping = false
        }
    }
    val rail = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
    Canvas(modifier.width(8.dp).fillMaxHeight().semantics { contentDescription = description }) {
        val top = ThumbHeightPx / 2f
        val height = (size.height - ThumbHeightPx).coerceAtLeast(1f)
        val radius = CornerRadius(2.dp.toPx())
        val clipSize = 6.dp.toPx()
        // Aviso de pico, acima do trilho.
        drawRoundRect(
            if (clipping) MeterRed else rail,
            Offset(0f, (top - clipSize - 3.dp.toPx()).coerceAtLeast(0f)),
            Size(size.width, clipSize),
            radius,
        )
        drawRoundRect(rail, Offset(0f, top), Size(size.width, height), radius)
        if (level.value <= 0f) return@Canvas
        val filledTop = top + height * (1f - level.value)
        val yellowY = top + height * (1f - dbFraction(MeterYellowDb))
        val redY = top + height * (1f - dbFraction(MeterRedDb))
        clipRect(top = filledTop) {
            drawRoundRect(MeterGreen, Offset(0f, yellowY), Size(size.width, top + height - yellowY), radius)
            drawRect(MeterYellow, Offset(0f, redY), Size(size.width, yellowY - redY))
            drawRect(MeterRed, Offset(0f, top), Size(size.width, redY - top))
        }
    }
}
