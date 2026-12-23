package com.matheus.trakvion.analysis

import com.matheus.trakvion.session.SectionKind
import kotlin.math.exp

/** Trecho como o modelo entrega: início e fim em segundos, rótulo do modelo e a média do softmax dele. */
data class ModelSegment(val start: Double, val end: Double, val label: String, val probability: Float)

/**
 * Uma seção sugerida para a revisão. [heuristic]: o tipo veio de uma regra do Trakvion, não do modelo.
 * [edited]: o usuário corrigiu tipo, nome, início ou fim na revisão (entra como marcação manual).
 */
data class SectionSuggestion(
    val kind: SectionKind,
    val startMs: Long,
    val endMs: Long,
    /** De 0 a 1: média da probabilidade do rótulo no trecho (com desconto quando [heuristic]). */
    val confidence: Float,
    val modelLabel: String,
    val number: Int? = null,
    val heuristic: Boolean = false,
    val customName: String? = null,
    val edited: Boolean = false,
)

/** Resultado da análise, antes de qualquer mudança na música. */
data class StructureAnalysis(
    /** BPM mais comum entre batidas vizinhas (como o All-In-One), nulo com menos de 2 batidas. */
    val bpm: Int?,
    /** BPM com casas, pela mediana dos intervalos, para a grade do metrônomo. */
    val exactBpm: Double?,
    val beatsMs: List<Long>,
    val downbeatsMs: List<Long>,
    /** 3 ou 4 (os compassos que o DBN considera); nulo sem batidas. */
    val beatsPerBar: Int?,
    val modelSegments: List<ModelSegment>,
    val sections: List<SectionSuggestion>,
)

/**
 * Do resultado do modelo ([StructureActivations]) às sugestões: a pós-análise do All-In-One (allin1 1.1.0,
 * postprocessing/: metrical, functional, tempo) portada para Kotlin, mais o mapeamento para os tipos do
 * Trakvion e duas regras próprias (pré-refrão e interlúdio), marcadas como [SectionSuggestion.heuristic].
 */
object StructurePostprocessor {

    fun analyze(act: StructureActivations, info: StructureModelInfo): StructureAnalysis {
        val beats = metrical(act, info)
        val beatTimes = beats.map { it.frame.toDouble() / info.fps }
        val segments = functional(act, info)
        val beatsPerBar = beats.maxOfOrNull { it.number }
        return StructureAnalysis(
            bpm = tempoFromBeats(beatTimes),
            exactBpm = exactBpm(beatTimes),
            beatsMs = beatTimes.map { Math.round(it * 1000) },
            downbeatsMs = beats.filter { it.number == 1 }.map { Math.round(it.frame * 1000.0 / info.fps) },
            beatsPerBar = beatsPerBar,
            modelSegments = segments,
            sections = suggestions(segments, beatTimes, beatsPerBar),
        )
    }

    // ---- allin1 postprocessing/metrical.py ----

    internal fun metrical(act: StructureActivations, info: StructureModelInfo): List<DownbeatTracker.Beat> {
        val n = act.frames
        val beatOnly = DoubleArray(n)
        val down = DoubleArray(n)
        for (i in 0 until n) {
            // Em float32, como o allin1 faz com tensores.
            val b = sigmoid(act.beat[i])
            val d = sigmoid(act.downbeat[i])
            val no = ((1f - b) + (1f - d)) / 2f
            val x = maxOf(1e-8f, b - d)
            val sum = x + d + no
            beatOnly[i] = (x / sum).toDouble()
            down[i] = (d / sum).toDouble()
        }
        return DownbeatTracker.track(beatOnly, down, info.downbeatThreshold.toDouble(), info.fps)
    }

    // ---- allin1 postprocessing/functional.py ----

    internal fun functional(act: StructureActivations, info: StructureModelInfo): List<ModelSegment> {
        val n = act.frames
        val section = FloatArray(n) { sigmoid(act.section[it]) }
        val maxima = localMaxima(section, 4 * info.minHopsPerBeat + 1)
        val strength = peakPicking(maxima, 12 * info.fps, 12 * info.fps)
        val boundaryFrames = (0 until n).filter { strength[it] > 0f }
        val duration = n.toDouble() / info.fps
        val times = boundaryFrames.map { it.toDouble() / info.fps }.toMutableList()
        if (times.isEmpty() || times.first() != 0.0) times.add(0, 0.0)
        if (times.last() != duration) times.add(duration)
        val probs = softmaxRows(act.function)
        val cuts = boundaryFrames.filter { it > 0 }
        val bounds = listOf(0) + cuts + listOf(n)
        return (0 until times.size - 1).map { k ->
            val from = bounds[k]
            val to = bounds[k + 1]
            val means = probs.map { row -> if (to > from) row.sliceSum(from, to) / (to - from) else Float.NaN }
            val label = means.indices.maxBy { if (means[it].isNaN()) Float.NEGATIVE_INFINITY else means[it] }
            ModelSegment(times[k], times[k + 1], info.labels[label], means[label].takeUnless { it.isNaN() } ?: 0f)
        }
    }

