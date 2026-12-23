package com.matheus.trakvion.ui

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Regra única de tamanho do app (Etapa 4.18; o app é só paisagem). Abaixo de 700 dp de altura a
 * setlist vira uma fileira fina de nomes; a partir de 840 dp de largura a barra mostra EDITAR e a
 * setlist e o editor usa duas colunas. O celular não tem layout próprio: ver [PhoneScale].
 */
@Immutable
data class LayoutSize(val width: Dp, val height: Dp) {
    /** Abaixo de 700 dp (tablet de 600 dp deitado): setlist só com os nomes, numa fileira fina. */
    val slimSetlist: Boolean get() = height < 700.dp
    /** Largura de tablet: a barra mostra EDITAR e a setlist; o editor usa duas colunas. */
    val wide: Boolean get() = width >= 840.dp

    /** Altura da forma de onda da tela principal. */
    val waveformHeight: Dp = when {
        height < 700.dp -> 88.dp
        height < 900.dp -> 120.dp
        else -> 140.dp
    }

    /** Cards da setlist: largura e altura da capa. */
    val setlistCardWidth: Dp = if (height < 700.dp) 150.dp else 184.dp
    val setlistTileHeight: Dp = if (height < 700.dp) 56.dp else 72.dp

    companion object {
        /** Tablet de referência (1280 × 800 dp deitado), para prévias. */
        val Default = LayoutSize(1280.dp, 800.dp)
    }
}

val LocalLayoutSize = staticCompositionLocalOf { LayoutSize.Default }
