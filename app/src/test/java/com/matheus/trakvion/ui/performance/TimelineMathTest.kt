package com.matheus.trakvion.ui.performance

import org.junit.Assert.assertEquals
import org.junit.Test

class TimelineMathTest {

    @Test
    fun `posicao da busca pelo ponto arrastado na waveform`() {
        assertEquals(0L, timelinePositionMs(0f, 1000f, 300_000))
        assertEquals(150_000L, timelinePositionMs(500f, 1000f, 300_000))
        assertEquals(300_000L, timelinePositionMs(1000f, 1000f, 300_000))
        // Fora da área (dedo além das bordas): limitado ao início e ao fim.
        assertEquals(0L, timelinePositionMs(-40f, 1000f, 300_000))
        assertEquals(300_000L, timelinePositionMs(1200f, 1000f, 300_000))
        // Sem largura ou sem duração: início.
        assertEquals(0L, timelinePositionMs(10f, 0f, 300_000))
        assertEquals(0L, timelinePositionMs(10f, 1000f, 0))
    }

    @Test
    fun `regua com no maximo 8 marcas`() {
        assertEquals(60_000L, rulerStepMs(300_000))
        assertEquals("5:00", formatRulerLabel(300_000))
    }

    // ---- Linhas de compasso (Etapa 4.5) ----

    @Test
    fun `compasso so existe com BPM e compasso digitados`() {
        assertEquals(2_000.0, barDurationMs(120, "4/4")!!, 1e-9)
        assertEquals(2_400.0, barDurationMs(75, "3/4")!!, 1e-9)
        assertEquals(1_000.0, barDurationMs(120, "6/8")!!, 1e-9)  // Composto: o BPM é da semínima pontuada.
        assertEquals(3_500.0, barDurationMs(120, "7/8")!!, 1e-9)  // Senão, conta a unidade do numerador.
        assertEquals(null, barDurationMs(null, "4/4"))
        assertEquals(null, barDurationMs(120, null))
        assertEquals(null, barDurationMs(0, "4/4"))
        assertEquals(null, barDurationMs(120, "x/4"))
    }

    @Test
    fun `linhas apertadas viram uma a cada 2 4 8 compassos`() {
        assertEquals(1, barLineEvery(barPx = 10f, minPx = 6f))
        assertEquals(2, barLineEvery(barPx = 4f, minPx = 6f))
        assertEquals(4, barLineEvery(barPx = 2f, minPx = 6f))
        assertEquals(8, barLineEvery(barPx = 1f, minPx = 6f))
        assertEquals(0, barLineEvery(barPx = 0f, minPx = 6f))
    }

    @Test
    fun `posicoes das linhas sem o inicio e sem o fim`() {
        assertEquals(listOf(2_000L, 4_000L, 6_000L), barLinePositionsMs(8_000, 2_000.0, every = 1))
        assertEquals(listOf(4_000L), barLinePositionsMs(8_000, 2_000.0, every = 2))
        assertEquals(listOf(2_400L, 4_800L, 7_200L), barLinePositionsMs(9_000, 2_400.0, every = 1))
        assertEquals(emptyList<Long>(), barLinePositionsMs(0, 2_000.0, every = 1))
        assertEquals(emptyList<Long>(), barLinePositionsMs(8_000, 2_000.0, every = 0))
    }

    @Test
    fun `zoom da linha do tempo tem limites`() {
        assertEquals(1f, maxTimelineZoom(5_000), 0f)  // Música curta: sem zoom.
        assertEquals(37.5f, maxTimelineZoom(300_000), 1e-4f)  // 5 min: janela mínima de 8 s.
        assertEquals(0f, clampWindowStart(-0.3f, 4f), 0f)
        assertEquals(0.75f, clampWindowStart(0.9f, 4f), 1e-6f)  // A janela de 1/4 cabe até o fim.
        assertEquals(0f, clampWindowStart(0.5f, 1f), 0f)  // Sem zoom, sempre do início.
    }

    @Test
    fun `alcas do trecho movem comeco fim e fades dentro dos limites`() {
        val song = 60_000L
        val none = com.matheus.trakvion.session.SongTrim()
        // Bolinha do fim arrastada para 50 s; até a borda volta a "fim do arquivo".
        assertEquals(50_000L, dragTrim(none, TrimHandle.End, 50_000, song).endMs)
        assertEquals(null, dragTrim(none.copy(endMs = 50_000), TrimHandle.End, song, song).endMs)
        // Começo não passa de 1 s antes do fim.
        assertEquals(49_000L, dragTrim(none.copy(endMs = 50_000), TrimHandle.Start, 55_000, song).startMs)
        // Alça do fade out: a distância até o fim; não cruza o fade in.
        val trimmed = com.matheus.trakvion.session.SongTrim(startMs = 10_000, endMs = 50_000, fadeInMs = 5_000)
        assertEquals(8_000L, dragTrim(trimmed, TrimHandle.FadeOut, 42_000, song).fadeOutMs)
        assertEquals(35_000L, dragTrim(trimmed, TrimHandle.FadeOut, 0, song).fadeOutMs)
        assertEquals(0L, dragTrim(trimmed, TrimHandle.FadeOut, 59_000, song).fadeOutMs)
        assertEquals(3_000L, dragTrim(trimmed, TrimHandle.FadeIn, 13_000, song).fadeInMs)
        // Curva desenhada igual à do motor: meio do fade out = sen(45°).
        val out = trimmed.copy(fadeInMs = 0, fadeOutMs = 10_000)
        assertEquals(1.0, trimCurveGain(out, song, 39_000.0), 1e-9)
        assertEquals(kotlin.math.sin(Math.PI / 4), trimCurveGain(out, song, 45_000.0), 1e-9)
        assertEquals(0.0, trimCurveGain(out, song, 50_000.0), 1e-9)
        assertEquals("2,5 s", formatSeconds(2_500))
    }
}
