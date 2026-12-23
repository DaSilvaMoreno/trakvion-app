package com.matheus.trakvion.metronome

import com.matheus.trakvion.session.BeatGrid
import com.matheus.trakvion.session.SongDetails
import com.matheus.trakvion.waveform.WAVEFORM_BUCKET_MS
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Mede o tempo da música nos picos da forma de onda (um por bloco de 10 ms, por faixa): BPM com
 * casas decimais e onde caem as batidas, para o metrônomo não escorregar ao longo da música (70 BPM
 * digitado numa música de 69 BPM sai 7 tempos fora em 7 minutos).
 *
 * 1. Ataques: em cada faixa, quanto o pico subiu de um bloco para o seguinte; somados e com a média
 *    local tirada, sobram os golpes (bumbo, caixa, palhetada).
 * 2. Para cada BPM candidato, dobra a música inteira num período e soma os ataques em cada posição
 *    dele: no BPM certo, todos os golpes caem no mesmo lugar e uma posição se destaca.
 * 3. Com BPM digitado, procura perto dele (±8 %, sem trocar por dobro ou metade); sem, de 60 a 180.
 */
object TempoDetector {
    private const val BucketsPerMinute = 60_000.0 / WAVEFORM_BUCKET_MS
    /** Janela da média local tirada dos ataques (blocos de cada lado). */
    private const val LocalMean = 8
    /** Quanto a melhor posição precisa se destacar da média para valer (sem batida clara, nada). */
    private const val MinContrast = 1.6
    private const val HintRange = 0.08
    /** Contratempo mais fraco que isso (em relação à batida) = andamento é a metade. */
    private const val HalfOffBeatRatio = 0.7

    /**
     * O que medir para uma música: [hint] guia a busca (nulo = de 60 a 180) e [autoBpm] diz se o BPM
     * da música passa a ser o medido (não havia BPM digitado).
     */
    data class Job(val hint: Int?, val autoBpm: Boolean, val nameHint: Int?, val meterOnly: Boolean = false)

    /**
     * Precisa medir? Sem BPM, mede (guiado pelo BPM nos nomes dos arquivos, se houver). Com BPM
     * digitado (ou mudado à mão), mede perto dele. Com BPM preenchido pela medição, refaz se os
     * nomes dos arquivos passaram a dar uma dica que ela não usou. Sem compasso, mede só o compasso
     * ([Job.meterOnly]) na grade que já existe. Nulo = já está medido.
     */
    fun job(details: SongDetails, trackNames: List<String>): Job? {
        val nameHint = bpmFromNames(trackNames)
        val grid = details.beatGrid
        val bpm = details.bpm
        return when {
            bpm == null -> Job(nameHint, autoBpm = true, nameHint = nameHint)
            grid == null || grid.forBpm != bpm -> Job(bpm, autoBpm = false, nameHint = nameHint)
            grid.autoBpm && nameHint != null && grid.nameHint != nameHint -> Job(nameHint, autoBpm = true, nameHint = nameHint)
            details.timeSignature == null && !grid.meterChecked -> Job(bpm, autoBpm = grid.autoBpm, nameHint = grid.nameHint, meterOnly = true)
            else -> null
        }
    }

    /** Mede conforme [job]; com BPM automático, o BPM da música vira o medido arredondado. */
    fun detect(tracks: List<ByteArray>, job: Job): BeatGrid? {
        val grid = detect(tracks, job.hint) ?: return null
        return if (job.autoBpm) grid.copy(forBpm = grid.bpm.roundToInt(), autoBpm = true, nameHint = job.nameHint)
        else grid.copy(nameHint = job.nameHint)
    }

    private val NameBpm = Regex("""(\d{2,3}(?:[.,]\d+)?)\s*-?\s*bpm""", RegexOption.IGNORE_CASE)
    /** Faixa de click com o tempo no nome: "CLICK - 77_6-8", "Click 120". */
    private val ClickBpm = Regex("""click\W{0,4}(\d{2,3})(?!\d)""", RegexOption.IGNORE_CASE)
    /** Compasso no nome: "77_6-8", "6/8", "12-8". */
    private val NameSignature = Regex("""(?<!\d)(2|3|4|6|9|12)[-_/](4|8)(?![\d])""")