    /** helpers.local_maxima: mantém o valor onde ele é o máximo da janela (borda = -infinito); zera o resto. */
    internal fun localMaxima(x: FloatArray, filterSize: Int): FloatArray {
        val half = filterSize / 2
        val out = FloatArray(x.size)
        val window = SlidingMax(x, half, half, Float.NEGATIVE_INFINITY)
        for (i in x.indices) if (x[i] == window.max(i)) out[i] = x[i]
        return out
    }

    /** helpers.peak_picking: máximo da janela e força = valor menos a média das médias passada e futura. */
    internal fun peakPicking(x: FloatArray, past: Int, future: Int): FloatArray {
        val n = x.size
        val padded = DoubleArray(n + past + future)
        for (i in 0 until n) padded[past + i] = x[i].toDouble()
        val prefix = DoubleArray(padded.size + 1)
        for (i in padded.indices) prefix[i + 1] = prefix[i] + padded[i]
        val window = SlidingMax(x, past, future, 0f)
        val out = FloatArray(n)
        for (i in 0 until n) {
            if (!(x[i] == window.max(i) && x[i] > 0f)) continue
            val pastMean = (prefix[i + past] - prefix[i]) / past                   // padded[i, i + past)
            val futureMean = (prefix[i + past + 1 + future] - prefix[i + past + 1]) / future
            out[i] = (x[i] - (pastMean + futureMean) / 2).toFloat()
        }
        return out
    }

    /** Máximo de x[i - before .. i + after], com [pad] fora da faixa. */
    private class SlidingMax(private val x: FloatArray, private val before: Int, private val after: Int, private val pad: Float) {
        // Tabela esparsa (consultas O(1)); n * log n floats.
        private val table: Array<FloatArray>

        init {
            val levels = 32 - Integer.numberOfLeadingZeros(maxOf(1, x.size))
            table = Array(levels) { FloatArray(0) }
            table[0] = x.copyOf()
            for (k in 1 until levels) {
                val prev = table[k - 1]
                val span = 1 shl (k - 1)
                table[k] = FloatArray(x.size - (1 shl k) + 1) { maxOf(prev[it], prev[it + span]) }
            }
        }

        fun max(i: Int): Float {
            val lo = i - before
            val hi = i + after
            var result = if (lo < 0 || hi >= x.size) pad else Float.NEGATIVE_INFINITY
            val a = maxOf(lo, 0)
            val b = minOf(hi, x.size - 1)
            if (a <= b) {
                val k = 31 - Integer.numberOfLeadingZeros(b - a + 1)
                result = maxOf(result, maxOf(table[k][a], table[k][b - (1 shl k) + 1]))
            }
            return result
        }
    }

    // ---- allin1 postprocessing/tempo.py ----

    /** BPM mais frequente entre batidas vizinhas (arredondado); empate: o maior, como o argsort invertido. */
    internal fun tempoFromBeats(beats: List<Double>): Int? {
        if (beats.size < 2) return null
        val counts = sortedMapOf<Int, Int>()
        for (i in 1 until beats.size) {
            val bpm = Math.rint(60.0 / (beats[i] - beats[i - 1])).toInt()
            counts[bpm] = (counts[bpm] ?: 0) + 1
        }
        val top = counts.values.max()
        return counts.filterValues { it == top }.keys.max()
    }

    private fun exactBpm(beats: List<Double>): Double? {
        if (beats.size < 2) return null
        val intervals = (1 until beats.size).map { beats[it] - beats[it - 1] }.sorted()
        return 60.0 / intervals[intervals.size / 2]
    }

    // ---- Tipos do Trakvion ----

