package com.matheus.trakvion.audio.wav

/**
 * Codificações de amostra PCM suportadas pelo decodificador nativo.
 * [nativeCode] é o valor enviado ao motor C++ (ver engine/PcmConvert.h).
 */
enum class PcmEncoding(val nativeCode: Int, val bitsPerSample: Int) {
    UNSIGNED_8(1, 8),
    SIGNED_16(2, 16),
    SIGNED_24(3, 24),
    SIGNED_32(4, 32),
    FLOAT_32(5, 32),
}

/** Informações extraídas do cabeçalho de um arquivo WAV. */
data class WavInfo(
    val encoding: PcmEncoding,
    val channels: Int,
    val sampleRate: Int,
    val blockAlign: Int,
    /** Posição do primeiro byte de áudio no arquivo. */
    val dataOffset: Long,
    /** Bytes de áudio realmente presentes (limitados ao tamanho do arquivo). */
    val dataBytes: Long,
    val frameCount: Long,
    /** O cabeçalho declara mais dados do que o arquivo contém (arquivo cortado ou gravação incompleta). */
    val truncated: Boolean,
) {
    val durationMs: Long get() = frameCount * 1000 / sampleRate
}

sealed interface WavError {
    data object NotRiff : WavError
    data object NotWave : WavError
    data object Rf64NotSupported : WavError
    data object MissingFormatChunk : WavError
    data object MissingDataChunk : WavError
    data object EmptyData : WavError
    /** Ex.: 2 = ADPCM, 6/7 = A-law/µ-law, 0x55 = MP3 dentro de WAV. */
    data class UnsupportedFormatTag(val tag: Int) : WavError
    data class UnsupportedBitDepth(val bits: Int, val floatingPoint: Boolean) : WavError
    data class InvalidHeader(val detail: String) : WavError
    data object Unreadable : WavError
}

sealed interface WavParseResult {
    data class Success(val info: WavInfo) : WavParseResult
    data class Failure(val error: WavError) : WavParseResult
}

/** Lê até [length] bytes a partir de [offset]. Devolve menos no fim do arquivo e `null` em erro de leitura. */
fun interface ByteReader {
    fun read(offset: Long, length: Int): ByteArray?
}

/**
 * Leitor de cabeçalho RIFF/WAVE. Percorre os chunks até encontrar "fmt " e "data", ignorando
 * os demais (LIST, bext, cue, etc.). Não lê as amostras de áudio.
 */
object WavParser {

    private const val FORMAT_PCM = 1
    private const val FORMAT_IEEE_FLOAT = 3
    private const val FORMAT_EXTENSIBLE = 0xFFFE
    private const val MAX_CHUNKS = 1024

    fun parse(reader: ByteReader, fileSize: Long): WavParseResult {
        val header = reader.read(0, 12) ?: return fail(WavError.Unreadable)
        if (header.size < 12) return fail(WavError.NotRiff)
        when (header.fourCc(0)) {
            "RIFF" -> Unit
            "RF64" -> return fail(WavError.Rf64NotSupported)
            else -> return fail(WavError.NotRiff)
        }
        if (header.fourCc(8) != "WAVE") return fail(WavError.NotWave)

        var format: FormatChunk? = null
        var dataOffset = -1L
        var declaredDataBytes = 0L
        var position = 12L
        var chunks = 0

        while (position + 8 <= fileSize && chunks++ < MAX_CHUNKS) {
            val chunkHeader = reader.read(position, 8) ?: return fail(WavError.Unreadable)
            if (chunkHeader.size < 8) break
            val id = chunkHeader.fourCc(0)
            val size = chunkHeader.uInt32(4)
            val bodyOffset = position + 8

            when (id) {
                "fmt " -> {
                    if (size < 16) return fail(WavError.InvalidHeader("chunk fmt com $size bytes"))
                    val body = reader.read(bodyOffset, minOf(size, 64L).toInt()) ?: return fail(WavError.Unreadable)
                    if (body.size < 16) return fail(WavError.InvalidHeader("chunk fmt incompleto"))
                    format = FormatChunk.from(body)
                }
                "data" -> {
                    dataOffset = bodyOffset
                    declaredDataBytes = size
                    if (format != null) break
                }
            }
            position = bodyOffset + size + (size and 1L)
        }

        val fmt = format ?: return fail(WavError.MissingFormatChunk)
        if (dataOffset < 0) return fail(WavError.MissingDataChunk)

        val encoding = when (val resolved = resolveEncoding(fmt)) {
            is EncodingResolution.Ok -> resolved.encoding
            is EncodingResolution.Error -> return fail(resolved.error)
        }
        if (fmt.channels !in 1..32) return fail(WavError.InvalidHeader("${fmt.channels} canais"))
        if (fmt.sampleRate !in 1_000..768_000) return fail(WavError.InvalidHeader("taxa de ${fmt.sampleRate} Hz"))
        val expectedBlockAlign = fmt.channels * (encoding.bitsPerSample / 8)
        if (fmt.blockAlign != expectedBlockAlign) {
            return fail(WavError.InvalidHeader("blockAlign ${fmt.blockAlign}, esperado $expectedBlockAlign"))
        }

        val available = (fileSize - dataOffset).coerceAtLeast(0)
        val truncated = declaredDataBytes > available
        val dataBytes = minOf(declaredDataBytes, available)
        val frames = dataBytes / fmt.blockAlign
        if (frames == 0L) return fail(WavError.EmptyData)

        return WavParseResult.Success(
            WavInfo(
                encoding = encoding,
                channels = fmt.channels,
                sampleRate = fmt.sampleRate,
                blockAlign = fmt.blockAlign,
                dataOffset = dataOffset,
                dataBytes = frames * fmt.blockAlign,
                frameCount = frames,
                truncated = truncated,
            )
        )
    }

