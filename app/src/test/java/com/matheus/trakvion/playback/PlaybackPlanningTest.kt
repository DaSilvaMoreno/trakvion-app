package com.matheus.trakvion.playback

import com.matheus.trakvion.audio.wav.PcmEncoding
import com.matheus.trakvion.audio.wav.WavInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackPlanningTest {

    private fun wav(rate: Int, channels: Int, frames: Long) = WavInfo(
        encoding = PcmEncoding.SIGNED_16,
        channels = channels,
        sampleRate = rate,
        blockAlign = channels * 2,
        dataOffset = 44,
        dataBytes = frames * channels * 2,
        frameCount = frames,
        truncated = false,
    )

    @Test
    fun `taxa da sessao e a mais comum e no empate a maior`() {
        assertEquals(44_100, PlaybackPlanning.sessionSampleRate(listOf(44_100, 48_000, 44_100)))
        assertEquals(48_000, PlaybackPlanning.sessionSampleRate(listOf(44_100, 48_000)))
        assertEquals(22_050, PlaybackPlanning.sessionSampleRate(listOf(22_050)))
    }

    @Test
    fun `contagem de frames convertidos igual ao motor nativo`() {
        assertEquals(48_000L, PlaybackPlanning.resampledFrames(44_100, 44_100, 48_000))
        assertEquals(44_100L, PlaybackPlanning.resampledFrames(48_000, 48_000, 44_100))
        assertEquals(3L, PlaybackPlanning.resampledFrames(1, 22_050, 48_000))
        assertEquals(100L, PlaybackPlanning.resampledFrames(100, 48_000, 48_000))
    }

    @Test
    fun `tamanhos impossiveis saturam em vez de estourar`() {
        assertEquals(Long.MAX_VALUE, PlaybackPlanning.resampledFrames(Long.MAX_VALUE / 2, 44_100, 48_000))
        // A conversão de taxa da faixa estoura: a sessão nunca cabe no orçamento.
        assertEquals(Long.MAX_VALUE, PlaybackPlanning.requiredBytes(listOf(wav(44_100, 2, Long.MAX_VALUE / 2)), 48_000))
    }

    @Test
    fun `memoria do streaming e filas mais estruturas mais memoria de trabalho`() {
        val tracks = listOf(
            wav(44_100, 2, 44_100),  // fila = faixa inteira (1 s < 2 s): 44100 × 2 × 4 = 352800
            wav(44_100, 1, 22_050),  // 22050 × 1 × 4 = 88200
            wav(22_050, 2, 22_050),  // vira 44100 frames: 352800
        )
        val rings = 352_800L + 88_200L + 352_800L
        val overhead = 3L * PlaybackPlanning.TRACK_OVERHEAD_BYTES
        val window = 4_096L + 5  // Maior janela de origem por bloco (razão 1:1).
        val scratch = 4_096L * 8 + window * 8 + window * 8

        assertEquals(rings + overhead + scratch, PlaybackPlanning.requiredBytes(tracks, 44_100))
    }

    @Test
    fun `memoria nao depende da duracao das faixas`() {
        val oneMinute = List(8) { wav(48_000, 2, 48_000L * 60) }
        val tenHours = List(8) { wav(48_000, 2, 48_000L * 3600 * 10) }

        val bytes = PlaybackPlanning.requiredBytes(tenHours, 48_000)
        assertEquals(PlaybackPlanning.requiredBytes(oneMinute, 48_000), bytes)
        // 8 faixas estéreo de 10 h: filas de 2 s ≈ 6,1 MB (inteiras seriam ~110 GB).
        assertEquals(8L * (96_000 * 2 * 4 + 1024) + 4_096L * 8 + 4_101L * 16, bytes)
    }
}
