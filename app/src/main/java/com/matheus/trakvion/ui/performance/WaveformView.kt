package com.matheus.trakvion.ui.performance

import com.matheus.trakvion.ui.LocalLayoutSize

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.matheus.trakvion.R
import com.matheus.trakvion.waveform.SongWaveform
import com.matheus.trakvion.waveform.WaveformMath
import kotlin.math.roundToInt

/** Largura de cada coluna (linha + espaço): linhas bem finas e juntas, para mais precisão. */
private val ColumnWidth = 2.dp
/** Fração da coluna ocupada pela linha (o resto é o espaço entre elas). */
private const val BarFraction = 0.5f

/** Degradê da esquerda para a direita: vermelho, laranja, amarelo, verde no meio e volta. */
private val WaveColors = listOf(
    Color(0xFFE5402F),
    Color(0xFFF07A2A),
    Color(0xFFE9C72E),
    Color(0xFF55DD3C),
    Color(0xFFE9C72E),
    Color(0xFFF07A2A),
    Color(0xFFE5402F),
)
/** O que ainda vai tocar fica com as mesmas cores, mais apagado. */
private const val UpcomingAlpha = 0.38f

/**
 * Forma de onda da música atual. A parte já tocada fica clara e a que falta, cinza; o cursor e a
 * busca por arrasto ficam no painel da linha do tempo. [totalMs] é a duração representada pela
 * largura toda; [playedMs] a posição (nula antes de a música ser carregada).
 */
@Composable
fun WaveformView(waveform: SongWaveform, totalMs: Long, playedMs: Long?, modifier: Modifier = Modifier) {
    Box(modifier.then(Modifier.fillMaxWidth().height(LocalLayoutSize.current.waveformHeight)), contentAlignment = Alignment.Center) {
        when (waveform) {
            is SongWaveform.Ready -> WaveformCanvas(waveform, totalMs, playedMs)
            is SongWaveform.Preparing -> WaveformNote(
                if (waveform.waitingForStop) {
                    stringResource(R.string.waveform_waiting, (waveform.progress * 100).roundToInt())
                } else {
                    stringResource(R.string.waveform_generating, (waveform.progress * 100).roundToInt())
                }
            )
            SongWaveform.Unavailable -> WaveformNote(stringResource(R.string.waveform_unavailable))
            SongWaveform.None -> Unit
        }
    }
}

@Composable
private fun WaveformNote(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun WaveformCanvas(waveform: SongWaveform.Ready, totalMs: Long, playedMs: Long?) {
    // Degradê pela largura da música (referência): tocado cheio, o que falta mais apagado.
    // As colunas (e o caminho) dependem só dos picos e do tamanho; a posição só muda o recorte.
    val cache = remember(waveform) { WaveformPathCache() }
    Canvas(Modifier.fillMaxSize().padding(vertical = 4.dp)) {
        val total = maxOf(totalMs, waveform.durationMs, 1L)
        val waveWidth = size.width * waveform.durationMs / total
        val path = cache.path(waveform.peaks, waveWidth, size.height, ColumnWidth.toPx())
        val brush = Brush.horizontalGradient(WaveColors, startX = 0f, endX = maxOf(waveWidth, 1f))
        val playedX = playedMs?.let { (size.width * it / total).coerceIn(0f, size.width) } ?: 0f
        clipRect(left = 0f, right = playedX) { drawPath(path, brush) }
        clipRect(left = playedX, right = size.width) { drawPath(path, brush, alpha = UpcomingAlpha) }
    }
}

/** Caminho com uma barra espelhada por coluna, refeito só quando o tamanho muda. */
private class WaveformPathCache {
    private var key: Triple<Float, Float, Float>? = null
    private var path = Path()

    fun path(peaks: ByteArray, width: Float, height: Float, column: Float): Path {
        val newKey = Triple(width, height, column)
        if (newKey == key) return path
        key = newKey
        path = Path()
        val count = (width / column).toInt()
        val levels = WaveformMath.displayLevels(peaks, count)
        val bar = column * BarFraction
        val middle = height / 2f
        levels.forEachIndexed { i, level ->
            // Linhas retas; o silêncio ainda aparece como um ponto no meio.
            val half = maxOf(bar / 2f, level * middle)
            val x = i * column
            path.addRect(Rect(x, middle - half, x + bar, middle + half))
        }
        return path
    }
}
