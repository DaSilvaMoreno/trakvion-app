package com.matheus.trakvion.analysis

import com.matheus.trakvion.session.Section
import com.matheus.trakvion.session.SectionKind

/**
 * Estado da revisão (a tela só mostra e repassa os toques): cada sugestão, se entra, e as correções do usuário.
 * Início e fim são fronteiras: mover o início de uma seção move junto o fim da anterior quando as duas se
 * encostavam (e o fim, o início da seguinte), para a timeline não ganhar buracos nem sobreposições.
 */
data class AnalysisReview(val items: List<SectionSuggestion>, val selected: List<Boolean>) {

    /** Índices que batem com um marcador manual (não entram de jeito nenhum; ver [AnalysisMerge.conflicts]). */
    fun conflicts(sections: List<Section>): Set<Int> = AnalysisMerge.conflicts(sections, items)

    /** O que vai para [AnalysisMerge.merge]: as marcadas, sem as que batem com um manual. */
    fun chosen(sections: List<Section>): List<SectionSuggestion> {
        val skip = conflicts(sections)
        return items.filterIndexed { i, _ -> selected[i] && i !in skip }
    }

    fun select(index: Int, on: Boolean) = copy(selected = selected.toMutableList().also { it[index] = on })

    /** Tipo ou nome livre; nome inválido não muda nada. Verso sem número recebe o próximo da revisão. */
    fun rename(index: Int, kind: SectionKind, number: Int? = null, customName: String? = null): AnalysisReview {
        val old = items[index]
        val updated = when (kind) {
            SectionKind.Verse -> old.copy(kind = kind, number = number ?: old.number.takeIf { old.kind == SectionKind.Verse }
                ?: nextVerseNumber(), customName = null)
            SectionKind.Custom -> {
                val name = Section.validCustomName(customName.orEmpty()) ?: return this
                old.copy(kind = kind, number = null, customName = name)
            }
            else -> old.copy(kind = kind, number = null, customName = null)
        }
        return replace(index, updated)
    }

    /**
     * Novo início, limitado a [MIN_SECTION_MS] do início da anterior e do próprio fim. Se a anterior terminava
     * onde esta começava, o fim dela acompanha.
     */
    fun setStart(index: Int, startMs: Long): AnalysisReview {
        val item = items[index]
        val previous = items.getOrNull(index - 1)
        val low = previous?.let { it.startMs + MIN_SECTION_MS } ?: 0L
        val high = item.endMs - MIN_SECTION_MS
        if (high < low) return this
        val start = startMs.coerceIn(low, high)
        if (start == item.startMs) return this
        var review = replace(index, item.copy(startMs = start))
        if (previous != null && previous.endMs == item.startMs) review = review.replace(index - 1, previous.copy(endMs = start))
        return review
    }

    /**
     * Novo fim, limitado a [MIN_SECTION_MS] do próprio início e do fim da seguinte (ou a [durationMs] na última).
     * Se a seguinte começava onde esta terminava, o início dela acompanha.
     */
    fun setEnd(index: Int, endMs: Long, durationMs: Long): AnalysisReview {
        val item = items[index]
        val next = items.getOrNull(index + 1)
        val low = item.startMs + MIN_SECTION_MS
        val high = next?.let { it.endMs - MIN_SECTION_MS } ?: maxOf(durationMs, item.endMs)
        if (high < low) return this
        val end = endMs.coerceIn(low, high)
        if (end == item.endMs) return this
        var review = replace(index, item.copy(endMs = end))
        if (next != null && next.startMs == item.endMs) review = review.replace(index + 1, next.copy(startMs = end))
        return review
    }

    private fun replace(index: Int, item: SectionSuggestion) =
        copy(items = items.toMutableList().also { it[index] = item.copy(edited = true) })

    fun nextVerseNumber() = (items.filter { it.kind == SectionKind.Verse }.mapNotNull { it.number }.maxOrNull() ?: 0) + 1

    companion object {
        /** Seção mais curta que a revisão deixa criar. */
        const val MIN_SECTION_MS = 1_000L

        /** Começo da revisão: tudo marcado, menos o que bate com um marcador manual. */
        fun of(analysis: StructureAnalysis, sections: List<Section>): AnalysisReview {
            val conflicts = AnalysisMerge.conflicts(sections, analysis.sections)
            return AnalysisReview(analysis.sections, analysis.sections.indices.map { it !in conflicts })
        }

        /**
         * Tempo digitado na revisão: "1:05,3", "1:05.3", "1:05", "65" ou "1:02:05". Nulo se não der para ler.
         */
        fun parseClock(text: String): Long? {
            val parts = text.trim().replace(',', '.').split(':')
            if (parts.isEmpty() || parts.size > 3 || parts.any { it.isBlank() }) return null
            val seconds = parts.last().toDoubleOrNull()?.takeIf { it >= 0 && (parts.size == 1 || it < 60) } ?: return null
            val whole = parts.dropLast(1).map { it.toLongOrNull()?.takeIf { n -> n >= 0 } ?: return null }
            if (whole.size == 2 && whole[1] >= 60) return null
            val minutes = whole.fold(0L) { acc, n -> acc * 60 + n }
            return minutes * 60_000 + Math.round(seconds * 1000)
        }
    }
}
