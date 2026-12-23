package com.matheus.trakvion.metronome

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class VoiceClipsTest {

    /** WAV PCM 16 bits com as amostras dadas (intercaladas por canal). */
    private fun wav16(samples: ShortArray, channels: Int, rate: Int): ByteArray {
        val data = samples.size * 2
        val b = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + data).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(channels.toShort()).putInt(rate)
            .putInt(rate * channels * 2).putShort((channels * 2).toShort()).putShort(16)
        b.put("data".toByteArray()).putInt(data)
        samples.forEach { b.putShort(it) }
        return b.array()
    }

    @Test
    fun `duas linguas com doze palavras`() {
        assertEquals(12, CountLanguage.Portuguese.words.size)
        assertEquals(12, CountLanguage.English.words.size)
        assertEquals("três", CountLanguage.Portuguese.words[2])
        assertEquals("twelve", CountLanguage.English.words[11])
    }

    @Test
    fun `wav estereo vira mono pela media dos canais`() {
        val clip = VoiceClipMath.decodeWav(wav16(shortArrayOf(16384, 0, -32768, -32768), channels = 2, rate = 22050))
        assertNotNull(clip)
        assertEquals(22050, clip!!.sampleRate)
        assertEquals(2, clip.samples.size)
        assertEquals(0.25f, clip.samples[0], 1e-4f)
        assertEquals(-1f, clip.samples[1], 1e-4f)
        assertNull(VoiceClipMath.decodeWav(ByteArray(10)))  // Não é WAV.
    }

    @Test
    fun `preparo corta o silencio do comeco e do fim e iguala o volume`() {
        val rate = 10_000
        // 200 ms de silêncio (com um chiado bem baixo), 100 ms de voz a 0,4, 300 ms de silêncio.
        val samples = FloatArray(6000) { i ->
            when (i) {
                in 2000 until 3000 -> if (i % 2 == 0) 0.4f else -0.4f
                else -> 0.0001f
            }
        }
        val prepared = VoiceClipMath.prepare(VoiceClip(samples, rate))!!
        val preRoll = rate * VoiceClipMath.PRE_ROLL_MS / 1000
        assertEquals(1000 + preRoll, prepared.samples.size)  // Só a voz e o pequeno respiro antes.
        assertTrue(prepared.samples.take(preRoll).all { abs(it) < 0.01f })
        assertEquals(VoiceClipMath.TARGET_PEAK, abs(prepared.samples[preRoll]), 1e-5f)  // Volume igualado.
        assertEquals(0f, prepared.samples.last(), 0.01f)  // Fade no fim.
        assertTrue(prepared.durationMs in 100..105)
    }

    @Test
    fun `voz sem som nao e usada`() {
        assertNull(VoiceClipMath.prepare(VoiceClip(FloatArray(1000), 10_000)))
        assertNull(VoiceClipMath.prepare(VoiceClip(FloatArray(0), 10_000)))
    }

    @Test
    fun `configuracao do metronomo vem da musica e dos ajustes`() {
        val sections = listOf(
            com.matheus.trakvion.session.Section("b", com.matheus.trakvion.session.SectionKind.Verse, 8_000, number = 1),
            com.matheus.trakvion.session.Section("a", com.matheus.trakvion.session.SectionKind.Intro, 2_500),
        )
        val details = com.matheus.trakvion.session.SongDetails(bpm = 90, timeSignature = "3/4")
        val settings = MetronomeSettings(MetronomeMode.Count, clickKit = 7, volume = 2.5f)
        val config = MetronomeMath.config(true, settings, details, sections)
        assertTrue(config.enabled && !config.freeRunning)  // Só soa com a música tocando.
        assertEquals(90.0, config.bpm, 0.0)
        assertEquals(3, config.beatsPerBar)
        assertEquals(2_500L, config.originMs)  // 1ª seção, mesmo fora de ordem na lista.
        assertEquals(MetronomeSettings.ClickKitNames.lastIndex, config.clickKit)  // Limitado.
        assertEquals(MetronomeSettings.MAX_VOLUME, config.volume, 0f)  // Até +6 dB.
        assertEquals(4, MetronomeMath.beatsPerBar(null))
        assertEquals(4, MetronomeMath.beatsPerBar("12/8"))  // Composto: 4 tempos de 3 colcheias.
        assertEquals(3, MetronomeMath.subdivisions("12/8"))
        assertEquals(7, MetronomeMath.beatsPerBar("7/8"))  // 7/8 não é composto: conta as 7.
        assertEquals(1, MetronomeMath.subdivisions("7/8"))
        assertEquals(2, MetronomeMath.beatsPerBar("6/8"))
        assertEquals(3, MetronomeMath.beatsPerBar("9/8"))
        assertEquals(1, MetronomeMath.subdivisions("3/4"))
        assertEquals(0f, MetronomeMath.config(true, settings, details, sections, muted = true).volume, 0f)
        // Contagem por voz só em 4/4 (ou sem compasso) e 6/8; nos outros, click.
        assertEquals(MetronomeMode.Click, config.mode)  // 3/4.
        assertEquals(MetronomeMode.Count, MetronomeMath.config(true, settings, details.copy(timeSignature = "6/8"), sections).mode)
        assertEquals(MetronomeMode.Count, MetronomeMath.config(true, settings, details.copy(timeSignature = null), sections).mode)
        assertEquals(MetronomeMode.Click, MetronomeMath.config(true, settings, details.copy(timeSignature = "12/8"), sections).mode)
        assertEquals(0L, MetronomeMath.originMs(emptyList()))
        val off = MetronomeMath.config(true, settings, details.copy(bpm = null), sections)
        assertTrue(!off.enabled && !off.freeRunning)  // Sem BPM: desligado, nem sozinho.
    }

    @Test
    fun `tempo detectado da o bpm exato e encaixa o 1o tempo na batida`() {
        val sections = listOf(com.matheus.trakvion.session.Section("a", com.matheus.trakvion.session.SectionKind.Intro, 2_500))
        // 69,02 BPM com batidas em 100 ms + k × 869,3 ms: a seção em 2,5 s cai perto da batida de 1838,6 ms… ou 2707,9 ms.
        val grid = com.matheus.trakvion.session.BeatGrid(bpm = 69.02, phaseMs = 100.0, forBpm = 69)
        val details = com.matheus.trakvion.session.SongDetails(bpm = 69, beatGrid = grid)
        val config = MetronomeMath.config(true, MetronomeSettings(), details, sections)
        assertEquals(69.02, config.bpm, 1e-9)
        assertEquals(2_708L, config.originMs)
        // Sem seções (1º tempo no começo): a batida mais perto de 0 seria negativa; vale a primeira depois.
        val late = grid.copy(phaseMs = 600.0)
        assertEquals(600L, MetronomeMath.config(true, MetronomeSettings(), details.copy(beatGrid = late), emptyList()).originMs)
        // 6/8 a 77 (como no DAW): o motor conta a semínima pontuada a 51,33, colcheias a 154.
        val sixEight = MetronomeMath.config(true, MetronomeSettings(), com.matheus.trakvion.session.SongDetails(bpm = 77, timeSignature = "6/8"), emptyList())
        assertEquals(77.0 * 2 / 3, sixEight.bpm, 1e-9)
        assertEquals(3, sixEight.subdivisions)
        // BPM mudado à mão: a detecção (de outro BPM) não vale mais.
        val manual = MetronomeMath.config(true, MetronomeSettings(), details.copy(bpm = 72), sections)
        assertEquals(72.0, manual.bpm, 0.0)
        assertEquals(2_500L, manual.originMs)
    }
}
