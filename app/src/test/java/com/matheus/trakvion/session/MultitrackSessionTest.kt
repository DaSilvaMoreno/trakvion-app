package com.matheus.trakvion.session

import com.matheus.trakvion.audio.AudioFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MultitrackSessionTest {

    private fun track(id: String, uri: String = "content://docs/$id") =
        SessionTrack(id = id, sourceUri = uri, displayName = "$id.wav", format = AudioFormat.WAV)

    @Test
    fun `sessao vazia nao tem faixas e tem identificador`() {
        val session = MultitrackSession.empty(id = "s1")

        assertEquals("s1", session.id)
        assertNull(session.name)
        assertTrue(session.tracks.isEmpty())
        assertEquals(0, session.trackCount)
    }

    @Test
    fun `sessao vazia gera identificadores diferentes`() {
        assertTrue(MultitrackSession.empty().id != MultitrackSession.empty().id)
    }

    @Test
    fun `adiciona varias faixas mantendo a ordem`() {
        val session = MultitrackSession.empty(id = "s").withTracksAdded(listOf(track("a"), track("b"), track("c")))

        assertEquals(listOf("a", "b", "c"), session.tracks.map { it.id })
        assertEquals(3, session.trackCount)
    }

    @Test
    fun `nao adiciona faixa com URI ja presente na sessao`() {
        val session = MultitrackSession.empty(id = "s")
            .withTracksAdded(listOf(track("a", uri = "content://x/1")))
            .withTracksAdded(listOf(track("b", uri = "content://x/1"), track("c", uri = "content://x/2")))

        assertEquals(listOf("a", "c"), session.tracks.map { it.id })
    }

    @Test
    fun `remove uma faixa`() {
        val session = MultitrackSession.empty(id = "s")
            .withTracksAdded(listOf(track("a"), track("b"), track("c")))
            .withoutTrack("b")

        assertEquals(listOf("a", "c"), session.tracks.map { it.id })
    }

    @Test
    fun `remover faixa inexistente nao altera a sessao`() {
        val session = MultitrackSession.empty(id = "s").withTracksAdded(listOf(track("a")))

        assertEquals(session, session.withoutTrack("zzz"))
    }

    @Test
    fun `limpar remove todas as faixas e preserva id e nome`() {
        val session = MultitrackSession(id = "s", name = "Ensaio", tracks = listOf(track("a"), track("b")))
            .cleared()

        assertEquals("s", session.id)
        assertEquals("Ensaio", session.name)
        assertTrue(session.tracks.isEmpty())
    }

    @Test
    fun `move faixa para cima e para baixo respeitando os limites`() {
        val session = MultitrackSession.empty(id = "s").withTracksAdded(listOf(track("a"), track("b"), track("c")))

        assertEquals(listOf("a", "c", "b"), session.withTrackMoved("c", -1).tracks.map { it.id })
        assertEquals(listOf("b", "a", "c"), session.withTrackMoved("a", 1).tracks.map { it.id })
        assertSame(session, session.withTrackMoved("a", -1))
        assertSame(session, session.withTrackMoved("c", 1))
    }

    @Test
    fun `renomear ignora espacos e nome vazio vira nulo`() {
        val session = MultitrackSession.empty(id = "s")

        assertEquals("Show", session.renamed("  Show  ").name)
        assertNull(session.renamed("   ").name)
        assertNull(session.renamed(null).name)
    }

    @Test
    fun `atualiza apenas a faixa indicada`() {
        val session = MultitrackSession.empty(id = "s")
            .withTracksAdded(listOf(track("a"), track("b")))
            .withTrackUpdated("b") { it.copy(validation = TrackValidation.Decodable) }

        assertEquals(TrackValidation.Pending, session.tracks[0].validation)
        assertEquals(TrackValidation.Decodable, session.tracks[1].validation)
    }

    // ---- Buses (Etapa 4.11) ----

    @Test
    fun `criar renomear apagar e ligar faixas a buses`() {
        var song = MultitrackSession("s", tracks = listOf(track("a"), track("b")))
        song = song.withBusAdded("  Bateria  ", id = "bat").withBusAdded("Vozes", id = "voz")
        assertEquals(listOf("Bateria", "Vozes"), song.buses.map { it.name })
        assertSame(song, song.withBusAdded("   "))  // Nome vazio.
        assertSame(song, song.withBusAdded("x".repeat(Bus.MAX_NAME_LENGTH + 1)))  // Longo demais.

        song = song.withTrackBus("a", "bat").withTrackBus("b", "voz")
        assertEquals(listOf("bat", "voz"), song.tracks.map { it.busId })
        assertSame(song, song.withTrackBus("a", "nao-existe"))

        song = song.withBusRenamed("bat", "Batera").withBusMix("bat") { it.copy(muted = true) }
        assertEquals("Batera", song.bus("bat")?.name)
        assertTrue(song.bus("bat")!!.mix.muted)

        song = song.withoutBus("bat")
        assertEquals(listOf("voz"), song.buses.map { it.id })
        assertEquals(listOf(null, "voz"), song.tracks.map { it.busId })  // A faixa fica sem bus.
        assertNull(song.bus("bat"))
    }

    @Test
    fun `no maximo oito buses por musica`() {
        var song = MultitrackSession("s")
        repeat(Bus.MAX_PER_SONG + 2) { song = song.withBusAdded("B$it") }
        assertEquals(Bus.MAX_PER_SONG, song.buses.size)
    }

    @Test
    fun `trecho tocado fica dentro da musica`() {
        // Fim no fim do arquivo (ou além) vira "fim do arquivo".
        assertEquals(SongTrim(), SongTrim(endMs = 60_000).normalized(60_000))
        assertEquals(SongTrim(), SongTrim(endMs = 99_000).normalized(60_000))
        // Começo depois do fim: fica a 1 s dele.
        assertEquals(SongTrim(startMs = 9_000, endMs = 10_000), SongTrim(startMs = 30_000, endMs = 10_000).normalized(60_000))
        // Fades cabem no trecho sem se cruzar.
        val fades = SongTrim(startMs = 10_000, endMs = 20_000, fadeInMs = 7_000, fadeOutMs = 7_000).normalized(60_000)
        assertEquals(7_000L, fades.fadeInMs)
        assertEquals(3_000L, fades.fadeOutMs)
        assertEquals(20_000L, fades.endIn(60_000))
        assertEquals(60_000L, SongTrim().endIn(60_000))
        // Sem duração conhecida, fica como está.
        val unknown = SongTrim(startMs = 5, fadeOutMs = 9)
        assertSame(unknown, unknown.normalized(0))
    }

    @Test
    fun `trocar a faixa pelos stems mantem a posicao e nao duplica`() {
        val session = MultitrackSession.empty(id = "s1").withTracksAdded(listOf(track("a"), track("mix"), track("c")))
        val replaced = session.withTrackReplaced("mix", listOf(track("s1"), track("s2"), track("dup", uri = "content://docs/c")))
        assertEquals(listOf("a", "s1", "s2", "c"), replaced.tracks.map { it.id })
        assertSame(session, session.withTrackReplaced("nao-existe", listOf(track("x"))))
    }
}
