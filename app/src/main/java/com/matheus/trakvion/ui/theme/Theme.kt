package com.matheus.trakvion.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val TrakvionColors = darkColorScheme(
    primary = SignalGreen,
    onPrimary = OnSignalGreen,
    primaryContainer = SignalGreenDim,
    onPrimaryContainer = SignalGreen,
    secondary = NeutralLight,
    onSecondary = Black,
    secondaryContainer = NeutralDim,
    onSecondaryContainer = TextPrimary,
    tertiary = SignalGreen,
    onTertiary = OnSignalGreen,
    tertiaryContainer = SignalGreenDim,
    onTertiaryContainer = SignalGreen,
    background = Black,
    onBackground = TextPrimary,
    surface = Black,
    onSurface = TextPrimary,
    surfaceVariant = Panel,
    onSurfaceVariant = TextSecondary,
    // Sem tinta de elevação: diálogos e folhas ficam cinza, nunca esverdeados.
    surfaceTint = Panel,
    surfaceContainerLowest = Black,
    surfaceContainerLow = PanelLow,
    surfaceContainer = Panel,
    surfaceContainerHigh = PanelHigh,
    surfaceContainerHighest = PanelHighest,
    outline = DividerStrong,
    outlineVariant = Divider,
    error = AlertRed,
    onError = Black,
    errorContainer = AlertRedContainer,
    onErrorContainer = OnAlertRedContainer,
)

/** Cantos pequenos, de equipamento: diálogos, folhas e cartões do Material seguem esta escala. */
private val TrakvionShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(6.dp),
    medium = RoundedCornerShape(8.dp),
    large = RoundedCornerShape(10.dp),
    extraLarge = RoundedCornerShape(12.dp),
)

/**
 * Tema do Trakvion: preto de palco, sempre escuro e sem cores dinâmicas, para a identidade ser a
 * mesma em todos os aparelhos. Cores funcionais (seções, mudo, solo, cards) ficam em [StageColors]
 * e formas dos painéis em [StageShapes].
 */
@Composable
fun TrakvionTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = TrakvionColors,
        typography = TrakvionTypography,
        shapes = TrakvionShapes,
        content = content,
    )
}
