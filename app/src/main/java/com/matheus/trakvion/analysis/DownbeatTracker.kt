package com.matheus.trakvion.analysis

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.pow

/**
 * Batidas e tempos fortes a partir das ativações do modelo: o DBNDownBeatTrackingProcessor do madmom
 * (BSD-3, CPJKU; Böck, Krebs & Widmer 2016), com os mesmos parâmetros que o All-In-One usa (compassos de 3 e 4
 * tempos, 55-215 BPM, 60 andamentos, lambda de transição 100, de observação 16, correção para o pico).
 *
 * Mesma decodificação de Viterbi do madmom, guardando o caminho de volta só nos estados de início de batida (os
 * outros têm um único anterior, o estado de trás): o resultado é o mesmo, com ~100 vezes menos memória.
 */
object DownbeatTracker {
    /** Batida em [frame] (quadro do modelo), [number] 1 = tempo forte. */
    data class Beat(val frame: Int, val number: Int)

    /**
     * [activations]: por quadro, (batida que não é tempo forte, tempo forte), como o allin1 monta para o madmom.
     * Devolve a lista vazia se nada passa do [threshold].
     */
    fun track(
        beatOnly: DoubleArray,
        downbeat: DoubleArray,
        threshold: Double,
        fps: Int,
        beatsPerBar: IntArray = intArrayOf(3, 4),
        minBpm: Double = 55.0,
        maxBpm: Double = 215.0,
        numTempi: Int = 60,
        transitionLambda: Double = 100.0,
        observationLambda: Int = 16,
    ): List<Beat> {
        var first = 0
        var last = beatOnly.size
        if (threshold > 0) {
            val above = beatOnly.indices.filter { beatOnly[it] >= threshold || downbeat[it] >= threshold }
            if (above.isEmpty()) return emptyList()
            first = above.first()
            last = above.last() + 1
        }
        val b = beatOnly.copyOfRange(first, last)
        val d = downbeat.copyOfRange(first, last)
        if (b.all { it == 0.0 } && d.all { it == 0.0 }) return emptyList()
        val minInterval = 60.0 * fps / maxBpm
        val maxInterval = 60.0 * fps / minBpm
        val results = beatsPerBar.map { beats ->
            val hmm = BarHmm(beats, minInterval, maxInterval, numTempi, transitionLambda, observationLambda)
            hmm to hmm.viterbi(b, d)
        }
        val (hmm, best) = results.maxBy { it.second.second }  // empate: o primeiro, como np.argmax
        val path = best.first
        if (path.isEmpty()) return emptyList()
        // correct=True: em cada trecho de estados de batida, o pico da ativação.
        val inBeat = BooleanArray(path.size) { hmm.pointers[path[it]] >= 1 }
        if (inBeat.none { it }) return emptyList()
        val edges = mutableListOf<Int>()
        if (inBeat[0]) edges += 0
        for (i in 1 until inBeat.size) if (inBeat[i] != inBeat[i - 1]) edges += i
        if (inBeat.last()) edges += inBeat.size
        val out = mutableListOf<Beat>()
        for (k in 0 until edges.size / 2) {
            val left = edges[2 * k]
            val right = edges[2 * k + 1]
            // np.argmax no trecho (quadro, 2 colunas) achatado, // 2: o primeiro maior valor.
            var bestIndex = 0
            var bestValue = Double.NEGATIVE_INFINITY
            for (i in left until right) {
                if (b[i] > bestValue) { bestValue = b[i]; bestIndex = 2 * (i - left) }
                if (d[i] > bestValue) { bestValue = d[i]; bestIndex = 2 * (i - left) + 1 }
            }
            val frame = bestIndex / 2 + left
            out += Beat(frame + first, hmm.positions[path[frame]].toInt() + 1)
        }
        return out
    }

