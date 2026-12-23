package com.matheus.trakvion.audio.convert

/** Conversão das faixas que não são WAV (Etapa 4.19), como o controlador a enxerga. */
interface TrackConverter {
    /** Converte [sourceUri] na cópia WAV da faixa [trackId]; [onProgress] de 0 a 1. */
    suspend fun convert(trackId: String, sourceUri: String, onProgress: (Float) -> Unit): TrackConversion

    /** A cópia ainda existe (o usuário pode ter limpado os dados do app). */
    fun exists(convertedUri: String): Boolean

    /** Apaga a cópia (faixa ou música removida). */
    fun delete(convertedUri: String)

    /** Tamanho da cópia em bytes (Etapa 4.19.3); nulo se não existe. */
    fun sizeOf(convertedUri: String): Long?

    /** Apaga as cópias que nenhuma faixa usa mais (ex.: o app fechou no meio de uma remoção). */
    fun retainOnly(keep: Set<String>)
}

sealed interface TrackConversion {
    data class Done(val convertedUri: String) : TrackConversion
    data class NoSpace(val neededBytes: Long) : TrackConversion
    data class Failed(val reason: String) : TrackConversion
}

/** Situação de uma faixa na fila de conversão, para o editor mostrar. */
sealed interface TrackConversionState {
    /** [progress] de 0 a 1. */
    data class Converting(val progress: Float) : TrackConversionState

    /** O app desistiu da faixa (não tenta de novo sozinho até reabrir). */
    sealed interface Gave : TrackConversionState
    data class Failed(val reason: String) : Gave
    data class NoSpace(val neededBytes: Long) : Gave
}

/** Sem conversão (testes): toda faixa em outro formato falha. */
object NoTrackConverter : TrackConverter {
    override suspend fun convert(trackId: String, sourceUri: String, onProgress: (Float) -> Unit) =
        TrackConversion.Failed("conversão indisponível")
    override fun exists(convertedUri: String) = false
    override fun delete(convertedUri: String) = Unit
    override fun sizeOf(convertedUri: String): Long? = null
    override fun retainOnly(keep: Set<String>) = Unit
}
