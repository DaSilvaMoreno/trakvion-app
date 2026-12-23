package com.matheus.trakvion.playback

import com.matheus.trakvion.audio.wav.ByteReader
import java.io.Closeable

/** Arquivo de áudio aberto para leitura do cabeçalho (Kotlin) e das amostras (motor nativo). */
interface OpenedAudioSource : Closeable {
    val sizeBytes: Long
    /** Descritor usado pelo motor nativo com leituras posicionais (pread). */
    val nativeFd: Int
    val reader: ByteReader
}

fun interface AudioSourceOpener {
    fun open(uri: String): OpenedAudioSource?
}

/** Memória que o carregamento pode usar para as faixas decodificadas. */
fun interface MemoryBudget {
    fun availableBytes(): Long
}
