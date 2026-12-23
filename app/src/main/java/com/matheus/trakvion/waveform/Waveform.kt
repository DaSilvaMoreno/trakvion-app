package com.matheus.trakvion.waveform

import com.matheus.trakvion.audio.AudioFormat
import com.matheus.trakvion.session.MultitrackSession

/** Duração de cada bloco de pico (igual a PeakExtractor::kBucketMs). */
const val WAVEFORM_BUCKET_MS = 10

enum class UnavailableReason { NotWav, InvalidWav, Unreadable }

/** Situação da forma de onda de um arquivo (por URI: o mesmo arquivo em duas músicas é feito uma vez). */
sealed interface TrackWaveform {
    data object Pending : TrackWaveform
    data class Generating(val progress: Float) : TrackWaveform

    /** Um pico por bloco de 10 ms, 0–255 (byte sem sinal). */
    class Ready(val peaks: ByteArray) : TrackWaveform

    data class Unavailable(val reason: UnavailableReason) : TrackWaveform
}

/** O que a linha do tempo mostra para a música atual. */
sealed interface SongWaveform {
    /** Sem música ou sem faixas. */
    data object None : SongWaveform

    /** Ainda faltam faixas. [waitingForStop]: a geração só continua com o transporte parado ou pausado. */
    data class Preparing(val progress: Float, val waitingForStop: Boolean) : SongWaveform

    /**
     * Pico da faixa mais forte em cada bloco de 10 ms. [missingTracks]: faixas sem forma de onda
     * (não WAV ou ilegíveis), que não entram no desenho.
     */
    class Ready(val peaks: ByteArray, val missingTracks: Int) : SongWaveform {
        val durationMs: Long get() = peaks.size.toLong() * WAVEFORM_BUCKET_MS
    }

    /** Nenhuma faixa da música tem forma de onda (por exemplo, nenhuma é WAV). */
    data object Unavailable : SongWaveform
}

object WaveformMath {

    /** Maior pico entre as faixas em cada bloco; faixas mais curtas simplesmente acabam antes. */
    fun combineMax(tracks: List<ByteArray>): ByteArray {
        val length = tracks.maxOfOrNull { it.size } ?: 0
        val out = ByteArray(length)
        for (peaks in tracks) {
            for (i in peaks.indices) {
                if ((peaks[i].toInt() and 0xFF) > (out[i].toInt() and 0xFF)) out[i] = peaks[i]
            }
        }
        return out
    }

    fun songWaveform(song: MultitrackSession?, tracks: Map<String, TrackWaveform>, canGenerate: Boolean): SongWaveform {
        if (song == null || song.tracks.isEmpty()) return SongWaveform.None
        // WAV, cópia convertida (Etapa 4.19) ou o arquivo de uma faixa tocada direto.
        val wav = song.tracks.mapNotNull { it.waveformUri }.distinct()
        if (wav.isEmpty()) return SongWaveform.Unavailable
        val states = wav.map { tracks[it] ?: TrackWaveform.Pending }
        val finished = states.all { it is TrackWaveform.Ready || it is TrackWaveform.Unavailable }
        if (!finished) {
            val progress = states.sumOf {
                when (it) {
                    is TrackWaveform.Ready, is TrackWaveform.Unavailable -> 1.0
                    is TrackWaveform.Generating -> it.progress.toDouble()
                    TrackWaveform.Pending -> 0.0
                }
            } / states.size
            return SongWaveform.Preparing(progress.toFloat(), waitingForStop = !canGenerate)
        }
        val ready = states.filterIsInstance<TrackWaveform.Ready>()
        if (ready.isEmpty()) return SongWaveform.Unavailable
        val missing = song.tracks.count { track ->
            track.waveformUri.let { it == null || tracks[it] !is TrackWaveform.Ready }
        }
        return SongWaveform.Ready(combineMax(ready.map { it.peaks }), missing)
    }

    /**
     * Alturas para desenhar (0 a 1) em [columns] colunas: a média dos picos de cada coluna, esticada
     * entre as partes baixas (5 %) e altas (98 %) da própria música. O maior pico entre muitas faixas
     * (multitrack em WAV) fica quase sempre no máximo e a onda vira um bloco; assim intro, verso e
     * refrão aparecem com alturas diferentes. Silêncio continua perto de zero.
     */
    fun displayLevels(peaks: ByteArray, columns: Int): FloatArray {
        if (columns <= 0 || peaks.isEmpty()) return FloatArray(0)
        val mean = FloatArray(columns)
        for (c in 0 until columns) {
            val from = (c.toLong() * peaks.size / columns).toInt()
            val to = maxOf(from + 1, ((c + 1).toLong() * peaks.size / columns).toInt()).coerceAtMost(peaks.size)
            var sum = 0L
            for (i in from until to) sum += peaks[i].toInt() and 0xFF
            mean[c] = sum.toFloat() / (to - from) / 255f
        }
        // Só as colunas com som contam (silêncio no começo ou no fim não puxa a escala para baixo).
        val sorted = mean.filter { it >= SilenceLevel }.sorted().toFloatArray()
        if (sorted.isEmpty()) return FloatArray(columns)
        val low = sorted[(sorted.size * 5 / 100).coerceAtMost(sorted.lastIndex)]
        val high = sorted[(sorted.size * 98 / 100).coerceAtMost(sorted.lastIndex)]
        if (high <= 0f) return FloatArray(columns)
        val range = high - low
        return FloatArray(columns) { c ->
            val v = mean[c]
            when {
                v < SilenceLevel -> 0f
                range < 0.02f -> (v / high).coerceIn(0f, 1f) * MaxHeight
                else -> (MinHeight + (1 - MinHeight) * ((v - low) / range).coerceIn(0f, 1f)) * MaxHeight
            }
        }
    }

    /** Média abaixo disso (≈ −40 dB) é silêncio. */
    private const val SilenceLevel = 0.01f
    /** Parte mais baixa que ainda tem som: um traço visível. */
    private const val MinHeight = 0.08f
    /** Folga em cima e embaixo da linha mais alta. */
    private const val MaxHeight = 0.92f

    /** Reduz os picos a [columns] colunas (maior pico de cada coluna), de 0 a 1. */
    fun columns(peaks: ByteArray, columns: Int): FloatArray {
        if (columns <= 0 || peaks.isEmpty()) return FloatArray(0)
        val out = FloatArray(columns)
        for (c in 0 until columns) {
            val from = (c.toLong() * peaks.size / columns).toInt()
            val to = maxOf(from + 1, ((c + 1).toLong() * peaks.size / columns).toInt()).coerceAtMost(peaks.size)
            var max = 0
            for (i in from until to) max = maxOf(max, peaks[i].toInt() and 0xFF)
            out[c] = max / 255f
        }
        return out
    }
}
