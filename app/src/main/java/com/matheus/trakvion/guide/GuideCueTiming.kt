package com.matheus.trakvion.guide

import com.matheus.trakvion.analysis.SectionSuggestion
import com.matheus.trakvion.session.BeatGrid
import com.matheus.trakvion.session.SectionKind
import kotlin.math.ceil

/**
 * Dos anúncios da voz guia ([GuideCue]) às seções sugeridas para a revisão. A voz anuncia a parte **antes** dela
 * começar (meio a um compasso, conforme a produtora), então o início é o primeiro ponto de referência depois do fim
 * da fala, com uma pequena folga [TOLERANCE_MS] para anúncios que terminam em cima do tempo:
 *  - [Reference.Downbeats]: tempos fortes medidos (ex.: de uma análise de estrutura): o 1º tempo forte. É o preciso;
 *  - [Reference.Grid]: só a grade do metrônomo (a fase é uma batida qualquer, não o 1º tempo): a 1ª batida;
 *  - [Reference.None]: o fim da fala.
 * Nos dois últimos o início é estimado ([SectionSuggestion.heuristic] = true): a revisão mostra e o usuário ajusta.
 * O fim de cada seção é o início da seguinte (a última vai até [durationMs]), como na timeline.
 */
object GuideCueTiming {

    const val TOLERANCE_MS = 150L

    /** Seção mais curta que sai daqui (anúncios colados viram uma só: fica o primeiro). */
    const val MIN_SECTION_MS = 1_000L

    sealed interface Reference {
        data class Downbeats(val downbeatsMs: List<Long>) : Reference
        data class Grid(val grid: BeatGrid) : Reference
        data object None : Reference
    }

    fun suggestions(cues: List<GuideCue>, durationMs: Long, reference: Reference): List<SectionSuggestion> {
        val starts = cues.sortedBy { it.startMs }.mapNotNull { cue -> start(cue.endMs, reference)?.let { cue to it } }
            .filter { (_, start) -> start < durationMs }
        val kept = starts.fold(mutableListOf<Pair<GuideCue, Long>>()) { acc, item ->
            if (acc.isEmpty() || item.second - acc.last().second >= MIN_SECTION_MS) acc += item
            acc
        }
        var verses = 0
        return kept.mapIndexed { i, (cue, start) ->
            // Sem número falado: o próximo verso, ou o mesmo se o anúncio anterior também era verso (a guia repete
            // "Verso" a cada metade da estrofe).
            val previousVerse = kept.getOrNull(i - 1)?.first?.kind == SectionKind.Verse
            val number = if (cue.kind == SectionKind.Verse) {
                (cue.number ?: if (previousVerse && verses > 0) verses else verses + 1).also { verses = maxOf(verses, it) }
            } else {
                null
            }
            SectionSuggestion(
                kind = cue.kind,
                startMs = start,
                endMs = kept.getOrNull(i + 1)?.second ?: durationMs,
                confidence = cue.probability.coerceIn(0f, 1f),
                modelLabel = cue.text,
                number = number,
                heuristic = reference !is Reference.Downbeats,
                customName = cue.customName,
            )
        }
    }

    /** Início da parte anunciada até [cueEndMs]; nulo se não há tempo forte depois dele. */
    internal fun start(cueEndMs: Long, reference: Reference): Long? {
        val from = (cueEndMs - TOLERANCE_MS).coerceAtLeast(0)
        return when (reference) {
            is Reference.Downbeats -> reference.downbeatsMs.sorted().firstOrNull { it >= from }
            is Reference.Grid -> {
                val g = reference.grid
                if (g.bpm <= 0) return from
                val k = ceil((from - g.phaseMs) / g.periodMs)
                Math.round(g.phaseMs + k * g.periodMs).coerceAtLeast(0)
            }
            Reference.None -> cueEndMs
        }
    }
}
