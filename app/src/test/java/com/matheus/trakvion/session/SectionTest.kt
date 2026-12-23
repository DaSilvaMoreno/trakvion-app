package com.matheus.trakvion.session

import com.matheus.trakvion.setlist.Setlist
import com.matheus.trakvion.setlist.SetlistCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SectionTest {

    private fun s(id: String, kind: SectionKind, ms: Long, number: Int? = null, name: String? = null) =
        Section(id, kind, ms, number, name)

    @Test
    fun `siglas em portugues`() {
        assertEquals(
            listOf("I", "V2", "PR", "R", "P", "Inst", "F", "Tag"),
            listOf(
                s("a", SectionKind.Intro, 0),
                s("b", SectionKind.Verse, 0, number = 2),
                s("c", SectionKind.PreChorus, 0),
                s("d", SectionKind.Chorus, 0),
                s("e", SectionKind.Bridge, 0),
                s("f", SectionKind.Instrumental, 0),
                s("g", SectionKind.Outro, 0),
                s("h", SectionKind.Custom, 0, name = "Tag"),
            ).map { it.shortLabel },
        )
        assertEquals("Ence", s("x", SectionKind.Custom, 0, name = "Encerramento").shortLabel)
    }

    @Test
    fun `numero do proximo verso`() {
        assertEquals(1, emptyList<Section>().nextVerseNumber())
        assertEquals(3, listOf(s("a", SectionKind.Verse, 0, 1), s("b", SectionKind.Chorus, 5), s("c", SectionKind.Verse, 9, 2)).nextVerseNumber())
    }

    @Test
    fun `secao em cada posicao`() {
        val list = listOf(s("i", SectionKind.Intro, 1_000), s("v", SectionKind.Verse, 5_000, 1))
        assertNull(list.sectionAt(999))
        assertEquals("i", list.sectionAt(1_000)?.id)
        assertEquals("i", list.sectionAt(4_999)?.id)
        assertEquals("v", list.sectionAt(60_000)?.id)
    }

    @Test
    fun `nome livre validado`() {
        assertEquals("Tag", Section.validCustomName("  Tag "))
        assertNull(Section.validCustomName("   "))
        assertNull(Section.validCustomName("treze letras!"))
    }

    @Test
    fun `musica mantem as secoes em ordem`() {
        val song = MultitrackSession("m")
            .withSectionAdded(s("b", SectionKind.Chorus, 9_000))
            .withSectionAdded(s("a", SectionKind.Intro, 0))
            .withSectionUpdated("a") { it.copy(startMs = 10_000) }
        assertEquals(listOf("b", "a"), song.sections.map { it.id })
        assertEquals(listOf("b"), song.withoutSection("a").sections.map { it.id })
    }

    @Test
    fun `setlist versao 3 guarda as secoes e abre a versao 2 sem secoes`() {
        val song = MultitrackSession(
            "m", "Abertura",
            sections = listOf(s("i", SectionKind.Intro, 0), s("v", SectionKind.Verse, 12_500, 1), s("t", SectionKind.Custom, 60_000, name = "Tag")),
        )
        val decoded = SetlistCodec.decode(SetlistCodec.encode(Setlist(listOf(song), "m")))
        assertEquals(song.sections, decoded.songs[0].sections)

        val v2 = """{"version": 2, "currentId": "a", "nextId": null, "songs": [{"id": "a", "name": "X", "tracks": [], "key": "C", "bpm": 70, "timeSignature": "4/4"}]}"""
        assertEquals(emptyList<Section>(), SetlistCodec.decode(v2).songs[0].sections)
    }

    @Test
    fun `versao 12 guarda fim, origem e confianca da analise e abre secoes antigas como manuais`() {
        val song = MultitrackSession(
            "m", "Abertura",
            sections = listOf(
                s("i", SectionKind.Intro, 0),
                Section("r", SectionKind.Chorus, 30_000, endMs = 52_400, source = SectionSource.Analysis, confidence = 0.75f),
                Section("q", SectionKind.Break, 52_400, source = SectionSource.Analysis, confidence = 0.4f),
                s("x", SectionKind.Interlude, 70_000), s("y", SectionKind.Solo, 80_000),
            ),
        )
        val decoded = SetlistCodec.decode(SetlistCodec.encode(Setlist(listOf(song), "m")))
        assertEquals(song.sections, decoded.songs[0].sections)
        assertEquals(listOf("I", "R", "B", "It", "S"), decoded.songs[0].sections.map { it.shortLabel })

        val v11 = """{"version": 11, "currentId": "a", "nextId": null, "songs": [{"id": "a", "name": "X", "tracks": [],""" +
            """ "sections": [{"id": "v", "kind": "Verse", "startMs": 1000, "number": 1, "customName": null}]}]}"""
        val old = SetlistCodec.decode(v11).songs[0].sections.single()
        assertEquals(SectionSource.Manual, old.source)
        assertNull(old.endMs)
        assertNull(old.confidence)
    }

    @Test
    fun `trecho do loop vai ate a secao seguinte ou ao fim da musica`() {
        val sections = listOf(
            Section("b", SectionKind.Verse, 4_000, number = 1),
            Section("a", SectionKind.Intro, 0),
            Section("c", SectionKind.Outro, 9_500),
        )
        assertEquals(0L to 4_000L, sections.loopRange("a", 10_000))
        assertEquals(4_000L to 9_500L, sections.loopRange("b", 10_000))
        assertEquals(9_500L to 12_000L, sections.loopRange("c", 12_000))  // Última: até o fim.
        assertNull(sections.loopRange("c", 10_000))  // 0,5 s: abaixo do mínimo de 1 s.
        assertNull(sections.loopRange("inexistente", 10_000))
    }

    @Test
    fun `salto com BPM chega na mesma fase da batida da saida`() {
        // Caso medido no Longo B (click a cada 0,5 s): fim do Verso 1 em 35,345 s → Intro em 8,078 s.
        // No marcador, o intervalo entre clicks viraria 767 ms; com a fase mantida, chega 233 ms antes.
        assertEquals(7_845L, jumpLandingMs(35_345, 8_078, 300_000, 120))
        assertEquals(0L, (35_345L - jumpLandingMs(35_345, 8_078, 300_000, 120)) % 500)
        assertEquals(8_078L, jumpLandingMs(35_345, 8_078, 300_000, null))  // Sem BPM: no marcador.
        assertEquals(9_500L, jumpLandingMs(1_000, 9_900, 10_000, 120))  // Nunca no fim da música.
        assertEquals(571L, jumpLandingMs(10_000, 0, 10_000, 70))  // Nem antes do começo.
    }

    @Test
    fun `secao do loop e achada pelo fim do trecho`() {
        val sections = listOf(
            Section("a", SectionKind.Intro, 0),
            Section("b", SectionKind.Verse, 4_000, number = 1),
            Section("c", SectionKind.Outro, 9_500),
        )
        assertEquals("a", sections.sectionEndingAt(4_000, 12_000)?.id)
        assertEquals("b", sections.sectionEndingAt(9_500, 12_000)?.id)
        assertEquals("c", sections.sectionEndingAt(12_000, 12_000)?.id)  // Última: até o fim.
        assertNull(sections.sectionEndingAt(5_000, 12_000))
    }
}