    /**
     * Rótulos do Harmonix: intro, verse, chorus, bridge, inst, solo, break, outro (start/end são as pontas da
     * música, sem seção). Regras do Trakvion, sempre com [SectionSuggestion.heuristic]:
     * - pré-refrão: verso colado antes de um refrão, quando o trecho anterior também é verso e este é mais curto
     *   (até 3/4 do anterior) e tem no máximo 16 compassos;
     * - interlúdio: "inst" entre partes cantadas (verso, pré-refrão, refrão ou ponte antes e depois); "inst" na
     *   ponta ou junto da intro/final continua Instrumental.
     */
    internal fun suggestions(segments: List<ModelSegment>, beats: List<Double>, beatsPerBar: Int?): List<SectionSuggestion> {
        val parts = absorbShort(segments.filter { it.label != "start" && it.label != "end" && it.end > it.start })
        val kinds = parts.map { kindOf(it.label) }.toMutableList()
        val heuristic = BooleanArray(parts.size)
        val sung = setOf(SectionKind.Verse, SectionKind.PreChorus, SectionKind.Chorus, SectionKind.Bridge)
        for (i in parts.indices) {
            if (kinds[i] == SectionKind.Verse && i >= 1 && i + 1 < parts.size &&
                kinds[i - 1] == SectionKind.Verse && kinds[i + 1] == SectionKind.Chorus
            ) {
                val length = parts[i].end - parts[i].start
                val previous = parts[i - 1].end - parts[i - 1].start
                if (length <= 0.75 * previous && bars(parts[i], beats, beatsPerBar) <= 16) {
                    kinds[i] = SectionKind.PreChorus
                    heuristic[i] = true
                }
            }
        }
        for (i in parts.indices) {
            if (kinds[i] == SectionKind.Instrumental &&
                (0 until i).any { kinds[it] in sung } && (i + 1 until parts.size).any { kinds[it] in sung } &&
                kinds.getOrNull(i - 1) !in setOf(SectionKind.Intro) && kinds.getOrNull(i + 1) !in setOf(SectionKind.Outro)
            ) {
                kinds[i] = SectionKind.Interlude
                heuristic[i] = true
            }
        }
        var verse = 0
        return parts.mapIndexed { i, p ->
            val number = if (kinds[i] == SectionKind.Verse) {
                if (kinds.getOrNull(i - 1) != SectionKind.Verse) verse++
                verse
            } else null
            SectionSuggestion(
                kind = kinds[i],
                startMs = Math.round(p.start * 1000),
                endMs = Math.round(p.end * 1000),
                confidence = if (heuristic[i]) p.probability * HEURISTIC_DISCOUNT else p.probability,
                modelLabel = p.label,
                number = number,
                heuristic = heuristic[i],
            )
        }
    }

    /** Trecho mais curto que uma seção pode ter; menores viram parte do vizinho (o modelo às vezes deixa 0,03 s no fim). */
    const val MIN_SECTION_SECONDS = 1.0

    private fun absorbShort(parts: List<ModelSegment>): List<ModelSegment> {
        val out = mutableListOf<ModelSegment>()
        for (p in parts) {
            val last = out.lastOrNull()
            when {
                p.end - p.start >= MIN_SECTION_SECONDS -> out += p
                last != null -> out[out.lastIndex] = last.copy(end = p.end)
                else -> out += p  // o primeiro: o seguinte começa onde ele começa
            }
        }
        if (out.size > 1 && out[0].end - out[0].start < MIN_SECTION_SECONDS) {
            out[1] = out[1].copy(start = out[0].start)
            out.removeAt(0)
        }
        return out
    }

    /** Desconto da confiança quando o tipo vem de uma regra (o modelo não tem pré-refrão nem interlúdio). */
    const val HEURISTIC_DISCOUNT = 0.6f

    private fun kindOf(label: String): SectionKind = when (label) {
        "intro" -> SectionKind.Intro
        "verse" -> SectionKind.Verse
        "chorus" -> SectionKind.Chorus
        "bridge" -> SectionKind.Bridge
        "inst" -> SectionKind.Instrumental
        "solo" -> SectionKind.Solo
        "break" -> SectionKind.Break
        "outro" -> SectionKind.Outro
        else -> SectionKind.Instrumental
    }

    private fun bars(p: ModelSegment, beats: List<Double>, beatsPerBar: Int?): Int {
        val inside = beats.count { it >= p.start && it < p.end }
        return if (beatsPerBar == null || beatsPerBar == 0) Int.MAX_VALUE else inside / beatsPerBar
    }

    private fun sigmoid(x: Float): Float = (1.0 / (1.0 + exp(-x.toDouble()))).toFloat()

    private fun softmaxRows(rows: Array<FloatArray>): List<FloatArray> {
        val n = rows.first().size
        val out = List(rows.size) { FloatArray(n) }
        for (i in 0 until n) {
            var max = Float.NEGATIVE_INFINITY
            for (r in rows) max = maxOf(max, r[i])
            var sum = 0.0
            for (r in rows.indices) {
                val e = exp((rows[r][i] - max).toDouble())
                out[r][i] = e.toFloat()
                sum += e
            }
            for (r in rows.indices) out[r][i] = (out[r][i] / sum).toFloat()
        }
        return out
    }

    private fun FloatArray.sliceSum(from: Int, to: Int): Float {
        var s = 0.0
        for (i in from until to) s += this[i]
        return s.toFloat()
    }
}
