package com.matheus.trakvion.session

/** Tipos de seção, com a sigla mostrada no marcador (siglas em português). */
enum class SectionKind(val abbreviation: String) {
    Intro("I"),
    Verse("V"),
    PreChorus("PR"),
    Chorus("R"),
    Bridge("P"),
    Instrumental("Inst"),
    /** Interlúdio: trecho instrumental curto entre partes cantadas. */
    Interlude("It"),
    Solo("S"),
    /** Break (quebra): parada ou trecho mínimo, quase sem banda. */
    Break("B"),
    Outro("F"),
    /** Nome livre digitado pelo usuário. */
    Custom(""),
}

/**
 * Quem marcou a seção: o usuário, a análise de estrutura por IA ou a leitura da voz guia (sugestões aceitas na
 * revisão). Versões antigas do app leem uma origem desconhecida como manual (o lado seguro).
 */
enum class SectionSource { Manual, Analysis, Guide }

/**
 * Parte da música. [startMs] é a posição que se ouvia no momento da marca (ou a fronteira achada pela
 * análise). [number] só vale para versos (V1, V2…); [customName], só para [SectionKind.Custom].
 * [endMs] e [confidence] (0 a 1) vêm da análise; o fim que vale para tocar continua sendo o início da
 * seção seguinte ([sectionEndAfter]).
 */
data class Section(
    val id: String,
    val kind: SectionKind,
    val startMs: Long,
    val number: Int? = null,
    val customName: String? = null,
    val endMs: Long? = null,
    val source: SectionSource = SectionSource.Manual,
    val confidence: Float? = null,
) {
    /**
     * A seção depois de uma correção do usuário na timeline: vira manual (uma análise seguinte não a troca) e
     * perde a confiança da análise; [moved] também perde o fim medido, que não vale mais.
     */
    fun editedByUser(moved: Boolean): Section =
        if (source == SectionSource.Manual) this
        else copy(source = SectionSource.Manual, confidence = null, endMs = endMs.takeUnless { moved })

    /** Texto do marcador: "I", "V2", "R", "Tag"… (nome livre cortado em 4 letras). */
    val shortLabel: String
        get() = when (kind) {
            SectionKind.Verse -> "V${number ?: ""}"
            SectionKind.Custom -> customName.orEmpty().take(4)
            else -> kind.abbreviation
        }

    companion object {
        const val MAX_NAME_LENGTH = 12

        /** Nome livre aparado; nulo se vazio ou longo demais. */
        fun validCustomName(text: String): String? =
            text.trim().takeIf { it.isNotEmpty() && it.length <= MAX_NAME_LENGTH }
    }
}

/** Próximo número de verso sugerido (V1 se ainda não houver nenhum). */
fun List<Section>.nextVerseNumber(): Int =
    (filter { it.kind == SectionKind.Verse }.mapNotNull { it.number }.maxOrNull() ?: 0) + 1

/** Seção em que [positionMs] está (a última que começou até ali); nula antes da primeira. */
fun List<Section>.sectionAt(positionMs: Long): Section? = lastOrNull { it.startMs <= positionMs }

/**
 * Fim da seção em que [positionMs] está (Etapa 4.9): o início da seção seguinte, ou o fim da música
 * ([durationMs]) na última. Antes da primeira seção, é o início dela.
 */
fun List<Section>.sectionEndAfter(positionMs: Long, durationMs: Long): Long =
    filter { it.startMs > positionMs }.minOfOrNull { it.startMs } ?: durationMs

/**
 * Ponto de chegada do salto (Etapa 4.9) saindo em [fromMs] rumo à seção que começa em [targetMs].
 * Com BPM, chega na mesma fase da batida em que saiu: o mais perto possível do marcador (até meia
 * batida antes ou depois), com a distância do salto igual a um número inteiro de batidas. Assim o
 * pulso continua igual, como se a parte fosse repetida no tempo, mesmo com marcadores feitos de
 * ouvido. Sem BPM, chega no próprio marcador.
 */
fun jumpLandingMs(fromMs: Long, targetMs: Long, durationMs: Long, bpm: Int?): Long {
    if (bpm == null || bpm <= 0) return targetMs
    val beat = 60_000.0 / bpm
    var beats = Math.round((targetMs - fromMs) / beat)
    // Fica dentro da música (o destino nunca é o último instante).
    while (fromMs + beats * beat < 0) beats++
    while (durationMs > 0 && fromMs + beats * beat >= durationMs) beats--
    return Math.round(fromMs + beats * beat).coerceAtLeast(0)
}

/**
 * Seção cujo trecho termina em [endMs] (início da seguinte, ou o fim da música na última). Acha a
 * seção de um loop pelo fim, que não muda quando o início é ajustado à batida.
 */
fun List<Section>.sectionEndingAt(endMs: Long, durationMs: Long): Section? {
    val sorted = sortedBy { it.startMs }
    return sorted.withIndex().firstOrNull { (i, _) -> (sorted.getOrNull(i + 1)?.startMs ?: durationMs) == endMs }?.value
}

/** Duração mínima de um trecho em loop (Etapa 4.6). */
const val MIN_LOOP_MS = 1_000L

/**
 * Trecho do loop da seção [sectionId] (Etapa 4.6): do início dela ao início da seguinte, ou ao fim da
 * música ([durationMs]) na última. Nulo se a seção não existe ou o trecho tem menos de [MIN_LOOP_MS].
 */
fun List<Section>.loopRange(sectionId: String, durationMs: Long): Pair<Long, Long>? {
    val sorted = sortedBy { it.startMs }
    val index = sorted.indexOfFirst { it.id == sectionId }
    if (index < 0) return null
    val start = sorted[index].startMs
    val end = sorted.getOrNull(index + 1)?.startMs ?: durationMs
    return if (end - start >= MIN_LOOP_MS) start to end else null
}
