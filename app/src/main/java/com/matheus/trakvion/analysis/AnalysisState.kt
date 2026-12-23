package com.matheus.trakvion.analysis

/** Stems temporários da análise (faixa sem separação anterior): "analise-<faixa>-<stem>.wav", apagados no fim. */
const val ANALYSIS_STEMS_PREFIX = "analise-"

/** Situação da análise de estrutura de uma faixa, para o editor mostrar. */
sealed interface AnalysisState {
    enum class Step { Separating, Analyzing, ReadingGuide }

    /** [progress] de 0 a 1 (só a separação tem progresso; a rede roda de uma vez). [waiting]: a música está tocando. */
    data class Running(val step: Step, val progress: Float, val waiting: Boolean = false) : AnalysisState

    /**
     * Pronta para a revisão. [songId]: a música onde as sugestões entram. [source]: análise de estrutura ou voz guia
     * (a da voz guia só tem seções: sem BPM nem batidas).
     */
    data class Ready(
        val songId: String,
        val analysis: StructureAnalysis,
        val source: com.matheus.trakvion.session.SectionSource = com.matheus.trakvion.session.SectionSource.Analysis,
    ) : AnalysisState

    data class Failed(val reason: String) : AnalysisState
}
