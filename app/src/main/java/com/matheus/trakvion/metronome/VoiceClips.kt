package com.matheus.trakvion.metronome

import com.matheus.trakvion.audio.wav.PcmEncoding
import com.matheus.trakvion.audio.wav.WavInfo
import com.matheus.trakvion.audio.wav.WavParseResult
import com.matheus.trakvion.audio.wav.WavParser
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

/**
 * Idioma da contagem do metrônomo (Etapa 4.12): as palavras de 1 a 12, faladas pelo leitor de texto
 * do aparelho e guardadas pelo app.
 */
enum class CountLanguage(val tag: String, val words: List<String>) {
    Portuguese("pt-BR", listOf("um", "dois", "três", "quatro", "cinco", "seis", "sete", "oito", "nove", "dez", "onze", "doze")),
    English("en-US", listOf("one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "eleven", "twelve")),
}

/** Resultado de carregar as vozes de um idioma. */
sealed interface VoiceLoadResult {
    /** Vozes de 1 a 12 (as que faltarem ficam de fora; o motor usa o click nelas). */
    data class Ready(val clips: Map<Int, VoiceClip>) : VoiceLoadResult
    /** O leitor de texto do aparelho não tem esse idioma (ou falta baixar a voz). */
    data object LanguageUnavailable : VoiceLoadResult
    /** Sem leitor de texto ou falha ao gerar. */
    data object Failed : VoiceLoadResult
}

/** Voz de um número, mono, pronta para o motor (o motor reamostra para a taxa da saída). */
class VoiceClip(val samples: FloatArray, val sampleRate: Int) {
    val durationMs: Long get() = if (sampleRate > 0) samples.size * 1000L / sampleRate else 0
}

/**
 * Preparo das vozes geradas pelo leitor de texto: decodifica o WAV, corta o silêncio do começo
 * (a palavra começa na batida) e do fim, faz um fade curto no fim e iguala o volume.
 */
object VoiceClipMath {
    /** Abaixo disto (relativo ao pico da palavra) conta como silêncio. */
    const val SILENCE_BELOW_DB = -35f
    /** Mantido antes do começo da palavra, para não cortar o ataque. */
    const val PRE_ROLL_MS = 3
    /** Fade no fim, depois do corte. */
    const val TAIL_FADE_MS = 15
    /** Pico final de todas as vozes. */
    const val TARGET_PEAK = 0.8f

    /** Decodifica um WAV inteiro (bytes do arquivo) em amostras mono; nulo se não for PCM legível. */
    fun decodeWav(bytes: ByteArray): VoiceClip? {
        val result = WavParser.parse({ offset, length ->
            if (offset >= bytes.size) ByteArray(0)
            else bytes.copyOfRange(offset.toInt(), min(bytes.size.toLong(), offset + length).toInt())
        }, bytes.size.toLong())
        val info = (result as? WavParseResult.Success)?.info ?: return null
        return VoiceClip(decodePcm(bytes, info), info.sampleRate)
    }

    /** Amostras mono (média dos canais) dos dados PCM de [info] dentro de [bytes]. */
    fun decodePcm(bytes: ByteArray, info: WavInfo): FloatArray {
        val bytesPerSample = info.encoding.bitsPerSample / 8
        val frames = min(info.frameCount, (bytes.size - info.dataOffset) / info.blockAlign).toInt().coerceAtLeast(0)
        val out = FloatArray(frames)
        for (frame in 0 until frames) {
            var sum = 0f
            for (channel in 0 until info.channels) {
                val at = (info.dataOffset + frame.toLong() * info.blockAlign + channel * bytesPerSample).toInt()
                sum += sample(bytes, at, info.encoding)
            }
            out[frame] = sum / info.channels
        }
        return out
    }

    private fun sample(b: ByteArray, at: Int, encoding: PcmEncoding): Float = when (encoding) {
        PcmEncoding.UNSIGNED_8 -> ((b[at].toInt() and 0xFF) - 128) / 128f
        PcmEncoding.SIGNED_16 -> ((b[at].toInt() and 0xFF) or (b[at + 1].toInt() shl 8)).toShort() / 32768f
        PcmEncoding.SIGNED_24 -> {
            val v = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or (b[at + 2].toInt() shl 16)
            v / 8388608f
        }
        PcmEncoding.SIGNED_32 -> {
            val v = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
                ((b[at + 2].toInt() and 0xFF) shl 16) or (b[at + 3].toInt() shl 24)
            v / 2147483648f
        }
        PcmEncoding.FLOAT_32 -> Float.fromBits(
            (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
                ((b[at + 2].toInt() and 0xFF) shl 16) or (b[at + 3].toInt() shl 24),
        )
    }

    /** Corta, faz o fade e iguala o volume. Voz sem som nenhum: nulo. */
    fun prepare(clip: VoiceClip): VoiceClip? {
        val s = clip.samples
        val peak = s.maxOfOrNull { abs(it) } ?: return null
        if (peak <= 1e-4f) return null
        val threshold = peak * Math.pow(10.0, SILENCE_BELOW_DB / 20.0).toFloat()
        val first = s.indexOfFirst { abs(it) >= threshold }
        val last = s.indexOfLast { abs(it) >= threshold }
        val start = max(0, first - clip.sampleRate * PRE_ROLL_MS / 1000)
        val end = last + 1
        val gain = TARGET_PEAK / peak
        val out = FloatArray(end - start) { s[start + it] * gain }
        val fade = min(out.size, clip.sampleRate * TAIL_FADE_MS / 1000)
        for (i in 0 until fade) out[out.size - fade + i] *= (fade - i).toFloat() / fade
        return VoiceClip(out, clip.sampleRate)
    }

    /** Nível em dBFS do pico (diagnóstico). */
    fun peakDb(samples: FloatArray): Float {
        val peak = samples.maxOfOrNull { abs(it) } ?: 0f
        return if (peak <= 0f) Float.NEGATIVE_INFINITY else 20f * log10(peak)
    }
}
