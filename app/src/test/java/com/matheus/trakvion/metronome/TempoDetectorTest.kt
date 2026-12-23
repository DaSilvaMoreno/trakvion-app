package com.matheus.trakvion.metronome

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class TempoDetectorTest {

    /** Picos de 10 ms com golpes em [phaseMs] + k × período e um fundo com ruído. */
    private fun track(bpm: Double, phaseMs: Double, seconds: Int, seed: Int, accent: Int = 200): ByteArray {
        val random = Random(seed)
        val peaks = ByteArray(seconds * 100) { (30 + random.nextInt(25)).toByte() }
        val period = 60_000.0 / bpm
        var t = phaseMs
        while (t / 10 < peaks.size - 3) {
            val i = (t / 10).toInt()
            peaks[i] = accent.toByte()
            peaks[i + 1] = (accent * 0.7).toInt().toByte()
            peaks[i + 2] = (accent * 0.4).toInt().toByte()
            t += period
        }
        return peaks
    }

    /** Distância de [ms] até a batida mais próxima da grade. */
    private fun offBeat(grid: com.matheus.trakvion.session.BeatGrid, ms: Double): Double {
        val k = Math.round((ms - grid.phaseMs) / grid.periodMs)
        return abs(grid.phaseMs + k * grid.periodMs - ms)
    }

    @Test
    fun `acha 69,02 BPM com 70 digitado e as batidas no lugar`() {
        val tracks = listOf(track(69.02, 370.0, 440, 1), track(69.02, 370.0, 440, 2, accent = 120))
        val grid = TempoDetector.detect(tracks, hintBpm = 70)
        assertNotNull(grid)
        grid!!
        assertEquals(69.02, grid.bpm, 0.01)
        assertEquals(70, grid.forBpm)
        // Batidas no começo e no fim da música caem a menos de 15 ms da grade (sem escorregar).
        assertEquals(0.0, offBeat(grid, 370.0), 15.0)
        assertEquals(0.0, offBeat(grid, 370.0 + 500 * 60_000.0 / 69.02), 15.0)
    }

    @Test
    fun `sem bpm digitado acha o andamento e preenche`() {
        val grid = TempoDetector.detect(listOf(track(128.0, 50.0, 200, 3)), hintBpm = null)
        assertNotNull(grid)
        assertEquals(128.0, grid!!.bpm, 0.02)
        assertEquals(128, grid.forBpm)
    }

    @Test
    fun `bpm escrito no nome dos arquivos vira dica`() {
        val names = listOf(
            "GABI SAMPAIO _ Na terra como no céu _ _LYRIC VÍDEO_-Bass-Ab major-69bpm-441hz.mp3",
            "GABI SAMPAIO _ Na terra como no céu _ _LYRIC VÍDEO_-Drums-Ab major-69bpm-441hz.mp3",
            "Click 120 BPM.wav",
        )
        assertEquals(69, TempoDetector.bpmFromNames(names))
        assertEquals(null, TempoDetector.bpmFromNames(listOf("Baixo.wav", "Bateria.wav")))
        // Click de multitrack com tempo e compasso no nome (visto em "Uma Carta Viva").
        val carta = listOf("Uma Carta Viva_AC GTR.wav", "Uma Carta Viva_CLICK - 77_6-8.wav")
        assertEquals(77, TempoDetector.bpmFromNames(carta))
        assertEquals("6/8", TempoDetector.signatureFromNames(carta))
        // "Ab major-69bpm-441hz" não tem compasso; "441" não vira compasso nem BPM.
        assertEquals(null, TempoDetector.signatureFromNames(names))
    }

    @Test
    fun `quando medir de novo`() {
        val names = listOf("Bass-69bpm.mp3")
        val auto139 = com.matheus.trakvion.session.BeatGrid(139.0, 93.0, forBpm = 139, autoBpm = true)
        // Sem BPM: mede guiado pelo nome e preenche.
        assertEquals(TempoDetector.Job(69, true, 69), TempoDetector.job(com.matheus.trakvion.session.SongDetails(), names))
        // BPM preenchido sozinho (139, o dobro) sem ter usado o nome: refaz com a dica.
        assertEquals(TempoDetector.Job(69, true, 69), TempoDetector.job(com.matheus.trakvion.session.SongDetails(bpm = 139, beatGrid = auto139), names))
        // Já refeito com a dica: nada.
        assertNull(TempoDetector.job(com.matheus.trakvion.session.SongDetails(bpm = 70, beatGrid = auto139.copy(bpm = 69.5, forBpm = 70, nameHint = 69, meterChecked = true)), names))
        // BPM digitado à mão: mede perto dele, sem trocar o BPM.
        assertEquals(TempoDetector.Job(72, false, 69), TempoDetector.job(com.matheus.trakvion.session.SongDetails(bpm = 72, beatGrid = auto139), names))
    }

    @Test
    fun `medicao automatica troca o bpm pelo medido`() {
        val tracks = listOf(track(69.5, 500.0, 300, 4))
        val grid = TempoDetector.detect(tracks, TempoDetector.Job(69, autoBpm = true, nameHint = 69))!!
        assertEquals(69.5, grid.bpm, 0.01)
        assertEquals(Math.round(grid.bpm).toInt(), grid.forBpm)  // O BPM da música vira o medido.
        assertEquals(true, grid.autoBpm)
    }

    /** Faixa com golpes de força [levels] repetindo a cada [stepMs] (um nível por golpe, em ciclo). */
    private fun pattern(stepMs: Double, levels: IntArray, seconds: Int, seed: Int, phaseMs: Double = 200.0): ByteArray {
        val random = Random(seed)
        val peaks = ByteArray(seconds * 100) { (25 + random.nextInt(15)).toByte() }
        var t = phaseMs
        var k = 0
        while (t / 10 < peaks.size - 3) {
            val i = (t / 10).toInt()
            val level = levels[k % levels.size]
            peaks[i] = level.toByte()
            peaks[i + 1] = (level * 0.6).toInt().toByte()
            t += stepMs
            k++
        }
        return peaks
    }

    private fun grid(bpm: Double, phaseMs: Double = 200.0, auto: Boolean = false) =
        com.matheus.trakvion.session.BeatGrid(bpm, phaseMs, Math.round(bpm).toInt(), autoBpm = auto)

    @Test
    fun `compasso 4 por 4 com bumbo no 1 e 3 e caixa no 2 e 4`() {
        // Colcheias a 90 BPM: bumbo, chimbal, caixa, chimbal…, com o 1 mais forte que o 3.
        val track = pattern(60_000.0 / 90 / 2, intArrayOf(230, 70, 170, 70, 200, 70, 170, 70), 240, 5)
        assertEquals("4/4", TempoDetector.meter(listOf(track), grid(90.0))?.signature)
    }

    @Test
    fun `compasso 3 por 4`() {
        val track = pattern(60_000.0 / 80 / 2, intArrayOf(230, 70, 120, 70, 120, 70), 240, 6)
        assertEquals("3/4", TempoDetector.meter(listOf(track), grid(80.0))?.signature)
    }

    @Test
    fun `6 por 8 pela seminima pontuada`() {
        // Pontuada a 60: colcheias a 180 por minuto, fortes no 1 e no 4 do compasso.
        val track = pattern(60_000.0 / 180, intArrayOf(230, 80, 80, 170, 80, 80), 240, 7)
        assertEquals("6/8", TempoDetector.meter(listOf(track), grid(60.0))?.signature)
    }

    @Test
    fun `sem compasso digitado mede so o compasso na grade que ja existe`() {
        val g = grid(69.5).copy(forBpm = 70)
        val job = TempoDetector.job(com.matheus.trakvion.session.SongDetails(bpm = 70, beatGrid = g), emptyList())
        assertEquals(true, job?.meterOnly)
        // Já medido (ou compasso digitado): nada.
        assertNull(TempoDetector.job(com.matheus.trakvion.session.SongDetails(bpm = 70, beatGrid = g.copy(meterChecked = true)), emptyList()))
        assertNull(TempoDetector.job(com.matheus.trakvion.session.SongDetails(bpm = 70, timeSignature = "6/8", beatGrid = g), emptyList()))
    }

    @Test
    fun `sem batida clara nao inventa tempo`() {
        val random = Random(9)
        val noise = ByteArray(30_000) { (40 + random.nextInt(60)).toByte() }
        assertNull(TempoDetector.detect(listOf(noise), hintBpm = 90))
    }
}
