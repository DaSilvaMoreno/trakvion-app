package com.matheus.trakvion.waveform

import com.matheus.trakvion.audio.AudioFormat
import com.matheus.trakvion.session.MultitrackSession
import com.matheus.trakvion.session.SessionTrack
import com.matheus.trakvion.setlist.Setlist
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WaveformRepositoryTest {

    @get:Rule
    val folder = TemporaryFolder()

    /** Cada arquivo tem [buckets] blocos com pico = índice do arquivo; [onStep] permite agir no meio. */
    private inner class FakeSource : PeakSource {
        val opened = mutableListOf<String>()
        val unreadable = mutableSetOf<String>()
        var buckets = 1000L
        var onStep: (uri: String, step: Int) -> Unit = { _, _ -> }
        var closed = 0

        override fun fingerprint(uri: String) = if (uri in unreadable) null else "10:1"

        override fun open(uri: String): PeakOpenResult {
            opened += uri
            if (uri.endsWith("ruim")) return PeakOpenResult.Unavailable(UnavailableReason.InvalidWav)
            return PeakOpenResult.Opened(object : PeakJob {
                var done = 0L
                var steps = 0
                override val totalBuckets get() = buckets
                override val doneBuckets get() = done
                override fun step(maxBuckets: Int): Int {
                    steps++
                    onStep(uri, steps)
                    done = minOf(buckets, done + maxBuckets)
                    return 0
                }
                override fun result() = ByteArray(done.toInt()) { uri.last().code.toByte() }
                override fun close() { closed++ }
            })
        }
    }

    private fun track(uri: String, format: AudioFormat = AudioFormat.WAV) = SessionTrack(uri, uri, uri, format)

    private inner class Fixture(songs: List<MultitrackSession>, current: String? = songs.firstOrNull()?.id) {
        val source = FakeSource()
        val cache = WaveformCache(File(folder.root, "wf"))
        val setlist = MutableStateFlow(Setlist(songs, current))
        val canGenerate = MutableStateFlow(true)
        lateinit var repository: WaveformRepository

        fun start() {
            repository = WaveformRepository(
                source, cache, setlist, canGenerate,
                CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), Dispatchers.Unconfined,
                bucketsPerStep = 200,
            )
        }

        fun state(uri: String) = repository.tracks.value[uri]
    }

    private val songA = MultitrackSession("A", "A", listOf(track("u1"), track("u2")))
    private val songB = MultitrackSession("B", "B", listOf(track("u3"), track("m4", AudioFormat.MP3)))

    @Test
    fun `gera e guarda no cache e na segunda vez nao le o audio`() {
        val f = Fixture(listOf(songA))
        f.start()

        assertTrue(f.state("u1") is TrackWaveform.Ready)
        assertEquals(1000, (f.state("u2") as TrackWaveform.Ready).peaks.size)
        val current = f.repository.current.value as SongWaveform.Ready
        assertEquals(1000, current.peaks.size)
        assertEquals(0, current.missingTracks)

        val again = Fixture(listOf(songA))
        again.start()
        assertTrue(again.source.opened.isEmpty())  // Tudo veio do cache.
        assertTrue(again.state("u1") is TrackWaveform.Ready)
    }

    @Test
    fun `musica atual primeiro`() {
        val f = Fixture(listOf(songA, songB), current = "B")
        f.start()
        assertEquals(listOf("u3", "u1", "u2"), f.source.opened)
    }

    @Test
    fun `nao wav fica indisponivel sem ler o arquivo`() {
        val f = Fixture(listOf(songB))
        f.start()
        assertEquals(TrackWaveform.Unavailable(UnavailableReason.NotWav), f.state("m4"))
        assertTrue("m4" !in f.source.opened)
        assertEquals(1, (f.repository.current.value as SongWaveform.Ready).missingTracks)
    }

    @Test
    fun `tocando nao gera e a geracao pausa e continua`() {
        val f = Fixture(listOf(songA))
        f.canGenerate.value = false
        f.start()
        assertTrue(f.source.opened.isEmpty())
        assertEquals(SongWaveform.Preparing(0f, waitingForStop = true), f.repository.current.value)

        // Começa a tocar no meio da geração de u1: pausa até parar.
        f.source.onStep = { uri, step -> if (uri == "u1" && step == 2) f.canGenerate.value = false }
        f.canGenerate.value = true
        val paused = f.state("u1")
        assertTrue(paused is TrackWaveform.Generating)
        assertEquals(0.4f, (paused as TrackWaveform.Generating).progress, 1e-6f)  // Pausou depois do 2º passo.
        assertTrue("u2" !in f.source.opened)

        f.source.onStep = { _, _ -> }
        f.canGenerate.value = true
        assertTrue(f.state("u1") is TrackWaveform.Ready)
        assertTrue(f.state("u2") is TrackWaveform.Ready)
    }

    @Test
    fun `musica removida cancela a geracao e apaga o cache`() {
        val f = Fixture(listOf(songA, songB))
        f.source.onStep = { uri, step -> if (uri == "u2" && step == 1) f.setlist.value = f.setlist.value.withoutSong("A") }
        f.start()

        assertEquals(null, f.state("u1"))
        assertEquals(null, f.state("u2"))
        assertTrue(f.state("u3") is TrackWaveform.Ready)
        assertEquals(null, f.cache.read("u1", "10:1"))
        assertTrue("u2" in f.source.opened)
        assertEquals(3, f.source.closed)  // u1 terminou, u2 foi cancelada e fechada, u3 terminou depois.
    }

    @Test
    fun `arquivo inacessivel ou wav invalido ficam indisponiveis`() {
        val bad = MultitrackSession("C", "C", listOf(track("x-ruim"), track("sumiu")))
        val f = Fixture(listOf(bad))
        f.source.unreadable += "sumiu"
        f.start()

        assertEquals(TrackWaveform.Unavailable(UnavailableReason.InvalidWav), f.state("x-ruim"))
        assertEquals(TrackWaveform.Unavailable(UnavailableReason.Unreadable), f.state("sumiu"))
        assertEquals(SongWaveform.Unavailable, f.repository.current.value)
    }

    @Test
    fun `mesmo arquivo em duas musicas e gerado uma vez`() {
        val shared = MultitrackSession("D", "D", listOf(track("u1")))
        val f = Fixture(listOf(songA, shared))
        f.start()
        assertEquals(1, f.source.opened.count { it == "u1" })
        assertArrayEquals(
            (f.state("u1") as TrackWaveform.Ready).peaks,
            ByteArray(1000) { '1'.code.toByte() },
        )
    }
}