    private fun resolveEncoding(fmt: FormatChunk): EncodingResolution {
        val tag = if (fmt.tag == FORMAT_EXTENSIBLE) {
            fmt.subFormatTag ?: return EncodingResolution.Error(WavError.InvalidHeader("WAVE_FORMAT_EXTENSIBLE sem subformato"))
        } else {
            fmt.tag
        }
        val encoding = when (tag) {
            FORMAT_PCM -> when (fmt.bitsPerSample) {
                8 -> PcmEncoding.UNSIGNED_8
                16 -> PcmEncoding.SIGNED_16
                24 -> PcmEncoding.SIGNED_24
                32 -> PcmEncoding.SIGNED_32
                else -> return EncodingResolution.Error(WavError.UnsupportedBitDepth(fmt.bitsPerSample, false))
            }
            FORMAT_IEEE_FLOAT -> when (fmt.bitsPerSample) {
                32 -> PcmEncoding.FLOAT_32
                else -> return EncodingResolution.Error(WavError.UnsupportedBitDepth(fmt.bitsPerSample, true))
            }
            else -> return EncodingResolution.Error(WavError.UnsupportedFormatTag(tag))
        }
        return EncodingResolution.Ok(encoding)
    }

    private fun fail(error: WavError) = WavParseResult.Failure(error)

    private sealed interface EncodingResolution {
        data class Ok(val encoding: PcmEncoding) : EncodingResolution
        data class Error(val error: WavError) : EncodingResolution
    }

    private class FormatChunk(
        val tag: Int,
        val channels: Int,
        val sampleRate: Int,
        val blockAlign: Int,
        val bitsPerSample: Int,
        val subFormatTag: Int?,
    ) {
        companion object {
            fun from(body: ByteArray): FormatChunk {
                val tag = body.uInt16(0)
                // WAVE_FORMAT_EXTENSIBLE: os 2 primeiros bytes do GUID do subformato trazem o código real.
                val subFormat = if (tag == FORMAT_EXTENSIBLE && body.size >= 26) body.uInt16(24) else null
                return FormatChunk(
                    tag = tag,
                    channels = body.uInt16(2),
                    sampleRate = body.uInt32(4).toInt(),
                    blockAlign = body.uInt16(12),
                    bitsPerSample = body.uInt16(14),
                    subFormatTag = subFormat,
                )
            }
        }
    }
}

private fun ByteArray.fourCc(offset: Int): String =
    String(CharArray(4) { (this[offset + it].toInt() and 0xFF).toChar() })

private fun ByteArray.uInt16(offset: Int): Int =
    (this[offset].toInt() and 0xFF) or ((this[offset + 1].toInt() and 0xFF) shl 8)

private fun ByteArray.uInt32(offset: Int): Long =
    (this[offset].toLong() and 0xFF) or
        ((this[offset + 1].toLong() and 0xFF) shl 8) or
        ((this[offset + 2].toLong() and 0xFF) shl 16) or
        ((this[offset + 3].toLong() and 0xFF) shl 24)
