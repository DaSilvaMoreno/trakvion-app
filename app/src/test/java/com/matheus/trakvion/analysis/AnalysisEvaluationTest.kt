package com.matheus.trakvion.analysis

import com.matheus.trakvion.session.Section
import com.matheus.trakvion.session.SectionKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AnalysisEvaluationTest {

    private fun s(kind: SectionKind, start: Long, end: Long) = SectionSuggestion(kind, start, end, 0.5f, "x")

    @Test
    fun `fronteiras e tipos contra a marcacao manual`() {
        val manual = listOf(
            Section("1", SectionKind.Intro, 0),
            Section("2", SectionKind.Verse, 10_000, number = 1),
            Section("3", SectionKind.Chorus, 30_000),
            Section("4", SectionKind.Custom, 50_000, customName = "Tag"),
        )
        val suggested = listOf(
            s(SectionKind.Intro, 0, 10_300),          // fronteira a 0,3 s
            s(SectionKind.Verse, 10_300, 32_000),     // refrão marcado 2 s depois
            s(SectionKind.Bridge, 32_000, 45_000),    // tipo errado
            s(SectionKind.Outro, 45_000, 60_000),     // 5 s antes da Tag: fora de 3 s
        )
        val r = AnalysisEvaluation.evaluate(manual, suggested, 60_000)
        assertEquals(3, r.manualBoundaries)  // a de 0 s não conta
        assertEquals(1, r.hits05)
        assertEquals(2, r.hits3)
        assertEquals(2.0 / 3, r.recall(r.hits3)!!, 1e-9)
        assertEquals(2.0 / 3, r.precision(r.hits3)!!, 1e-9)

        assertEquals(listOf(true, true, false, null), r.sections.map { it.kindCorrect })
        assertEquals(SectionKind.Bridge, r.sections[2].predictedKind)
        assertEquals(2_000L, r.sections[2].startErrorMs)
        assertEquals(-5_000L, r.sections[3].startErrorMs)
        // Tempo comparável: 0–50 s (a Tag fica de fora). Certo: intro 10 s + verso 19,7 s (10,3–30 s) + refrão 0 s.
        assertEquals((10_000 + 19_700).toDouble() / 50_000, r.kindAccuracyByTime!!, 1e-9)
    }

    @Test
    fun `cada fronteira casa uma vez so`() {
        assertEquals(1, AnalysisEvaluation.matches(listOf(10_000), listOf(9_800, 10_200), 500))
        assertEquals(2, AnalysisEvaluation.matches(listOf(10_000, 10_600), listOf(10_400, 10_900), 500))
    }

    @Test
    fun `sem marcacao comparavel`() {
        val r = AnalysisEvaluation.evaluate(listOf(Section("1", SectionKind.Custom, 0, customName = "A")), emptyList(), 10_000)
        assertNull(r.kindAccuracyByTime)
        assertNull(r.recall(0))
        assertNull(r.sections.single().nearest)
    }
}