    /** BarStateSpace + BarTransitionModel + RNNDownBeatTrackingObservationModel do madmom. */
    private class BarHmm(
        beats: Int, minInterval: Double, maxInterval: Double, numTempi: Int, lambda: Double,
        private val observationLambda: Int,
    ) {
        val numStates: Int
        val positions: DoubleArray
        val pointers: IntArray
        private val firstState: BooleanArray
        /** Para cada estado de início de batida: anteriores (crescente) e log das probabilidades. */
        private val multiStates: IntArray
        private val multiPrev: Array<IntArray>
        private val multiLogP: Array<DoubleArray>

        init {
            val intervals = beatIntervals(minInterval, maxInterval, numTempi)
            val perBeat = intervals.sum()
            numStates = perBeat * beats
            positions = DoubleArray(numStates)
            val stateInterval = IntArray(numStates)
            firstState = BooleanArray(numStates)
            val firsts = Array(beats) { IntArray(intervals.size) }
            val lasts = Array(beats) { IntArray(intervals.size) }
            for (beat in 0 until beats) {
                var s = beat * perBeat
                intervals.forEachIndexed { t, interval ->
                    firsts[beat][t] = s
                    for (k in 0 until interval) {
                        positions[s + k] = k * (1.0 / interval) + beat  // np.linspace(0, 1, i, endpoint=False) + b
                        stateInterval[s + k] = interval
                    }
                    firstState[s] = true
                    lasts[beat][t] = s + interval - 1
                    s += interval
                }
            }
            val prevOf = HashMap<Int, MutableList<Pair<Int, Double>>>()
            for (beat in 0 until beats) {
                val to = firsts[beat]
                val from = lasts[(beat - 1 + beats) % beats]
                for (f in from.indices) {
                    val probs = DoubleArray(to.size) { t ->
                        val ratio = stateInterval[to[t]].toDouble() / stateInterval[from[f]].toDouble()
                        exp(-lambda * abs(ratio - 1.0)).let { if (it <= Math.ulp(1.0)) 0.0 else it }
                    }
                    val sum = probs.sum()
                    for (t in to.indices) if (probs[t] != 0.0) {
                        prevOf.getOrPut(to[t]) { mutableListOf() } += from[f] to probs[t] / sum
                    }
                }
            }
            multiStates = prevOf.keys.sorted().toIntArray()
            multiPrev = Array(multiStates.size) { i -> prevOf.getValue(multiStates[i]).sortedBy { it.first }.map { it.first }.toIntArray() }
            multiLogP = Array(multiStates.size) { i ->
                prevOf.getValue(multiStates[i]).sortedBy { it.first }.map { ln(it.second) }.toDoubleArray()
            }
            val border = 1.0 / observationLambda
            pointers = IntArray(numStates) { s ->
                when {
                    positions[s] < border -> 2
                    positions[s] % 1.0 < border -> 1
                    else -> 0
                }
            }
        }

        /** Caminho (estado por quadro) e log da probabilidade. */
        fun viterbi(beat: DoubleArray, down: DoubleArray): Pair<IntArray, Double> {
            val frames = beat.size
            var previous = DoubleArray(numStates) { ln(1.0 / numStates) }
            var current = DoubleArray(numStates)
            val back = Array(frames) { IntArray(multiStates.size) }
            val density = DoubleArray(3)
            for (frame in 0 until frames) {
                density[0] = ln((1.0 - (beat[frame] + down[frame])) / (observationLambda - 1))
                density[1] = ln(beat[frame])
                density[2] = ln(down[frame])
                for (s in 0 until numStates) {
                    if (!firstState[s]) current[s] = previous[s - 1] + density[pointers[s]]
                }
                for (i in multiStates.indices) {
                    val prev = multiPrev[i]
                    val logp = multiLogP[i]
                    var bestValue = Double.NEGATIVE_INFINITY
                    var bestPrev = 0
                    for (k in prev.indices) {
                        val v = previous[prev[k]] + logp[k]
                        if (v > bestValue) { bestValue = v; bestPrev = prev[k] }
                    }
                    val s = multiStates[i]
                    current[s] = bestValue + density[pointers[s]]
                    back[frame][i] = bestPrev
                }
                val swap = previous; previous = current; current = swap
            }
            var state = previous.indices.maxBy { previous[it] }
            val logProb = previous[state]
            if (logProb.isInfinite()) return IntArray(0) to logProb
            val path = IntArray(frames)
            val multiIndex = HashMap<Int, Int>().apply { multiStates.forEachIndexed { i, s -> put(s, i) } }
            for (frame in frames - 1 downTo 0) {
                path[frame] = state
                state = if (firstState[state]) back[frame][multiIndex.getValue(state)] else state - 1
            }
            return path to logProb
        }
    }

    /** BeatStateSpace: intervalos (quadros por batida) em escala log, sem repetidos. */
    internal fun beatIntervals(minInterval: Double, maxInterval: Double, numIntervals: Int): IntArray {
        val all = (roundHalfEven(minInterval)..roundHalfEven(maxInterval)).toList()
        if (numIntervals >= all.size) return all.toIntArray()
        var n = numIntervals
        var intervals: List<Int> = emptyList()
        while (intervals.size < numIntervals) {
            val lo = log2(minInterval)
            val hi = log2(maxInterval)
            // np.logspace(lo, hi, n, base=2) = 2 ** np.linspace(lo, hi, n): i * passo + lo, e o último = hi.
            val step = (hi - lo) / (n - 1)
            intervals = (0 until n).map { i ->
                val e = if (i == n - 1) hi else i * step + lo
                roundHalfEven(2.0.pow(e))
            }.distinct().sorted()
            n++
        }
        return intervals.toIntArray()
    }

    /** np.round: metade para o par. */
    private fun roundHalfEven(x: Double): Int = Math.rint(x).toInt()
}
