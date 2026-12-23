package com.matheus.trakvion.audio.convert

import java.io.Closeable

/**
 * Destino das amostras decodificadas por [AudioConverter]: a cópia WAV ([WavWriter]) ou a memória
 * do motor, quando a faixa toca sem cópia.
 */
interface PcmSink : Closeable {
    val sampleRate: Int
    val channels: Int

    /** Amostras em ponto flutuante (−1 a 1), como os decodificadores entregam em modo float. */
    fun writeFloat(samples: FloatArray, count: Int = samples.size)

    /** Amostras de 16 bits, o modo padrão dos decodificadores. */
    fun writePcm16(samples: ShortArray, count: Int = samples.size)

    /** Termina: tira [dropEndFrames] quadros do fim (enchimento do codificador). Devolve os quadros que ficaram. */
    fun finish(dropEndFrames: Long = 0): Long
}