    /** BPM escrito nos nomes dos arquivos ("…-69bpm-441hz", "CLICK - 77_6-8"), o mais comum entre as faixas. */
    fun bpmFromNames(names: List<String>): Int? = names
        .mapNotNull { name ->
            (NameBpm.find(name) ?: ClickBpm.find(name))?.groupValues?.get(1)?.replace(',', '.')?.toDoubleOrNull()?.roundToInt()
        }
        .filter { it in 40..250 }
        .groupingBy { it }.eachCount()
        .maxByOrNull { it.value }?.key

    /** Compasso escrito no nome de um arquivo de click ou guia ("CLICK - 77_6-8" → "6/8"). */
    fun signatureFromNames(names: List<String>): String? = names
        .filter { it.contains("click", true) || it.contains("guia", true) || it.contains("guide", true) || it.contains("bpm", true) }
        .firstNotNullOfOrNull { name -> NameSignature.find(name)?.let { "${it.groupValues[1]}/${it.groupValues[2]}" } }

    fun detect(tracks: List<ByteArray>, hintBpm: Int?): BeatGrid? {
        val onsets = onsets(tracks) ?: return null
        val (lo, hi) = if (hintBpm != null) hintBpm * (1 - HintRange) to hintBpm * (1 + HintRange) else 60.0 to 180.0
        // Grosso e depois fino em volta do melhor. O passo grosso precisa ser pequeno: numa música de
        // 7 min, 0,05 BPM de erro já espalha as batidas por um terço de tempo e a dobra não acha nada.
        var best = scan(onsets, lo, hi, 0.02, prior = hintBpm == null) ?: return null
        best = scan(onsets, best.bpm - 0.03, best.bpm + 0.03, 0.002, prior = hintBpm == null) ?: best
        // Sem BPM digitado, o dobro do andamento também encaixa (toda batida cai na grade). Dobrando
        // na metade, as batidas formam dois grupos: se o do meio é bem mais fraco, ele é contratempo
        // (colcheias) e a música é a metade (visto numa música de 69,5 BPM achada como 139); se os
        // dois são iguais, o andamento é mesmo o dobro.
        if (hintBpm == null && best.bpm / 2 >= 60) {
            val half = fold(onsets, best.bpm / 2)
            if (half.offBeatRatio < HalfOffBeatRatio) best = half
        }
        if (best.contrast < MinContrast) return null
        val bpm = best.bpm.coerceIn(SongDetails.MIN_BPM.toDouble(), SongDetails.MAX_BPM.toDouble())
        return BeatGrid(bpm = bpm, phaseMs = best.phaseBuckets * WAVEFORM_BUCKET_MS, forBpm = hintBpm ?: bpm.roundToInt())
    }

    /**
     * Medidas do compasso: [accent3]/[accent4] = quanto as batidas variam de força agrupadas de 3
     * em 3 e de 4 em 4 (no compasso certo há um padrão: bumbo no 1, caixa no 2 e no 4); [pair4] =
     * quanto o padrão de 4 se repete a cada 2 (6/8 × 12/8); [triplet] = força dos ataques em 1/3 e
     * 2/3 da batida em relação ao do meio (composto, quando o tempo se divide em 3).
     */
    data class MeterScores(
        val accent3: Double,
        val accent4: Double,
        val pair4: Double,
        val triplet: Double,
    )

    /**
     * Compasso medido e a grade que vale com ele. Não tenta trocar colcheia por batida (6/8 rápido
     * achado nas colcheias): nas músicas reais testadas, os ataques não separam os dois casos.
     */
    data class Meter(val signature: String, val grid: BeatGrid)

    fun meter(tracks: List<ByteArray>, grid: BeatGrid): Meter? =
        meterScores(tracks, grid)?.let(::signature)?.let { Meter(it, grid) }

