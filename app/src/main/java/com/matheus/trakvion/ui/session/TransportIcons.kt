package com.matheus.trakvion.ui.session

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

// Pausa e parada não fazem parte do pacote de ícones "core"; são desenhados aqui para evitar
// a dependência do pacote "extended", muito grande para apenas dois ícones.

internal val PauseIcon: ImageVector = ImageVector.Builder(
    name = "TrakvionPause",
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f,
).apply {
    path(fill = SolidColor(Color.Black)) {
        moveTo(6f, 5f); lineTo(10f, 5f); lineTo(10f, 19f); lineTo(6f, 19f); close()
        moveTo(14f, 5f); lineTo(18f, 5f); lineTo(18f, 19f); lineTo(14f, 19f); close()
    }
}.build()

internal val StopIcon: ImageVector = ImageVector.Builder(
    name = "TrakvionStop",
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f,
).apply {
    path(fill = SolidColor(Color.Black)) {
        moveTo(6f, 6f); lineTo(18f, 6f); lineTo(18f, 18f); lineTo(6f, 18f); close()
    }
}.build()

/** Barra + triângulo para a esquerda: parar e voltar ao início. */
internal val ReturnToStartIcon: ImageVector = ImageVector.Builder(
    name = "TrakvionReturnToStart",
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f,
).apply {
    path(fill = SolidColor(Color.Black)) {
        moveTo(6f, 6f); lineTo(8f, 6f); lineTo(8f, 18f); lineTo(6f, 18f); close()
        moveTo(18f, 6f); lineTo(18f, 18f); lineTo(9.5f, 12f); close()
    }
}.build()

/** Rampa descendente: fade de performance. */
internal val FadeRampIcon: ImageVector = ImageVector.Builder(
    name = "TrakvionFadeRamp",
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f,
).apply {
    path(fill = SolidColor(Color.Black)) {
        moveTo(3f, 5f); lineTo(5f, 5f); lineTo(21f, 18f); lineTo(21f, 19f); lineTo(3f, 19f); close()
    }
}.build()

/** Três linhas e uma nota: setlist completa. */
internal val SetlistIcon: ImageVector = ImageVector.Builder(
    name = "TrakvionSetlist",
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f,
).apply {
    path(fill = SolidColor(Color.Black)) {
        moveTo(3f, 5f); lineTo(15f, 5f); lineTo(15f, 7f); lineTo(3f, 7f); close()
        moveTo(3f, 10f); lineTo(15f, 10f); lineTo(15f, 12f); lineTo(3f, 12f); close()
        moveTo(3f, 15f); lineTo(11f, 15f); lineTo(11f, 17f); lineTo(3f, 17f); close()
        // Nota: haste e cabeça.
        moveTo(18f, 5f); lineTo(20f, 5f); lineTo(20f, 16f); lineTo(18f, 16f); close()
        moveTo(20f, 5f); lineTo(23f, 6.5f); lineTo(23f, 8.5f); lineTo(20f, 7f); close()
        moveTo(14.5f, 17f)
        arcToRelative(2.5f, 2f, 0f, true, false, 5f, 0f)
        arcToRelative(2.5f, 2f, 0f, true, false, -5f, 0f)
        close()
    }
}.build()

/** Anel arredondado com uma seta: loop de seção (Etapa 4.6). */
internal val LoopIcon: ImageVector = ImageVector.Builder(
    name = "TrakvionLoop",
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f,
).apply {
    path(fill = SolidColor(Color.Black), pathFillType = PathFillType.EvenOdd) {
        // Anel (o trecho que se repete): contorno externo e furo interno.
        moveTo(7f, 6f); lineTo(17f, 6f)
        arcTo(4f, 4f, 0f, false, true, 21f, 10f); lineTo(21f, 14f)
        arcTo(4f, 4f, 0f, false, true, 17f, 18f); lineTo(7f, 18f)
        arcTo(4f, 4f, 0f, false, true, 3f, 14f); lineTo(3f, 10f)
        arcTo(4f, 4f, 0f, false, true, 7f, 6f); close()
        moveTo(7f, 8f); lineTo(17f, 8f)
        arcTo(2f, 2f, 0f, false, true, 19f, 10f); lineTo(19f, 14f)
        arcTo(2f, 2f, 0f, false, true, 17f, 16f); lineTo(7f, 16f)
        arcTo(2f, 2f, 0f, false, true, 5f, 14f); lineTo(5f, 10f)
        arcTo(2f, 2f, 0f, false, true, 7f, 8f); close()
    }
    path(fill = SolidColor(Color.Black)) {
        // Seta no topo: o sentido da volta.
        moveTo(11f, 3f); lineTo(15f, 7f); lineTo(11f, 11f); close()
    }
}.build()

/**
 * Crossfade (Etapa 4.10, ícone de transição do card): o gráfico clássico de crossfade, uma rampa
 * descendo e outra subindo sobre uma linha de base (a base o diferencia de um "fechar").
 */
internal val CrossfadeIcon: ImageVector = ImageVector.Builder(
    name = "TrakvionCrossfade",
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f,
).apply {
    path(fill = SolidColor(Color.Black)) {
        // Sai: do alto à esquerda até a base à direita.
        moveTo(2f, 4f); lineTo(4.5f, 4f); lineTo(22f, 17f); lineTo(19.5f, 17f); close()
    }
    path(fill = SolidColor(Color.Black)) {
        // Entra: da base à esquerda até o alto à direita.
        moveTo(2f, 17f); lineTo(19.5f, 4f); lineTo(22f, 4f); lineTo(4.5f, 17f); close()
    }
    path(fill = SolidColor(Color.Black)) {
        // Linha de base.
        moveTo(2f, 18.5f); lineTo(22f, 18.5f); lineTo(22f, 20.5f); lineTo(2f, 20.5f); close()
    }
}.build()
