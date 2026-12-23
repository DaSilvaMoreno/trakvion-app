package com.matheus.trakvion.analysis

import com.matheus.trakvion.session.BeatGrid
import com.matheus.trakvion.session.Section
import com.matheus.trakvion.session.SectionSource
import com.matheus.trakvion.session.SongDetails
import java.util.UUID
import kotlin.math.abs

/**
 * Como a revisão vira marcadores: as seções manuais nunca mudam; as que vieram de uma análise anterior são
 * trocadas pelas escolhidas agora (de qualquer origem: análise ou voz guia); uma sugestão que começa perto de um
 * marcador manual não entra (o manual vale).
 * Sugestão corrigida na revisão entra como manual: uma análise seguinte não a troca.
 */
object AnalysisMerge {
    /** Distância (ms) abaixo da qual uma sugestão é considerada a mesma seção de um marcador manual. */
    const val CONFLICT_MS = 2_000L

    /** Índices das [suggestions] que batem com um marcador manual de [sections]. */
    fun conflicts(sections: List<Section>, suggestions: List<SectionSuggestion>): Set<Int> {
        val manual = sections.filter { it.source == SectionSource.Manual }
        return suggestions.indices.filterTo(mutableSetOf()) { i ->
            manual.any { abs(it.startMs - suggestions[i].startMs) < CONFLICT_MS }
        }
    }

    /** [source]: de onde vieram as sugestões (análise de estrutura ou voz guia); as corrigidas entram como manuais. */
    fun merge(
        sections: List<Section>,
        chosen: List<SectionSuggestion>,
        source: SectionSource = SectionSource.Analysis,
        newId: () -> String = { UUID.randomUUID().toString() },
    ): List<Section> {
        val manual = sections.filter { it.source == SectionSource.Manual }
        val skip = conflicts(sections, chosen)
        val added = chosen.filterIndexed { i, _ -> i !in skip }.map {
            Section(
                id = newId(), kind = it.kind, startMs = it.startMs, number = it.number, customName = it.customName,
                endMs = it.endMs,
                source = if (it.edited) SectionSource.Manual else source,
                confidence = it.confidence.takeUnless { _ -> it.edited },
            )
        }
        return (manual + added).sortedBy { it.startMs }
    }

    /**
     * BPM, compasso e grade do metrônomo medidos: BPM mais comum, grade no BPM exato (mediana dos intervalos) com
     * fase no primeiro tempo forte. Nulo sem batidas. A grade do Trakvion é de andamento fixo: em música com
     * variação de andamento, o metrônomo pode se afastar das batidas achadas.
     */
    fun tempoDetails(details: SongDetails, analysis: StructureAnalysis): SongDetails? {
        val bpm = analysis.bpm?.takeIf { it in SongDetails.MIN_BPM..SongDetails.MAX_BPM } ?: return null
        val exact = analysis.exactBpm ?: return null
        val phase = (analysis.downbeatsMs.firstOrNull() ?: analysis.beatsMs.firstOrNull() ?: return null).toDouble()
        return details.copy(
            bpm = bpm,
            timeSignature = analysis.beatsPerBar?.let { "$it/4" } ?: details.timeSignature,
            beatGrid = BeatGrid(bpm = exact, phaseMs = phase, forBpm = bpm, meterChecked = true),
        )
    }
}
