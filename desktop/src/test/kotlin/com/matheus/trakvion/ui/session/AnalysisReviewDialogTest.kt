package com.matheus.trakvion.ui.session

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import com.matheus.trakvion.analysis.AnalysisMerge
import com.matheus.trakvion.analysis.SectionSuggestion
import com.matheus.trakvion.analysis.StructureAnalysis
import com.matheus.trakvion.session.Section
import com.matheus.trakvion.session.SectionKind
import com.matheus.trakvion.session.SectionSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A tela de revisão de verdade (Compose, sem janela): marcar, corrigir tipo e início, aplicar. */
@OptIn(ExperimentalTestApi::class)
class AnalysisReviewDialogTest {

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
    private val manual = listOf(Section("m", SectionKind.Custom, 49_500, customName = "Tag"))

    @Test
    fun `corrigir tipo e inicio e aplicar sem tocar no manual`() = runComposeUiTest {
        var applied: Pair<List<SectionSuggestion>, Boolean>? = null
        setContent {
            AnalysisReviewDialog(analysis, manual, onApply = { chosen, tempo -> applied = chosen to tempo }, onDismiss = {})
        }
        onNodeWithText("Verso 1").assertExists()
        onNodeWithText("0:50,0–1:00,0 · confiança 60% · já tem marcação manual aqui").assertExists()
        onNodeWithText("3 de 4 seções entram").assertExists()

        // Corrige o refrão: vira ponte e começa em 0:32.
        onNodeWithText("Refrão").performClick()
        onNodeWithText("Corrigir seção: Refrão").assertExists()
        onNodeWithText("Ponte").performClick()
        onNode(hasSetTextAction() and hasText("0:30,0")).performTextReplacement("0:32")
        onNodeWithText("Pronto").performClick()
        onNodeWithText("0:32,0–0:50,0 · corrigida por você").assertExists()
        onNodeWithText("0:10,0–0:32,0 · corrigida por você").assertExists()  // o verso acompanhou

        // Desmarca a intro (a caixa; o nome abre a correção) e aplica.
        onNodeWithText("Intro").assertExists()
        onAllNodes(isToggleable())[1].performClick()  // [0] é o do BPM
        onNodeWithText("2 de 4 seções entram").assertExists()
        onNodeWithText("Aplicar").performClick()

        val (chosen, tempo) = assertNotNull(applied)
        assertEquals(false, tempo)
        assertEquals(listOf(SectionKind.Verse, SectionKind.Bridge), chosen.map { it.kind })
        assertEquals(listOf(10_000L, 32_000L), chosen.map { it.startMs })
        assertTrue(chosen.all { it.edited })

        val merged = AnalysisMerge.merge(manual, chosen)
        assertEquals(manual.single(), merged.single { it.id == "m" })
        assertEquals(listOf(SectionSource.Manual, SectionSource.Manual, SectionSource.Manual), merged.map { it.source })
        assertNull(merged.first { it.kind == SectionKind.Bridge }.confidence)
    }

    @Test
    fun `revisao da voz guia mostra o que foi ouvido e o inicio estimado`() = runComposeUiTest {
        val guide = StructureAnalysis(
            null, null, emptyList(), emptyList(), null, emptyList(),
            listOf(
                SectionSuggestion(SectionKind.Verse, 9_800, 29_700, 0.9f, "Verso.", number = 1, heuristic = true),
                SectionSuggestion(SectionKind.Chorus, 29_700, 60_000, 0.8f, "Ei, frão.", heuristic = true),
            ),
        )
        var applied: List<SectionSuggestion>? = null
        setContent {
            AnalysisReviewDialog(guide, emptyList(), SectionSource.Guide, onApply = { c, _ -> applied = c }, onDismiss = {})
        }
        onNodeWithText("Partes da voz guia").assertExists()
        onNodeWithText("0:09,8–0:29,7 · confiança 90% · início estimado · ouvido: Verso.").assertExists()
        onNodeWithText("0:29,7–1:00,0 · confiança 80% · início estimado · ouvido: Ei, frão.").assertExists()
        onNodeWithText("Usar BPM", substring = true).assertDoesNotExist()  // sem metrônomo na voz guia
        onNodeWithText("Aplicar").performClick()
        assertEquals(guide.sections, applied)
    }

    @Test
    fun `tempo invalido trava o pronto e cancelar descarta`() = runComposeUiTest {
        var applied: List<SectionSuggestion>? = null
        setContent { AnalysisReviewDialog(analysis, emptyList(), onApply = { c, _ -> applied = c }, onDismiss = {}) }
        onNodeWithText("Final").performClick()
        onNode(hasSetTextAction() and hasText("1:00,0")).performTextReplacement("1:7x")
        onNodeWithText("Tempo inválido").assertExists()
        onNodeWithText("Cancelar").performClick()
        onNodeWithText("0:50,0–1:00,0 · confiança 60%").assertExists()
        onNodeWithText("Aplicar").performClick()
        assertEquals(analysis.sections, applied)
    }
}
