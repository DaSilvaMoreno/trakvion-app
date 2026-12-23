package com.matheus.trakvion.analysis

import com.matheus.trakvion.session.Section
import com.matheus.trakvion.session.SectionKind
import com.matheus.trakvion.session.SectionSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AnalysisReviewTest {

    private val analysis = StructureAnalysis(
        bpm = 120, exactBpm = 120.0, beatsMs = listOf(500, 1000), downbeatsMs = listOf(500), beatsPerBar = 4,
        modelSegments = emptyList(),
        sections = listOf(
            SectionSuggestion(SectionKind.Intro, 0, 10_000, 0.9f, "intro"),
            SectionSuggestion(SectionKind.Verse, 10_000, 30_000, 0.7f, "verse", number = 1),
            SectionSuggestion(SectionKind.Chorus, 30_000, 50_000, 0.8f, "chorus"),
            SectionSuggestion(SectionKind.Outro, 50_000, 60_000, 0.6f, "outro"),
        ),
    )
    private val manual = listOf(Section("m", SectionKind.Custom, 49_000, customName = "Tag"))

    @Test
    fun `comeca com tudo marcado menos o que bate com manual`() {
        val review = AnalysisReview.of(analysis, manual)
        assertEquals(listOf(true, true, true, false), review.selected)
        assertEquals(setOf(3), review.conflicts(manual))
        assertEquals(3, review.chosen(manual).size)
        // Marcar à força uma em conflito não a faz entrar.
        assertEquals(3, review.select(3, true).chosen(manual).size)
        assertEquals(2, review.select(0, false).chosen(manual).size)
    }

    @Test
    fun `mover o inicio move o fim da anterior e respeita o minimo`() {
        val review = AnalysisReview.of(analysis, emptyList()).setStart(1, 12_000)
        assertEquals(12_000L, review.items[1].startMs)
        assertEquals(12_000L, review.items[0].endMs)
        assertTrue(review.items[0].edited && review.items[1].edited)
        assertFalse(review.items[2].edited)
        // Não passa do próprio fim menos 1 s, nem do início da anterior mais 1 s.
        assertEquals(29_000L, review.setStart(1, 40_000).items[1].startMs)
        assertEquals(1_000L, review.setStart(1, 0).items[1].startMs)
        // A primeira não vai antes do zero.
        assertEquals(0L, AnalysisReview.of(analysis, emptyList()).setStart(0, -5).items[0].startMs)
    }

    @Test
    fun `mover o fim move o inicio da seguinte e a ultima vai ate o fim da musica`() {
        val review = AnalysisReview.of(analysis, emptyList()).setEnd(2, 46_000, 60_000)
        assertEquals(46_000L, review.items[2].endMs)
        assertEquals(46_000L, review.items[3].startMs)
        assertEquals(59_000L, review.setEnd(2, 70_000, 60_000).items[2].endMs)
        assertEquals(60_000L, review.setEnd(3, 90_000, 60_000).items[3].endMs)
        // Sem mudança, nada é marcado como corrigido.
        val same = AnalysisReview.of(analysis, emptyList())
        assertSame(same, same.setEnd(1, 30_000, 60_000))
    }

    @Test
    fun `fronteira separada so move a propria secao`() {
        val gap = analysis.copy(sections = analysis.sections.mapIndexed { i, s -> if (i == 1) s.copy(endMs = 28_000) else s })
        val review = AnalysisReview.of(gap, emptyList()).setEnd(1, 25_000, 60_000)
        assertEquals(25_000L, review.items[1].endMs)
        assertEquals(30_000L, review.items[2].startMs)
    }

    @Test
    fun `corrigir tipo e nome`() {
        val base = AnalysisReview.of(analysis, emptyList())
        val bridge = base.rename(2, SectionKind.Bridge)
        assertEquals(SectionKind.Bridge, bridge.items[2].kind)
        assertTrue(bridge.items[2].edited)
        val verse = base.rename(2, SectionKind.Verse)
        assertEquals(2, verse.items[2].number)  // próximo verso da revisão
        val custom = base.rename(0, SectionKind.Custom, customName = "  Vamp ")
        assertEquals("Vamp", custom.items[0].customName)
        assertNull(custom.items[0].number)
        assertSame(base, base.rename(0, SectionKind.Custom, customName = "nome comprido demais"))
    }

    @Test
    fun `sugestao corrigida entra como manual com o nome`() {
        val review = AnalysisReview.of(analysis, emptyList()).rename(3, SectionKind.Custom, customName = "Tag").setStart(1, 11_000)
        var n = 0
        val merged = AnalysisMerge.merge(emptyList(), review.chosen(emptyList())) { "n${n++}" }
        assertEquals(
            listOf(SectionSource.Manual, SectionSource.Manual, SectionSource.Analysis, SectionSource.Manual),
            merged.map { it.source },
        )
        assertEquals("Tag", merged[3].customName)
        assertNull(merged[3].confidence)
        assertEquals(0.8f, merged[2].confidence)
        assertEquals(11_000L, merged[1].startMs)
    }

    @Test
    fun `sugestao movida para cima de um manual nao entra`() {
        val manualAt20 = listOf(Section("m", SectionKind.Bridge, 20_000))
        val review = AnalysisReview.of(analysis, manualAt20).setStart(2, 21_000)
        assertTrue(2 in review.conflicts(manualAt20))
        val merged = AnalysisMerge.merge(manualAt20, review.chosen(manualAt20))
        assertEquals(manualAt20.single(), merged.single { it.id == "m" })
        assertFalse(merged.any { it.kind == SectionKind.Chorus })
    }

    @Test
    fun `le o tempo digitado`() {
        assertEquals(65_300L, AnalysisReview.parseClock("1:05,3"))
        assertEquals(65_300L, AnalysisReview.parseClock(" 1:05.3 "))
        assertEquals(65_000L, AnalysisReview.parseClock("1:05"))
        assertEquals(65_000L, AnalysisReview.parseClock("65"))
        assertEquals(3_725_000L, AnalysisReview.parseClock("1:02:05"))
        assertNull(AnalysisReview.parseClock(""))
        assertNull(AnalysisReview.parseClock("1:75"))
        assertNull(AnalysisReview.parseClock("a:10"))
        assertNull(AnalysisReview.parseClock("-3"))
        assertNull(AnalysisReview.parseClock("1::5"))
    }
}
