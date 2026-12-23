package com.matheus.trakvion.analysis

import com.matheus.trakvion.session.Section
import com.matheus.trakvion.session.SectionKind
import kotlin.math.abs

/**
 * Comparação das seções sugeridas (antes de qualquer correção) com as marcações manuais de uma música, para medir a
 * precisão da análise (desktop/analyzer/AVALIACAO.md). Só conta o que a timeline do Trakvion tem: o início de cada
 * seção (o fim é o início da seguinte) e o tipo. Nome livre (Custom) entra nas fronteiras, mas não no acerto de tipo.
 */
object AnalysisEvaluation {

    /** Fronteiras no primeiro meio segundo não contam (o começo da música é trivial). */
    const val IGNORE_START_MS = 500L

    data class SectionCheck(
        val manual: Section,
        /** Sugestão que começa mais perto do início manual. */
        val nearest: SectionSuggestion?,
        /** Início sugerido − início manual (ms); positivo = a IA marcou depois. */
        val startErrorMs: Long?,
        /** Tipo que a IA deu à maior parte do trecho manual. */
        val predictedKind: SectionKind?,
        /** Nulo para nome livre (não dá para comparar o tipo). */
        val kindCorrect: Boolean?,
    )

    data class SongResult(
        val manualCount: Int,
        val suggestedCount: Int,
        /** Fronteiras a ±0,5 s: acertos (pares 1 para 1), e as contagens para precisão e cobertura. */
        val hits05: Int,
        val hits3: Int,
        val manualBoundaries: Int,
        val suggestedBoundaries: Int,
        /** Fração do tempo (fora de nome livre) em que o tipo sugerido é igual ao manual. */
        val kindAccuracyByTime: Double?,
        val sections: List<SectionCheck>,
    ) {
        fun recall(hits: Int) = if (manualBoundaries == 0) null else hits.toDouble() / manualBoundaries
        fun precision(hits: Int) = if (suggestedBoundaries == 0) null else hits.toDouble() / suggestedBoundaries
    }

    fun evaluate(manualSections: List<Section>, suggestions: List<SectionSuggestion>, durationMs: Long): SongResult {
        val manual = manualSections.sortedBy { it.startMs }
        val suggested = suggestions.sortedBy { it.startMs }
        val end = maxOf(durationMs, suggested.lastOrNull()?.endMs ?: 0L, (manual.lastOrNull()?.startMs ?: 0L) + 1)
        val manualStarts = manual.map { it.startMs }.filter { it >= IGNORE_START_MS }
        val suggestedStarts = suggested.map { it.startMs }.filter { it >= IGNORE_START_MS }

        val spans = manual.mapIndexed { i, s -> s to (s.startMs until (manual.getOrNull(i + 1)?.startMs ?: end)) }
        var comparable = 0L
        var correct = 0L
        val checks = spans.map { (section, span) ->
            val nearest = suggested.minByOrNull { abs(it.startMs - section.startMs) }
            val overlap = suggested.groupBy { it.kind }.mapValues { (_, list) -> list.sumOf { overlap(span, it.startMs until it.endMs) } }
            val predicted = overlap.filterValues { it > 0 }.maxByOrNull { it.value }?.key
            val kindCorrect = if (section.kind == SectionKind.Custom) null else predicted == section.kind
            if (section.kind != SectionKind.Custom) {
                comparable += span.last + 1 - span.first
                correct += suggested.filter { it.kind == section.kind }.sumOf { overlap(span, it.startMs until it.endMs) }
            }
            SectionCheck(section, nearest, nearest?.let { it.startMs - section.startMs }, predicted, kindCorrect)
        }
        return SongResult(
            manualCount = manual.size,
            suggestedCount = suggested.size,
            hits05 = matches(manualStarts, suggestedStarts, 500),
            hits3 = matches(manualStarts, suggestedStarts, 3_000),
            manualBoundaries = manualStarts.size,
            suggestedBoundaries = suggestedStarts.size,
            kindAccuracyByTime = if (comparable > 0) correct.toDouble() / comparable else null,
            sections = checks,
        )
    }

    /**
     * Maior número de pares 1 para 1 a até [toleranceMs] (emparelhamento máximo, como o mir_eval nas fronteiras de
     * seção), por caminhos aumentantes.
     */
    internal fun matches(reference: List<Long>, estimated: List<Long>, toleranceMs: Long): Int {
        val near = reference.map { r -> estimated.indices.filter { abs(r - estimated[it]) <= toleranceMs } }
        val owner = IntArray(estimated.size) { -1 }
        fun augment(r: Int, seen: BooleanArray): Boolean {
            for (e in near[r]) {
                if (seen[e]) continue
                seen[e] = true
                if (owner[e] < 0 || augment(owner[e], seen)) {
                    owner[e] = r
                    return true
                }
            }
            return false
        }
        return reference.indices.count { augment(it, BooleanArray(estimated.size)) }
    }

    private fun overlap(a: LongRange, b: LongRange): Long = maxOf(0L, minOf(a.last, b.last) - maxOf(a.first, b.first) + 1)
}