    /** Compasso medido com a grade [grid] ("4/4", "3/4", "6/8", "12/8"), ou nulo sem padrão claro. */
    fun signature(tracks: List<ByteArray>, grid: BeatGrid): String? = meterScores(tracks, grid)?.let(::signature)

    private fun signature(s: MeterScores): String? {
        val compound = s.triplet >= CompoundTriplet
        return when {
            compound && s.accent4 >= MinAccent -> if (s.pair4 >= PairRepeat) "6/8" else "12/8"
            compound -> "6/8"
            s.accent3 >= MinAccent && s.accent3 > s.accent4 * ThreeOverFour -> "3/4"
            s.accent4 >= MinAccent -> "4/4"
            else -> null
        }
    }

    fun meterScores(tracks: List<ByteArray>, grid: BeatGrid): MeterScores? {
        val onset = denseOnsets(tracks) ?: return null
        val n = onset.size
        val period = grid.periodMs / WAVEFORM_BUCKET_MS
        val phase = grid.phaseMs / WAVEFORM_BUCKET_MS
        // Força de cada batida (maior ataque a ±2 blocos dela).
        val beats = ArrayList<Double>()
        var t = phase - Math.floor(phase / period) * period
        while (t < n - 3) {
            val c = Math.round(t).toInt()
            var m = 0f
            for (i in maxOf(0, c - 2)..minOf(n - 1, c + 2)) m = maxOf(m, onset[i])
            beats += m.toDouble()
            t += period
        }
        if (beats.size < 48) return null
        fun groups(size: Int): DoubleArray {
            val sum = DoubleArray(size)
            val count = IntArray(size)
            beats.forEachIndexed { k, v -> sum[k % size] += v; count[k % size]++ }
            return DoubleArray(size) { sum[it] / maxOf(1, count[it]) }
        }
        fun accent(a: DoubleArray): Double {
            val mean = a.average()
            if (mean <= 0) return 0.0
            return Math.sqrt(a.sumOf { (it - mean) * (it - mean) } / a.size) / mean
        }
        val g4 = groups(4)
        // Padrão de 4 que se repete a cada 2 (1≈3 e 2≈4): diferença entre as metades, pequena = repete.
        val half = (Math.abs(g4[0] - g4[2]) + Math.abs(g4[1] - g4[3])) / 2
        val spread = maxOf(1e-9, g4.max() - g4.min())
        // Ataques dentro da batida: 24 posições; meio = 12, terços = 8 e 16.
        val sub = DoubleArray(24)
        for (i in 0 until n) {
            val v = onset[i]
            if (v <= 0) continue
            val pos = ((i - phase) % period + period) % period / period
            sub[minOf(23, (pos * 24).toInt())] += v.toDouble()
        }
        fun around(b: Int) = sub[b - 1] + sub[b] + sub[b + 1]
        val middle = maxOf(1e-9, around(12))
        return MeterScores(
            accent3 = accent(groups(3)),
            accent4 = accent(g4),
            pair4 = 1 - half / spread,
            triplet = (around(8) + around(16)) / 2 / middle,
        )
    }

    private const val MinAccent = 0.08
    private const val ThreeOverFour = 1.3
    private const val CompoundTriplet = 1.4
    private const val PairRepeat = 0.6

    /** Ataques por bloco (subida do pico, somada nas faixas, menos a média local; negativo vira 0). */
    private fun denseOnsets(tracks: List<ByteArray>): FloatArray? {
        val sparse = onsets(tracks) ?: return null
        val n = tracks.maxOf { it.size }
        val dense = FloatArray(n)
        for (k in sparse.index.indices) dense[sparse.index[k]] = sparse.strength[k]
        return dense
    }

    /** Índices e forças dos ataques (só os que sobram depois de tirar a média local). */
    private class Onsets(val index: IntArray, val strength: FloatArray)

