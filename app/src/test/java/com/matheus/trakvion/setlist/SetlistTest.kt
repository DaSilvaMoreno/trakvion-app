package com.matheus.trakvion.setlist

import com.matheus.trakvion.audio.AudioFormat
import com.matheus.trakvion.session.EndAction
import com.matheus.trakvion.session.MultitrackSession
import com.matheus.trakvion.session.SessionTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertSame
import org.junit.Test

class SetlistTest {

    private fun song(id: String, vararg uris: String) = MultitrackSession(
        id = id,
        name = "Música $id",
        tracks = uris.map { SessionTrack("$id-$it", it, "$it.wav", AudioFormat.WAV) },
    )

    private val abc = Setlist()
        .withSongAdded(song("a", "u1"))
        .withSongAdded(song("b", "u2"))
        .withSongAdded(song("c", "u1", "u3"))

    @Test
    fun `primeira musica adicionada vira a atual`() {
        assertEquals("a", abc.currentId)
        assertEquals(listOf("a", "b", "c"), abc.songs.map { it.id })
        assertNull(abc.nextId)
    }

    @Test
    fun `adicionar o mesmo id de novo nao duplica`() {
        assertSame(abc, abc.withSongAdded(song("b")))
    }

    @Test
    fun `selecionar muda a atual e limpa a proxima se for a mesma`() {
        val cued = abc.cued("c")
        assertEquals("c", cued.nextId)

        val selected = cued.selected("c")
        assertEquals("c", selected.currentId)
        assertNull(selected.nextId)
        assertEquals("c", abc.cued("c").selected("b").nextId)  // Selecionar outra mantém a marcada.
    }

    @Test
    fun `marcar a atual ou a mesma de novo desmarca`() {
        assertNull(abc.cued("a").nextId)
        assertNull(abc.cued("b").cued("b").nextId)
        assertEquals("c", abc.cued("b").cued("c").nextId)
        assertSame(abc, abc.cued("inexistente"))
    }

    @Test
    fun `avancar promove a proxima`() {
        val advanced = abc.cued("b").advanced()
        assertEquals("b", advanced.currentId)
        assertNull(advanced.nextId)
        assertSame(abc, abc.advanced())
    }

    @Test
    fun `avanco automatico vai para a marcada ou a seguinte na ordem`() {
        // Sem "seguir": só a marcada toca em seguida.
        assertFalse(abc.continuesAtEnd)
        assertNull(abc.following)
        assertTrue(abc.cued("c").continuesAtEnd)
        assertEquals("c", abc.cued("c").following?.id)

        val seguir = abc.withSongUpdated("a") { it.copy(endAction = EndAction.Continue) }
        assertTrue(seguir.continuesAtEnd)
        assertEquals("b", seguir.following?.id)
        assertEquals("c", seguir.cued("c").following?.id)  // A marcada vem antes da ordem.
        val lastContinues = abc.withSongUpdated("c") { it.copy(endAction = EndAction.Continue) }.selected("c")
        assertNull(lastContinues.following)  // Última sem marcada.
        assertEquals("a", abc.selected("c").cued("a").following?.id)  // A marcada vale mesmo para trás.

        val next = seguir.autoAdvanced()
        assertEquals("b", next.currentId)
        assertEquals("c", next.nextId)  // A marcação passa para a seguinte.
        val toLast = abc.cued("c").autoAdvanced()
        assertEquals("c", toLast.currentId)
        assertNull(toLast.nextId)
        val back = abc.selected("c").cued("a").autoAdvanced()
        assertEquals("a", back.currentId)
        assertEquals("b", back.nextId)
        val last = abc.selected("c")
        assertSame(last, last.autoAdvanced())
    }

    @Test
    fun `remover a atual passa para a proxima marcada`() {
        val removed = abc.cued("c").withoutSong("a")
        assertEquals("c", removed.currentId)
        assertNull(removed.nextId)
    }

    @Test
    fun `remover a atual sem proxima passa para a de baixo ou a ultima`() {
        assertEquals("b", abc.withoutSong("a").currentId)
        assertEquals("b", abc.selected("c").withoutSong("c").currentId)
        assertNull(Setlist().withSongAdded(song("x")).withoutSong("x").currentId)
    }

    @Test
    fun `remover a proxima desmarca e outra remocao preserva a atual`() {
        assertNull(abc.cued("b").withoutSong("b").nextId)
        assertEquals("a", abc.withoutSong("b").currentId)
    }

    @Test
    fun `mover respeita os limites`() {
        assertEquals(listOf("b", "a", "c"), abc.withSongMoved("b", -1).songs.map { it.id })
        assertEquals(listOf("a", "c", "b"), abc.withSongMoved("b", 1).songs.map { it.id })
        assertSame(abc, abc.withSongMoved("a", -1))
        assertSame(abc, abc.withSongMoved("c", 1))
    }

    @Test
    fun `uris de todas as musicas sem repeticao`() {
        assertEquals(setOf("u1", "u2", "u3"), abc.sourceUris())
    }

    @Test
    fun `normalizar corrige referencias quebradas`() {
        val broken = abc.copy(currentId = "sumiu", nextId = "tambem")
        val fixed = broken.normalized()
        assertEquals("a", fixed.currentId)
        assertNull(fixed.nextId)
        assertNull(Setlist(currentId = "x").normalized().currentId)
    }
}
