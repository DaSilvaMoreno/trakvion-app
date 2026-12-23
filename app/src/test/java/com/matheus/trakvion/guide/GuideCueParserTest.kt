package com.matheus.trakvion.guide

import com.matheus.trakvion.session.SectionKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideCueParserTest {

    /** Palavras de uma fala, a partir de [startMs], 300 ms cada, coladas. */
    private fun say(startMs: Long, text: String, probability: Float = 0.9f): List<GuideWord> =
        text.split(' ').mapIndexed { i, w -> GuideWord(w, startMs + i * 300L, startMs + i * 300L + 280, probability) }

    private fun kinds(words: List<GuideWord>) = GuideCueParser.parse(words).map { it.kind }

    @Test
    fun `termos em portugues e ingles`() {
        val words = say(1_000, "Intro") + say(10_000, "Verso") + say(20_000, "Pré-refrão") + say(30_000, "Refrão") +
            say(40_000, "Ponte") + say(50_000, "Solo") + say(60_000, "Instrumental") + say(70_000, "Interlúdio") +
            say(80_000, "Quebra") + say(90_000, "Final") + say(100_000, "Chorus") + say(110_000, "Bridge") +
            say(120_000, "Pre-chorus") + say(130_000, "Ending") + say(140_000, "Outro")
        assertEquals(
            listOf(
                SectionKind.Intro, SectionKind.Verse, SectionKind.PreChorus, SectionKind.Chorus, SectionKind.Bridge,
                SectionKind.Solo, SectionKind.Instrumental, SectionKind.Interlude, SectionKind.Break, SectionKind.Outro,
                SectionKind.Chorus, SectionKind.Bridge, SectionKind.PreChorus, SectionKind.Outro, SectionKind.Outro,
            ),
            kinds(words),
        )
    }

    @Test
    fun `numero do verso por extenso, digito, ordinal e colado`() {
        val cues = GuideCueParser.parse(
            say(1_000, "Verso dois") + say(10_000, "Verse 3") + say(20_000, "segundo verso") +
                say(30_000, "Verso4.") + say(40_000, "Verse one"),
        )
        assertEquals(listOf(2, 3, 2, 4, 1), cues.map { it.number })
        assertEquals(20_000L, cues[2].startMs)  // o ordinal faz parte do anúncio
        assertEquals("Verso dois", cues[0].text)
    }

    @Test
    fun `contagem depois do anuncio nao vira numero`() {
        val cues = GuideCueParser.parse(say(1_000, "Verso, 1, 2, 3, 4") + say(10_000, "Verse one two three four"))
        assertEquals(listOf(null, null), cues.map { it.number })
        assertTrue(GuideCueParser.parse(say(1_000, "um dois três quatro") + say(5_000, "one two three four")).isEmpty())
    }

    @Test
    fun `final como modificador e como parte`() {
        assertEquals(listOf(SectionKind.Chorus), kinds(say(1_000, "Refrão final")))
        assertEquals(listOf(SectionKind.Chorus), kinds(say(1_000, "Último refrão")))
        assertEquals(listOf(SectionKind.Chorus), kinds(say(1_000, "Last chorus")))
        assertEquals(listOf(SectionKind.Outro), kinds(say(1_000, "Final")))
    }

    @Test
    fun `nome livre para tag, vamp e a capela`() {
        val cues = GuideCueParser.parse(say(1_000, "Tag") + say(10_000, "Vamp") + say(20_000, "A capela"))
        assertEquals(listOf("Tag", "Vamp", "A capela"), cues.map { it.customName })
        assertTrue(cues.all { it.kind == SectionKind.Custom })
    }

    @Test
    fun `sequencia como veio da guia real (Pode Morar Aqui)`() {
        // Texto do Whisper base num trecho de fala da guia: palavra colada no número da contagem.
        val cues = GuideCueParser.parse(
            say(0, "verso1 2 3 4verso") + say(30_000, "pré-refrão") + say(60_000, "refrão") +
                say(90_000, "ponte") + say(120_000, "ministração") + say(150_000, "fim."),
        )
        assertEquals(
            listOf(SectionKind.Verse, SectionKind.PreChorus, SectionKind.Chorus, SectionKind.Bridge, SectionKind.Custom,
                SectionKind.Outro),
            cues.map { it.kind },
        )
        // "verso, 1 2 3 4 (contagem), verso" é um anúncio só, sem número.
        assertEquals(null, cues[0].number)
        assertEquals("Ministração", cues[4].customName)
    }

    @Test
    fun `refrao partido pelo reconhecimento e fin`() {
        assertEquals(listOf(SectionKind.Chorus), kinds(say(1_000, "Ei, frão.")))
        assertEquals(listOf(SectionKind.Outro), kinds(say(1_000, "Fin.")))
    }

    @Test
    fun `ignora o que nao e parte`() {
        val words = say(1_000, "Todos") + say(5_000, "Só voz") + say(9_000, "Build") + say(13_000, "Obrigado.") +
            say(17_000, "Legendas pela comunidade Amara.org") + say(25_000, "Hits")
        assertTrue(GuideCueParser.parse(words).isEmpty())
    }

    @Test
    fun `anuncio repetido vira um so, outra parte nao`() {
        val cues = GuideCueParser.parse(say(1_000, "Refrão") + say(2_500, "Refrão") + say(20_000, "Refrão"))
        assertEquals(2, cues.size)
        assertEquals(2_780L, cues[0].endMs)
        assertEquals(listOf(SectionKind.Verse, SectionKind.Verse), kinds(say(1_000, "Verso 1") + say(2_500, "Verso 2")))
    }

    @Test
    fun `duas partes na mesma fala e tempos do anuncio`() {
        val cues = GuideCueParser.parse(say(1_000, "Ponte depois refrão"))
        assertEquals(listOf(SectionKind.Bridge, SectionKind.Chorus), cues.map { it.kind })
        assertEquals(1_000L to 1_280L, cues[0].startMs to cues[0].endMs)
        assertEquals(1_600L to 1_880L, cues[1].startMs to cues[1].endMs)
    }

    @Test
    fun `probabilidade media das palavras do anuncio`() {
        val words = listOf(GuideWord("Verso", 0, 300, 0.8f), GuideWord("dois", 300, 600, 0.4f))
        val cue = GuideCueParser.parse(words).single()
        assertEquals(0.6f, cue.probability, 1e-6f)
        assertNull(cue.customName)
    }

    @Test
    fun `normaliza acento, caixa e pontuacao`() {
        assertEquals("pre refrao", GuideCueParser.normalize("  Pré-Refrão!! "))
        assertEquals("interludio", GuideCueParser.normalize("Interlúdio."))
    }
}
