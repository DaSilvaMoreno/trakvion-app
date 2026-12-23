package com.matheus.trakvion.waveform

import com.matheus.trakvion.audio.AudioFormat
import com.matheus.trakvion.session.MultitrackSession
import com.matheus.trakvion.session.SessionTrack
import com.matheus.trakvion.session.TrackValidation
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WaveformTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private fun song(vararg tracks: Pair<String, AudioFormat>) = MultitrackSession(
        id = "s",
        tracks = tracks.map { (uri, format) -> SessionTrack(uri, uri, uri, format) },
    )

    @Test
    fun `combinacao usa o pico da faixa mais forte e respeita duracoes diferentes`() {
        val combined = WaveformMath.combineMax(listOf(bytes(10, 200, 30), bytes(50, 100, 255, 7)))
        assertArrayEquals(bytes(50, 200, 255, 7), combined)  // 200 e 255 como bytes sem sinal.
        assertEquals(0, WaveformMath.combineMax(emptyList()).size)
    }

    @Test
    fun `colunas pegam o maior pico de cada trecho`() {
        val columns = WaveformMath.columns(bytes(0, 255, 51, 102, 0, 0), 3)
        assertEquals(3, columns.size)
        assertEquals(1f, columns[0], 1e-6f)
        assertEquals(0.4f, columns[1], 1e-6f)
        assertEquals(0f, columns[2], 1e-6f)
        assertEquals(4, WaveformMath.columns(bytes(255), 4).size)  // Mais colunas que picos: repete.
    }

    @Test
    fun `alturas usam a faixa da propria musica e nao viram um bloco`() {
        // Multitrack alto o tempo todo: verso em ~200, refrão em ~250, e um silêncio no fim.
        val peaks = ByteArray(1000) { i ->
            when {
                i < 400 -> (195 + i % 10).toByte()
                i < 900 -> (245 + i % 10).toByte()
                else -> 0
            }
        }
        val levels = WaveformMath.displayLevels(peaks, 10)
        assertTrue(levels[0] < 0.3f)            // Verso bem mais baixo que…
        assertTrue(levels[5] > 0.8f)            // …o refrão, mesmo os dois sendo "altos".
        assertTrue(levels.all { it <= 0.92f })  // Folga em cima.
        assertEquals(0f, levels[9], 0f)         // Silêncio fica no zero.
        assertEquals(0, WaveformMath.displayLevels(ByteArray(0), 5).size)
    }

    @Test
    fun `mp3 tocado direto entra na forma de onda pelo proprio arquivo`() {
        val s = MultitrackSession(
            id = "s",
            tracks = listOf(
                SessionTrack("a", "a", "a", AudioFormat.WAV),
                SessionTrack("m", "m.mp3", "m", AudioFormat.MP3, validation = TrackValidation.Decodable, playDirect = true),
            ),
        )
        val ready = WaveformMath.songWaveform(
            s, mapOf("a" to TrackWaveform.Ready(bytes(9)), "m.mp3" to TrackWaveform.Ready(bytes(20, 40))), canGenerate = true,
        )
        ready as SongWaveform.Ready
        assertArrayEquals(bytes(20, 40), ready.peaks)
        assertEquals(0, ready.missingTracks)
    }

    @Test
    fun `musica pronta so quando todas as faixas wav terminaram`() {
        val s = song("a" to AudioFormat.WAV, "b" to AudioFormat.WAV, "c" to AudioFormat.MP3)
        val partial = WaveformMath.songWaveform(
            s, mapOf("a" to TrackWaveform.Ready(bytes(9)), "b" to TrackWaveform.Generating(0.5f)), canGenerate = true,
        )
        assertEquals(SongWaveform.Preparing(0.75f, waitingForStop = false), partial)

        val waiting = WaveformMath.songWaveform(s, mapOf("a" to TrackWaveform.Ready(bytes(9))), canGenerate = false)
        assertEquals(SongWaveform.Preparing(0.5f, waitingForStop = true), waiting)

        val ready = WaveformMath.songWaveform(
            s,
            mapOf("a" to TrackWaveform.Ready(bytes(9, 1)), "b" to TrackWaveform.Unavailable(UnavailableReason.Unreadable)),
            canGenerate = true,
        )
        assertTrue(ready is SongWaveform.Ready)
        ready as SongWaveform.Ready
        assertArrayEquals(bytes(9, 1), ready.peaks)
        assertEquals(2, ready.missingTracks)  // A ilegível e a MP3.
        assertEquals(20L, ready.durationMs)
    }

    @Test
    fun `sem faixas wav ou sem musica`() {
        assertEquals(SongWaveform.None, WaveformMath.songWaveform(null, emptyMap(), true))
        assertEquals(SongWaveform.None, WaveformMath.songWaveform(song(), emptyMap(), true))
        assertEquals(SongWaveform.Unavailable, WaveformMath.songWaveform(song("m" to AudioFormat.MP3), emptyMap(), true))
        assertEquals(
            SongWaveform.Unavailable,
            WaveformMath.songWaveform(
                song("a" to AudioFormat.WAV), mapOf("a" to TrackWaveform.Unavailable(UnavailableReason.InvalidWav)), true,
            ),
        )
    }

    // ---- Cache ----

    @Test
    fun `cache ida e volta e impressao digital diferente invalida`() {
        val cache = WaveformCache(File(folder.root, "wf"))
        cache.write("content://a", "100:5", bytes(1, 2, 250))

        assertArrayEquals(bytes(1, 2, 250), cache.read("content://a", "100:5"))
        assertEquals(null, cache.read("content://a", "100:6"))  // Arquivo de áudio mudou.
        assertEquals(null, cache.read("content://b", "100:5"))
    }

    @Test
    fun `cache corrompido e apagado`() {
        val cache = WaveformCache(File(folder.root, "wf"))
        cache.write("content://a", "1:1", bytes(1, 2, 3))
        val file = cache.fileFor("content://a")
        file.writeBytes(file.readBytes().copyOf(10))  // Cortado no meio.

        assertEquals(null, cache.read("content://a", "1:1"))
        assertTrue(!file.exists())
    }

    @Test
    fun `retain apaga o cache de arquivos fora da setlist`() {
        val cache = WaveformCache(File(folder.root, "wf"))
        cache.write("content://a", "1:1", bytes(1))
        cache.write("content://b", "1:1", bytes(2))

        cache.retain(setOf("content://b"))

        assertEquals(null, cache.read("content://a", "1:1"))
        assertArrayEquals(bytes(2), cache.read("content://b", "1:1"))
    }
}