    private fun onsets(tracks: List<ByteArray>): Onsets? {
        val n = tracks.maxOfOrNull { it.size } ?: return null
        if (n < 1_000) return null  // Menos de 10 s: pouco para medir.
        val rise = FloatArray(n)
        for (peaks in tracks) {
            for (i in 1 until peaks.size) {
                val d = (peaks[i].toInt() and 0xFF) - (peaks[i - 1].toInt() and 0xFF)
                if (d > 0) rise[i] += d.toFloat()
            }
        }
        val prefix = DoubleArray(n + 1)
        for (i in 0 until n) prefix[i + 1] = prefix[i] + rise[i]
        val index = ArrayList<Int>()
        val strength = ArrayList<Float>()
        for (i in 0 until n) {
            val from = maxOf(0, i - LocalMean)
            val to = minOf(n, i + LocalMean + 1)
            val mean = (prefix[to] - prefix[from]) / (to - from)
            val v = rise[i] - mean
            if (v > 0) {
                index += i
                strength += v.toFloat()
            }
        }
        if (index.size < 32) return null
        return Onsets(index.toIntArray(), strength.toFloatArray())
    }

    /** [offBeatRatio]: força da posição no meio do período em relação à da batida (0 a 1). */
    private class Candidate(val bpm: Double, val score: Double, val contrast: Double, val phaseBuckets: Double, val offBeatRatio: Double)

    private fun scan(onsets: Onsets, lo: Double, hi: Double, step: Double, prior: Boolean): Candidate? {
        var best: Candidate? = null
        var bestRank = Double.NEGATIVE_INFINITY
        var bpm = maxOf(lo, SongDetails.MIN_BPM.toDouble())
        while (bpm <= hi) {
            val candidate = fold(onsets, bpm)
            // Sem BPM digitado, prefere o andamento mais comum (dobro e metade dobram quase igual).
            val rank = candidate.score * if (prior) exp(-0.5 * (ln(bpm / 110.0) / 0.45).let { it * it }) else 1.0
            if (rank > bestRank) {
                bestRank = rank
                best = candidate
            }
            bpm += step
        }
        return best
    }

    /** Dobra os ataques num período de [bpm] e acha a posição (fração de bloco) onde eles se juntam. */
    private fun fold(onsets: Onsets, bpm: Double): Candidate {
        val period = BucketsPerMinute / bpm
        val bins = maxOf(8, Math.ceil(period).toInt())
        val hist = DoubleArray(bins)
        var total = 0.0
        for (k in onsets.index.indices) {
            val pos = onsets.index[k] % period
            val bin = minOf(bins - 1, (pos / period * bins).toInt())
            hist[bin] += onsets.strength[k].toDouble()
            total += onsets.strength[k]
        }
        var bestBin = 0
        var bestSum = -1.0
        for (b in 0 until bins) {
            val sum = 0.5 * hist[(b - 1 + bins) % bins] + hist[b] + 0.5 * hist[(b + 1) % bins]
            if (sum > bestSum) {
                bestSum = sum
                bestBin = b
            }
        }
        // Centro de massa das 3 posições em volta, para a batida cair entre blocos se for o caso.
        val left = hist[(bestBin - 1 + bins) % bins]
        val mid = hist[bestBin]
        val right = hist[(bestBin + 1) % bins]
        val weight = left + mid + right
        val offset = if (weight > 0) (right - left) / weight else 0.0
        val phase = ((bestBin + 0.5 + offset) / bins * period + period) % period
        val mean = if (total > 0) total / bins * 2 else 1.0  // O que 2 posições somariam sem batida.
        // Meio do período (com a mesma suavização, olhando ±2 posições).
        val opposite = bestBin + bins / 2
        val off = (-2..2).maxOf { d ->
            val b = opposite + d
            0.5 * hist[((b - 1) % bins + bins) % bins] + hist[(b % bins + bins) % bins] + 0.5 * hist[((b + 1) % bins + bins) % bins]
        }
        return Candidate(bpm, bestSum, bestSum / mean, phase, if (bestSum > 0) off / bestSum else 0.0)
    }
}
