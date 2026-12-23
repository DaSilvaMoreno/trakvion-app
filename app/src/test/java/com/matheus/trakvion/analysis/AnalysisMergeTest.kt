package com.matheus.trakvion.analysis

import com.matheus.trakvion.session.Section
import com.matheus.trakvion.session.SectionKind
import com.matheus.trakvion.session.SectionSource
import com.matheus.trakvion.session.SongDetails
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AnalysisMergeTest {

    private fun suggestion(kind: SectionKind, start: Long, end: Long) = SectionSuggestion(kind, start, end, 0.5f, "x")

    @Test
    fun `manuais ficam, analise anterior sai e sugestao em cima de manual nao entra`() {
        val sections = listOf(
            Section("m1", SectionKind.Intro, 0),
            Section("a1", SectionKind.Verse, 12_000, number = 1, source = SectionSource.Analysis, confidence = 0.4f),
            Section("m2", SectionKind.Custom, 61_000, customName = "Tag"),
        )
        val chosen = listOf(
            suggestion(SectionKind.Intro, 1_500, 9_000),     // 1,5 s do manual: conflito
            suggestion(SectionKind.Verse, 9_000, 40_000),
            suggestion(SectionKind.Chorus, 40_000, 60_000),
            suggestion(SectionKind.Outro, 60_000, 70_000),   // 1 s da Tag manual: conflito
        )
        assertEquals(setOf(0, 3), AnalysisMerge.conflicts(sections, chosen))
        var n = 0
        val merged = AnalysisMerge.merge(sections, chosen) { "n${n++}" }
        assertEquals(listOf("m1", "n0", "n1", "m2"), merged.map { it.id })
        assertEquals(listOf(9_000L, 40_000L), merged.filter { it.source == SectionSource.Analysis }.map { it.startMs })
        assertEquals(40_000L, merged[1].endMs)
    }

    @Test
    fun `tempo aplicado so com batidas e BPM valido`() {
        val base = StructureAnalysis(null, null, emptyList(), emptyList(), null, emptyList(), emptyList())
        assertNull(AnalysisMerge.tempoDetails(SongDetails(), base))
        val details = AnalysisMerge.tempoDetails(
            SongDetails(key = "C", timeSignature = "6/8"),
            base.copy(bpm = 73, exactBpm = 72.8, beatsMs = listOf(400, 1224), downbeatsMs = listOf(1224), beatsPerBar = 3),
        )!!
        assertEquals(73, details.bpm)
        assertEquals("3/4", details.timeSignature)
        assertEquals("C", details.key)
        assertEquals(72.8, details.beatGrid!!.bpm, 0.0)
        assertEquals(1224.0, details.beatGrid!!.phaseMs, 0.0)
    }
}
