package com.matheus.trakvion.playback

import android.content.Context
import com.matheus.trakvion.audio.AudioFormat
import com.matheus.trakvion.audio.convert.AudioConverter
import com.matheus.trakvion.audio.convert.ConversionResult
import com.matheus.trakvion.audio.convert.DecodeResult
import com.matheus.trakvion.audio.convert.PcmSink
import com.matheus.trakvion.audio.wav.PcmEncoding
import com.matheus.trakvion.audio.wav.WavInfo
import kotlin.math.roundToInt

class AndroidDirectTrackDecoder(context: Context, private val opener: AudioSourceOpener) : DirectTrackDecoder {
    private val converter = AudioConverter(context)

    override suspend fun decode(uri: String, format: AudioFormat, memoryBudget: MemoryBudget): DirectDecode =
        if (format == AudioFormat.MP3) openMp3(uri) else decodeToMemory(uri, memoryBudget)

    /** MP3: só lê os cabeçalhos agora (duração e índice da busca); o áudio é decodificado tocando. */
    private fun openMp3(uri: String): DirectDecode {
        val file = opener.open(uri) ?: return DirectDecode.Failed("não abriu o arquivo")
        val handle = try {
            NativeBridge.nativeMp3Open(file.nativeFd, file.sizeBytes)
        } finally {
            file.close()  // O motor ficou com uma cópia própria do descritor.
        }
        // Erro = 0 ou um código pequeno; um ponteiro válido pode vir negativo no arm64.
        if (handle in -1000L..0L) return DirectDecode.Failed("MP3 inválido ou ilegível ($handle)")
        val info = LongArray(3).also { NativeBridge.nativeMp3Info(handle, it) }
        val rate = info[0].toInt()
        val channels = info[1].toInt()
        val frames = info[2]
        return DirectDecode.Ready(
            Mp3AudioSource(handle, frames * channels * 2),
            WavInfo(
                encoding = PcmEncoding.SIGNED_16,
                channels = channels,
                sampleRate = rate,
                blockAlign = channels * 2,
                dataOffset = 0,
                dataBytes = frames * channels * 2,
                frameCount = frames,
                truncated = false,
            ),
        )
    }

    private suspend fun decodeToMemory(uri: String, memoryBudget: MemoryBudget): DirectDecode {
        var durationUs = 0L
        var noMemory: Long? = null
        val result = converter.decode(
            uri,
            onProgress = {},
            check = { info ->
                durationUs = info.durationUs
                val needed = capacityFrames(info.durationUs, info.sampleRate) * info.channels * 2
                when {
                    info.durationUs <= 0 -> ConversionResult.Failed("o arquivo não informa a duração")
                    needed > memoryBudget.availableBytes() -> {
                        noMemory = needed
                        ConversionResult.Failed("sem memória")
                    }
                    else -> null
                }
            },
            openSink = { rate, channels, skipStart ->
                val capacity = capacityFrames(durationUs, rate)
                val buffer = NativeBridge.nativePcmBufferCreate(capacity * channels * 2)
                if (buffer == 0L) {
                    noMemory = capacity * channels * 2
                    throw IllegalStateException("sem memória")
                }
                MemorySink(buffer, rate, channels, skipStart, capacity)
            },
        )
        noMemory?.let { return DirectDecode.NoMemory(it) }
        return when (result) {
            is DecodeResult.Stopped -> DirectDecode.Failed((result.result as? ConversionResult.Failed)?.reason ?: "erro")
            is DecodeResult.Done -> {
                val sink = result.sink
                val bytes = result.frames * sink.channels * 2
                DirectDecode.Ready(
                    MemoryAudioSource(sink.takeBuffer(), bytes),
                    WavInfo(
                        encoding = PcmEncoding.SIGNED_16,
                        channels = sink.channels,
                        sampleRate = sink.sampleRate,
                        blockAlign = sink.channels * 2,
                        dataOffset = 0,
                        dataBytes = bytes,
                        frameCount = result.frames,
                        truncated = sink.overflowed,
                    ),
                )
            }
        }
    }

    /** Duração declarada com folga (MP3 VBR costuma declarar um pouco menos do que tem). */
    private fun capacityFrames(durationUs: Long, rate: Int): Long =
        durationUs * rate / 1_000_000 * 102 / 100 + rate * 2L

    /** Grava na memória nativa; o que passar da capacidade é cortado ([overflowed]). */
    private class MemorySink(
        private var buffer: Long,
        override val sampleRate: Int,
        override val channels: Int,
        skipStartFrames: Long,
        capacityFrames: Long,
    ) : PcmSink {
        private val capacitySamples = capacityFrames * channels
        private var skipSamples = skipStartFrames * channels
        private var written = 0L
        private var shorts = ShortArray(0)
        var overflowed = false
            private set

        override fun writeFloat(samples: FloatArray, count: Int) {
            if (shorts.size < count) shorts = ShortArray(count)
            for (i in 0 until count) shorts[i] = (samples[i].coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
            writePcm16(shorts, count)
        }

        override fun writePcm16(samples: ShortArray, count: Int) {
            val skipped = minOf(skipSamples, count.toLong()).toInt()
            skipSamples -= skipped
            var n = count - skipped
            if (n <= 0) return
            if (written + n > capacitySamples) {
                overflowed = true
                n = (capacitySamples - written).toInt()
                if (n <= 0) return
            }
            val chunk = if (skipped == 0) samples else samples.copyOfRange(skipped, skipped + n)
            check(NativeBridge.nativePcmBufferWrite(buffer, written * 2, chunk, n)) { "falha ao gravar na memória" }
            written += n
        }

        override fun finish(dropEndFrames: Long): Long {
            val frames = (written / channels - dropEndFrames).coerceAtLeast(0)
            written = frames * channels
            return frames
        }

        fun takeBuffer(): Long = buffer.also { buffer = 0L }

        override fun close() {
            if (buffer != 0L) {
                NativeBridge.nativePcmBufferDestroy(buffer)
                buffer = 0L
            }
        }
    }
}
