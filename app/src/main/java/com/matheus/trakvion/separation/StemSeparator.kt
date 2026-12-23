package com.matheus.trakvion.separation

import com.matheus.trakvion.audio.AudioFormat

/**
 * Separação de faixas por IA (HT-Demucs v4, processada no aparelho): uma faixa (a música inteira, por
 * exemplo) vira 4 faixas WAV — bateria, baixo, outros e vocais — com o mesmo tamanho da original, então
 * entram no mixer já sincronizadas. PC e Android usam o [NativeStemSeparator]; sem motor, [NoStemSeparator].
 */
interface StemSeparator {
    /** O modelo e o motor de IA estão presentes neste aparelho. */
    val available: Boolean

    /**
     * Separa [sourceUri] (WAV ou MP3) em 4 arquivos guardados pelo app. [onProgress] recebe de 0 a 1 e
     * devolve falso para cancelar; pode demorar para voltar (o controlador segura a separação enquanto a
     * música toca).
     */
    suspend fun separate(trackId: String, sourceUri: String, format: AudioFormat, onProgress: (Float) -> Boolean): StemSeparation

    /** O arquivo é um stem guardado por este separador (para apagar quando a faixa sai). */
    fun owns(uri: String): Boolean

    fun delete(uri: String)
}

sealed interface StemSeparation {
    /** URIs na ordem de [Stem.entries]. [gpu]: se a placa de vídeo foi usada. */
    data class Done(val stems: List<String>, val gpu: Boolean) : StemSeparation
    data class Failed(val reason: String) : StemSeparation
    data object Cancelled : StemSeparation
}

/** Os 4 stems, na ordem em que o modelo entrega. */
enum class Stem { Drums, Bass, Other, Vocals }

/** Situação de uma faixa sendo separada, para o editor mostrar. */
sealed interface SeparationState {
    /** [progress] de 0 a 1; [waiting]: parada enquanto a música toca. */
    data class Running(val progress: Float, val waiting: Boolean = false) : SeparationState
    data class Failed(val reason: String) : SeparationState
}

object NoStemSeparator : StemSeparator {
    override val available = false
    override suspend fun separate(trackId: String, sourceUri: String, format: AudioFormat, onProgress: (Float) -> Boolean) =
        StemSeparation.Failed("indisponível")
    override fun owns(uri: String) = false
    override fun delete(uri: String) = Unit
}
