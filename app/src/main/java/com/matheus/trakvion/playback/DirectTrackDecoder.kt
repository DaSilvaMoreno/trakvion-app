package com.matheus.trakvion.playback

import com.matheus.trakvion.audio.AudioFormat
import com.matheus.trakvion.audio.wav.ByteReader
import com.matheus.trakvion.audio.wav.WavInfo

/**
 * Faixa em outro formato tocada direto, sem cópia WAV. MP3: o motor decodifica aos poucos enquanto
 * toca (streaming, pouca memória). Outros formatos: o arquivo inteiro é decodificado para a memória
 * do motor a cada carga da música (≈ 10 MB por minuto em estéreo, e mais tempo de carga).
 */
fun interface DirectTrackDecoder {
    suspend fun decode(uri: String, format: AudioFormat, memoryBudget: MemoryBudget): DirectDecode
}

sealed interface DirectDecode {
    /** [source] é um [Mp3AudioSource] ou [MemoryAudioSource]; fechar sem entregar ao motor libera. */
    class Ready(val source: OpenedAudioSource, val wav: WavInfo) : DirectDecode
    data class Failed(val reason: String) : DirectDecode
    data class NoMemory(val neededBytes: Long) : DirectDecode
}

/** Sem leitura direta (testes). */
object NoDirectTrackDecoder : DirectTrackDecoder {
    override suspend fun decode(uri: String, format: AudioFormat, memoryBudget: MemoryBudget) = DirectDecode.Failed("indisponível")
}

/** MP3 aberto pelo motor (minimp3) para streaming; [NativeBridge.nativeStagingAddMp3Track] assume o handle. */
class Mp3AudioSource internal constructor(private var handle: Long, override val sizeBytes: Long) : OpenedAudioSource {
    override val nativeFd: Int get() = -1
    override val reader = ByteReader { _, _ -> null }

    fun takeHandle(): Long = handle.also { handle = 0L }

    override fun close() {
        if (handle != 0L) {
            NativeBridge.nativeMp3Close(handle)
            handle = 0L
        }
    }
}

/** PCM de 16 bits na memória nativa, entregue ao motor por [NativeBridge.nativeStagingAddMemoryTrack]. */
class MemoryAudioSource internal constructor(private var buffer: Long, override val sizeBytes: Long) : OpenedAudioSource {
    override val nativeFd: Int get() = -1
    override val reader = ByteReader { _, _ -> null }

    /** Passa o buffer ao motor (que vira dono dele). */
    fun takeBuffer(): Long = buffer.also { buffer = 0L }

    override fun close() {
        if (buffer != 0L) {
            NativeBridge.nativePcmBufferDestroy(buffer)
            buffer = 0L
        }
    }
}
