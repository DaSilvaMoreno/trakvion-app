package com.matheus.trakvion.playback

import com.matheus.trakvion.audio.wav.WavInfo

/** Decisões tomadas antes de carregar a sessão no motor. */
object PlaybackPlanning {

    /** O mixer gera saída estéreo; arquivos mono são duplicados nos dois lados. */
    const val MAX_CHANNELS = 2

    // Mesmos valores de engine/StreamingConfig.h: mudar os dois juntos.
    const val RING_MS = 2000
    const val CHUNK_FRAMES = 4096
    const val TRACK_OVERHEAD_BYTES = 1024
    const val MAX_TRACKS = 32

    private const val BYTES_PER_SAMPLE = 4L  // float
    private const val MAX_FRAME_BYTES = 8L   // estéreo de 32 bits

    /**
     * Taxa usada pela sessão inteira: a mais comum entre as faixas (empate: a maior), para
     * converter o menor número possível de faixas.
     */
    fun sessionSampleRate(rates: List<Int>): Int {
        require(rates.isNotEmpty())
        return rates.groupingBy { it }.eachCount().entries
            .maxWith(compareBy<Map.Entry<Int, Int>>({ it.value }, { it.key }))
            .key
    }

    /** Igual a resampledFrameCount() em engine/Resampler.cpp. Satura em Long.MAX_VALUE se estourar. */
    fun resampledFrames(frames: Long, fromRate: Int, toRate: Int): Long =
        if (fromRate == toRate) frames
        else saturating { Math.addExact(Math.multiplyExact(frames, toRate.toLong()), fromRate - 1L) / fromRate }

    /** Frames da fila de uma faixa: 2 s na taxa da sessão, ou a faixa inteira se for mais curta. */
    fun ringFrames(sessionRate: Int, trackFrames: Long): Long =
        maxOf(1L, minOf(sessionRate.toLong() * RING_MS / 1000, trackFrames))

    /**
     * Memória do streaming (mesma conta de StreamingSession em C++): a fila de cada faixa + as
     * estruturas fixas dela + a memória de trabalho da leitura, dimensionada pela faixa de maior
     * razão de taxas. Não depende da duração das faixas. Valores impossíveis saturam em
     * Long.MAX_VALUE, que nunca cabe no orçamento.
     */
    fun requiredBytes(tracks: List<WavInfo>, sessionRate: Int): Long = saturating {
        var total = 0L
        var maxWindow = 0L
        for (track in tracks) {
            val frames = resampledFrames(track.frameCount, track.sampleRate, sessionRate)
            if (frames == Long.MAX_VALUE) throw ArithmeticException()
            val ring = Math.multiplyExact(ringFrames(sessionRate, frames), track.channels * BYTES_PER_SAMPLE)
            total = Math.addExact(total, Math.addExact(ring, TRACK_OVERHEAD_BYTES.toLong()))
            maxWindow = maxOf(maxWindow, CHUNK_FRAMES.toLong() * track.sampleRate / sessionRate + 5)
        }
        val scratch = CHUNK_FRAMES * 2 * BYTES_PER_SAMPLE +
            Math.multiplyExact(maxWindow, MAX_FRAME_BYTES) +
            Math.multiplyExact(maxWindow, 2 * BYTES_PER_SAMPLE)
        Math.addExact(total, scratch)
    }

    private inline fun saturating(block: () -> Long): Long =
        try {
            block()
        } catch (_: ArithmeticException) {
            Long.MAX_VALUE
        }
}
