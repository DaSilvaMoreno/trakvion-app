package com.matheus.trakvion.audio.convert

import java.io.File
import java.io.RandomAccessFile
import kotlin.math.roundToInt

/**
 * Grava a cópia WAV de uma faixa convertida (Etapa 4.19): PCM inteiro de 16 ou 24 bits, amostras
 * intercaladas. O cabeçalho é escrito no começo com tamanho zero e corrigido em [finish].
 * [skipStartFrames]: quadros do começo jogados fora (atraso do codificador, MP3/AAC).
 */
class WavWriter(
    file: File,
    override val sampleRate: Int,
    override val channels: Int,
    val bitsPerSample: Int,
    skipStartFrames: Long = 0,
) : PcmSink {
    init {
        require(sampleRate > 0 && channels > 0) { "Formato inválido: $sampleRate Hz, $channels canais" }
        require(bitsPerSample == 16 || bitsPerSample == 24) { "Só 16 ou 24 bits" }
    }

    private val out = RandomAccessFile(file, "rw").apply {
        setLength(0)
        write(header(0))
    }
    private val bytesPerSample = bitsPerSample / 8
    private val frameBytes = bytesPerSample * channels
    /** Amostras ainda a pular do começo. */
    private var skipSamples = skipStartFrames * channels
    private var dataBytes = 0L
    private var buffer = ByteArray(0)

    /** Quadros já gravados (depois do corte do começo). */
    val framesWritten: Long get() = dataBytes / frameBytes

    /** Amostras em ponto flutuante (−1 a 1), como os decodificadores entregam em modo float. */
    override fun writeFloat(samples: FloatArray, count: Int) {
        val start = skip(count)
        val full = if (bitsPerSample == 16) 32767f else 8388607f
        write(count - start) { i -> (samples[start + i].coerceIn(-1f, 1f) * full).roundToInt() }
    }

    /** Amostras de 16 bits, o modo padrão dos decodificadores: copiadas sem perda. */
    override fun writePcm16(samples: ShortArray, count: Int) {
        val start = skip(count)
        write(count - start) { i -> if (bitsPerSample == 16) samples[start + i].toInt() else samples[start + i].toInt() shl 8 }
    }

    /**
     * Termina o arquivo: tira [dropEndFrames] quadros do fim (enchimento do codificador) e
     * corrige o cabeçalho. Devolve os quadros que ficaram.
     */
    override fun finish(dropEndFrames: Long): Long {
        val keep = (framesWritten - dropEndFrames).coerceAtLeast(0)
        dataBytes = keep * frameBytes
        out.setLength(HeaderBytes + dataBytes)
        out.seek(0)
        out.write(header(dataBytes))
        out.close()
        return keep
    }

    override fun close() = out.close()

    /** Quantas das [count] amostras recebidas caem no trecho cortado do começo. */
    private fun skip(count: Int): Int {
        val skipped = minOf(skipSamples, count.toLong()).toInt()
        skipSamples -= skipped
        return skipped
    }

    /** Grava amostras já na escala do arquivo (inteiros de 16 ou 24 bits). */
    private inline fun write(count: Int, sample: (Int) -> Int) {
        if (count <= 0) return
        val size = count * bytesPerSample
        if (buffer.size < size) buffer = ByteArray(size)
        var p = 0
        for (i in 0 until count) {
            val s = sample(i)
            buffer[p++] = s.toByte()
            buffer[p++] = (s shr 8).toByte()
            if (bitsPerSample == 24) buffer[p++] = (s shr 16).toByte()
        }
        out.write(buffer, 0, size)
        dataBytes += size
    }

    private fun header(dataBytes: Long): ByteArray {
        val h = ByteArray(HeaderBytes)
        fun text(at: Int, s: String) = s.forEachIndexed { i, c -> h[at + i] = c.code.toByte() }
        fun int32(at: Int, v: Long) { for (i in 0 until 4) h[at + i] = (v shr (8 * i)).toByte() }
        fun int16(at: Int, v: Int) { h[at] = v.toByte(); h[at + 1] = (v shr 8).toByte() }
        text(0, "RIFF"); int32(4, 36 + dataBytes); text(8, "WAVE")
        text(12, "fmt "); int32(16, 16); int16(20, 1); int16(22, channels)
        int32(24, sampleRate.toLong()); int32(28, sampleRate.toLong() * channels * bytesPerSample)
        int16(32, channels * bytesPerSample); int16(34, bitsPerSample)
        text(36, "data"); int32(40, dataBytes)
        return h
    }

    companion object {
        const val HeaderBytes = 44

        /** Espaço que a cópia vai ocupar, para conferir antes de converter. */
        fun estimatedBytes(durationMs: Long, sampleRate: Int, channels: Int, bitsPerSample: Int): Long =
            HeaderBytes + durationMs * sampleRate / 1000 * channels * (bitsPerSample / 8)
    }
}
