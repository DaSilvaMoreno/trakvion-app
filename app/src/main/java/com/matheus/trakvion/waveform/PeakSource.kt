package com.matheus.trakvion.waveform

import java.io.Closeable

/** Extração de picos em andamento (um arquivo), feita em passos para poder pausar e cancelar. */
interface PeakJob : Closeable {
    val totalBuckets: Long
    val doneBuckets: Long
    val isDone: Boolean get() = doneBuckets >= totalBuckets

    /** Processa até [maxBuckets] blocos de 10 ms. NativeStatus.OK ou código de erro. */
    fun step(maxBuckets: Int): Int
    fun result(): ByteArray
}

sealed interface PeakOpenResult {
    class Opened(val job: PeakJob) : PeakOpenResult
    data class Unavailable(val reason: UnavailableReason) : PeakOpenResult
}

interface PeakSource {
    /** Identifica a versão do arquivo (tamanho e data de modificação); nulo se não estiver acessível. */
    fun fingerprint(uri: String): String?
    fun open(uri: String): PeakOpenResult
}
