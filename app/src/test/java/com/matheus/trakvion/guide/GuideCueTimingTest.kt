package com.matheus.trakvion.guide

import com.matheus.trakvion.analysis.AnalysisMerge
import com.matheus.trakvion.session.BeatGrid
import com.matheus.trakvion.session.Section
import com.matheus.trakvion.session.SectionKind
import com.matheus.trakvion.session.SectionSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideCueTimingTest {

    private fun cue(kind: SectionKind, startMs: Long, endMs: Long, number: Int? = null) =
        GuideCue(kind, startMs, endMs, kind.name, 0.8f, number)

    // 120 BPM em 4/4: compasso de 2 s, 1º tempo em 0,5 s.
    private val downbeats = GuideCueTiming.Reference.Downbeats((0 until 60).map { 500L + it * 2_000L })

    @Test
    fun `com tempos fortes, a parte comeca no primeiro depois do anuncio`() {
        val s = GuideCueTiming.suggestions(
            listOf(cue(SectionKind.Intro, 0, 400), cue(SectionKind.Verse, 9_000, 9_600), cue(SectionKind.Chorus, 30_000, 30_550)),
            durationMs = 60_000, reference = downbeats,
        )
        assertEquals(listOf(500L, 10_500L, 30_500L), s.map { it.startMs })  // 30 550 - 150 ms de folga ≤ 30 500
        assertEquals(listOf(10_500L, 30_500L, 60_000L), s.map { it.endMs })
        assertTrue(s.none { it.heuristic })
        assertEquals(listOf(null, 1, null), s.map { it.number })
        assertEquals("Verse", s[1].modelLabel)
    }

    @Test
    fun `so com a grade, a primeira batida, marcada como estimada`() {
        val grid = GuideCueTiming.Reference.Grid(BeatGrid(bpm = 120.0, phaseMs = 250.0, forBpm = 120))
        val s = GuideCueTiming.suggestions(listOf(cue(SectionKind.Chorus, 9_000, 9_800)), 60_000, grid)
        assertEquals(9_750L, s.single().startMs)  // batidas a cada 500 ms a partir de 250; fala até 9 800 (- 150 de folga)
        assertTrue(s.single().heuristic)
    }

    @Test
    fun `sem referencia, o fim da fala`() {
        val s = GuideCueTiming.suggestions(listOf(cue(SectionKind.Bridge, 9_000, 9_800)), 60_000, GuideCueTiming.Reference.None)
        assertEquals(9_800L, s.single().startMs)
        assertTrue(s.single().heuristic)
    }

    @Test
    fun `numeracao dos versos sem numero falado segue a ordem`() {
        val s = GuideCueTiming.suggestions(
            listOf(
                cue(SectionKind.Verse, 1_000, 1_400), cue(SectionKind.Verse, 10_000, 10_400),  // mesmo verso, repetido
                cue(SectionKind.Chorus, 20_000, 20_400), cue(SectionKind.Verse, 30_000, 30_400),
                cue(SectionKind.Verse, 40_000, 40_400, number = 5),
            ),
            60_000, downbeats,
        )
        assertEquals(listOf(1, 1, null, 2, 5), s.map { it.number })
    }

    @Test
    fun `anuncios colados viram uma secao e o que passa do fim cai`() {
        val s = GuideCueTiming.suggestions(
            listOf(cue(SectionKind.Chorus, 9_000, 9_600), cue(SectionKind.Bridge, 9_700, 10_000), cue(SectionKind.Outro, 59_500, 59_900)),
            durationMs = 59_000, reference = downbeats,
        )
        assertEquals(listOf(SectionKind.Chorus), s.map { it.kind })
        assertEquals(59_000L, s.single().endMs)
    }

    @Test
    fun `sem tempo forte depois do anuncio, nao sugere`() {
        assertNull(GuideCueTiming.start(200_000, downbeats))
    }

    @Test
    fun `do texto a revisao, sem mexer na marcacao manual`() {
        val words = listOf(
            GuideWord("Verso", 9_000, 9_400), GuideWord("um", 9_400, 9_700),
            GuideWord("Refrão", 29_800, 30_300), GuideWord("Tag", 49_000, 49_300),
        )
        val suggestions = GuideCueTiming.suggestions(GuideCueParser.parse(words), 60_000, downbeats)
        assertEquals(listOf(10_500L, 30_500L, 50_500L), suggestions.map { it.startMs })
        assertEquals("Tag", suggestions[2].customName)
        val manual = Section("m", SectionKind.Bridge, 30_000)
        assertEquals(setOf(1), AnalysisMerge.conflicts(listOf(manual), suggestions))
        val merged = AnalysisMerge.merge(listOf(manual), suggestions)
        assertEquals(manual, merged.single { it.id == "m" })
        assertFalse(merged.any { it.kind == SectionKind.Chorus })
        assertEquals(listOf(SectionSource.Analysis, SectionSource.Manual, SectionSource.Analysis), merged.map { it.source })
    }
}
