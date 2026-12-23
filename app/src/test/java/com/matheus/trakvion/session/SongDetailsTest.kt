package com.matheus.trakvion.session

import com.matheus.trakvion.setlist.Setlist
import com.matheus.trakvion.setlist.SetlistCodec
import com.matheus.trakvion.ui.performance.songColorIndex
import com.matheus.trakvion.ui.performance.songInitials
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SongDetailsTest {

    @Test
    fun `valores validos sao normalizados`() {
        val parsed = SongDetails.parse(" f#m ", "72", " 6 / 8 ")
        assertTrue(parsed.isValid)
        assertEquals(SongDetails(key = "F#m", bpm = 72, timeSignature = "6/8"), parsed.details)
        assertEquals(SongDetails(key = "Bb"), SongDetails.parse("bb", "", "").details)
    }

    @Test
    fun `campos vazios ficam nulos`() {
        val parsed = SongDetails.parse("", "  ", "")
        assertTrue(parsed.isValid)
        assertEquals(SongDetails(), parsed.details)
    }

    @Test
    fun `valores invalidos apontam o campo`() {
        assertEquals(setOf(SongDetails.Field.Key), SongDetails.parse("H", "", "").errors)
        assertEquals(setOf(SongDetails.Field.Key), SongDetails.parse("C maior", "", "").errors)
        assertEquals(setOf(SongDetails.Field.Bpm), SongDetails.parse("", "19", "").errors)
        assertEquals(setOf(SongDetails.Field.Bpm), SongDetails.parse("", "301", "").errors)
        assertEquals(setOf(SongDetails.Field.Bpm), SongDetails.parse("", "72.5", "").errors)
        assertEquals(setOf(SongDetails.Field.TimeSignature), SongDetails.parse("", "", "4/3").errors)
        assertEquals(setOf(SongDetails.Field.TimeSignature), SongDetails.parse("", "", "17/8").errors)
        assertFalse(SongDetails.parse("X", "0", "a").isValid)
        assertEquals(3, SongDetails.parse("X", "0", "a").errors.size)
    }

    @Test
    fun `setlist versao 2 guarda tom bpm e compasso`() {
        val song = MultitrackSession("s", "Abertura", details = SongDetails("Ab", 75, "4/4"))
        val decoded = SetlistCodec.decode(SetlistCodec.encode(Setlist(listOf(song), "s")))
        assertEquals(SongDetails("Ab", 75, "4/4"), decoded.songs[0].details)
    }

    @Test
    fun `setlist versao 1 continua abrindo com detalhes vazios`() {
        val v1 = """{"version": 1, "currentId": "a", "nextId": null, "songs": [{"id": "a", "name": "Velha", "tracks": []}]}"""
        val decoded = SetlistCodec.decode(v1)
        assertEquals("Velha", decoded.songs[0].name)
        assertEquals(SongDetails(), decoded.songs[0].details)
    }

    @Test
    fun `iniciais e cor dos cards`() {
        assertEquals("GS", songInitials("Grande é o Senhor"))
        assertEquals("LA", songInitials("Longo A"))
        assertEquals("CB", songInitials("Clicks B + C"))
        assertEquals("AB", songInitials("Abertura"))
        assertEquals("V", songInitials("V"))
        assertEquals("♪", songInitials(null))
        assertEquals("♪", songInitials("  "))
        assertEquals("H1", songInitials("Hino 1"))
        val index = songColorIndex("uuid-qualquer", 8)
        assertTrue(index in 0 until 8)
        assertEquals(index, songColorIndex("uuid-qualquer", 8))  // Sempre a mesma cor.
    }
}
