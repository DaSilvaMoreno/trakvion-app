package com.matheus.trakvion.ui.library

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.matheus.trakvion.ui.theme.StageShapes
import com.matheus.trakvion.R
import com.matheus.trakvion.ui.theme.BrandWordmark

internal val PanelShape = StageShapes.Panel

/** Largura a partir da qual as telas usam layout amplo (tablets e celulares em paisagem). */
internal val ExpandedLayoutMinWidth = 720.dp

/** Barra superior com a identidade do Trakvion. */
@Composable
fun BrandBar(modifier: Modifier = Modifier) {
    Surface(modifier = modifier, color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.windowInsetsPadding(
                WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
            )
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TrackBarsMark(Modifier.size(30.dp))
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(
                        text = stringResource(R.string.app_name).uppercase(),
                        style = BrandWordmark,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    Text(
                        text = stringResource(R.string.app_tagline).uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

/** Símbolo da marca: barras verticais que representam faixas paralelas. */
@Composable
fun TrackBarsMark(modifier: Modifier = Modifier) {
    val cyan = MaterialTheme.colorScheme.primary
    val blue = MaterialTheme.colorScheme.secondary
    Canvas(modifier) {
        val heights = floatArrayOf(0.45f, 1f, 0.72f, 0.28f)
        val slot = size.width / heights.size
        val stroke = slot * 0.55f
        heights.forEachIndexed { index, fraction ->
            val x = slot * (index + 0.5f)
            val half = (size.height - stroke) * fraction / 2f
            drawLine(
                color = if (index == 1 || index == 2) cyan else blue,
                start = Offset(x, center.y - half),
                end = Offset(x, center.y + half),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
        }
    }
}

/** Botão principal grande, adequado para toque durante apresentações. */
@Composable
fun ImportAudioButton(
    label: String,
    onClick: () -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = 64.dp),
        shape = StageShapes.Control,
        contentPadding = PaddingValues(horizontal = 28.dp, vertical = 12.dp),
    ) {
        Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(26.dp))
        Spacer(Modifier.width(12.dp))
        Text(label, style = MaterialTheme.typography.labelLarge)
    }
}

/** Estado vazio da biblioteca, com instrução para adicionar a primeira música. */
@Composable
fun EmptyLibrary(modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = StageShapes.Panel,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 300.dp)
                .padding(horizontal = 28.dp, vertical = 36.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            EmptyTracksIllustration(
                Modifier
                    .widthIn(max = 320.dp)
                    .fillMaxWidth()
                    .height(92.dp)
            )
            Spacer(Modifier.height(28.dp))
            Text(
                text = stringResource(R.string.empty_library_title),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.empty_library_body),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = 420.dp),
            )
            Spacer(Modifier.height(20.dp))
            Text(
                text = stringResource(R.string.supported_formats),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** Ilustração de trilhas vazias: pistas sem conteúdo e um cursor de posição parado. */
@Composable
internal fun EmptyTracksIllustration(modifier: Modifier = Modifier) {
    val laneColor = MaterialTheme.colorScheme.surfaceContainerHigh
    val accent = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.secondary
    Canvas(modifier) {
        val lanes = 4
        val gap = 8.dp.toPx()
        val laneHeight = (size.height - gap * (lanes - 1)) / lanes
        val tagWidth = 6.dp.toPx()
        repeat(lanes) { index ->
            val top = index * (laneHeight + gap)
            drawRoundRect(
                color = laneColor,
                topLeft = Offset(0f, top),
                size = Size(size.width, laneHeight),
                cornerRadius = CornerRadius(laneHeight / 3f),
            )
            drawRoundRect(
                color = (if (index % 2 == 0) accent else secondary).copy(alpha = 0.9f - index * 0.15f),
                topLeft = Offset(0f, top),
                size = Size(tagWidth, laneHeight),
                cornerRadius = CornerRadius(tagWidth / 2f),
            )
        }
        val playheadX = size.width * 0.2f
        drawLine(
            color = accent,
            start = Offset(playheadX, 0f),
            end = Offset(playheadX, size.height),
            strokeWidth = 2.dp.toPx(),
            cap = StrokeCap.Round,
        )
    }
}

/** Em pt-BR o Android usa a forma "one" também para zero; por isso o zero tem texto próprio. */
@Composable
internal fun trackCountText(count: Int): String =
    if (count == 0) stringResource(R.string.track_count_zero)
    else pluralStringResource(R.plurals.track_count, count, count)

@Composable
internal fun InfoTag(text: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = StageShapes.Small,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
        )
    }
}

/** Cartão de erro com título, mensagem e botão para fechar. */
@Composable
internal fun ErrorCard(
    title: String,
    message: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = PanelShape,
        color = MaterialTheme.colorScheme.errorContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
    ) {
        Row(Modifier.padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 20.dp)) {
            Icon(
                Icons.Filled.Warning,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .padding(top = 12.dp)
                    .size(22.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column(
                Modifier
                    .weight(1f)
                    .padding(top = 12.dp)
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
            IconButton(onClick = onDismiss) {
                Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.action_dismiss))
            }
        }
    }
}
