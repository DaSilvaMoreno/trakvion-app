package com.matheus.trakvion.ui.session

import com.matheus.trakvion.audio.AudioFormat
import com.matheus.trakvion.session.SessionTrack
import com.matheus.trakvion.session.TrackValidation
import org.junit.Assert.assertEquals
import org.junit.Test

class SongTasksTest {

    private fun track(id: String, uri: String, name: String) = SessionTrack(
        id = id, sourceUri = uri, displayName = "$name.wav", format = AudioFormat.WAV, validation = TrackValidation.Decodable,
    )

    private val tracks = listOf(
        track("g", "content://t/guia", "Guia"),
        track("s1", "file:///stems/mix-drums.wav", "Bateria"),
        track("s2", "file:///stems/mix-bass.wav", "Baixo"),
        track("p", "content://t/piano", "Piano"),
    )
    private val originalOf: (String) -> String? = { uri -> if (uri.startsWith("file:///stems/")) "mix" else null }

    private fun candidates(task: SongTask, list: List<SessionTrack> = tracks) =
        songTaskCandidates(task, list, originalOf) { "Stems: $it" }

    @Test
    fun `separar oferece so as faixas que nao sao stems e marca so quando e a unica`() {
        assertEquals(listOf("g" to false, "p" to false), candidates(SongTask.Separate).map { it.trackId to it.preselected })
        assertEquals(listOf("g" to true), candidates(SongTask.Separate, tracks.take(3)).map { it.trackId to it.preselected })
    }

    @Test
    fun `analisar junta os stems numa entrada e marca tudo`() {
        val c = candidates(SongTask.Analyze)
        assertEquals(listOf("g", "s1", "p"), c.map { it.trackId })
        assertEquals("Stems: Bateria, Baixo", c[1].label)
        assertEquals(true, c.all { it.preselected })
    }

    @Test
    fun `voz guia oferece todas as faixas`() {
        assertEquals(listOf("g", "s1", "s2", "p"), candidates(SongTask.Guide).map { it.trackId })
    }
}
