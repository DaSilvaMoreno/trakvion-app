package com.matheus.trakvion.audio.wav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class WavParserTest {

    /** Monta um WAV em memória com chunks arbitrários. */
    private class WavBuilder {
        private val chunks = ByteArrayOutputStream()
        private var riffId = "RIFF"
        private var waveId = "WAVE"

        fun riffId(id: String) = apply { riffId = id }
        fun waveId(id: String) = apply { waveId = id }

        fun fmt(tag: Int, channels: Int, rate: Int, bits: Int, blockAlign: Int = channels * bits / 8) = apply {
            val body = ByteArrayOutputStream().apply {
                le16(tag); le16(channels); le32(rate.toLong()); le32(rate.toLong() * blockAlign); le16(blockAlign); le16(bits)
            }.toByteArray()
            chunk("fmt ", body)
        }

        fun fmtExtensible(subFormat: Int, channels: Int, rate: Int, bits: Int) = apply {
            val blockAlign = channels * bits / 8
            val body = ByteArrayOutputStream().apply {
                le16(0xFFFE); le16(channels); le32(rate.toLong()); le32(rate.toLong() * blockAlign); le16(blockAlign); le16(bits)
                le16(22); le16(bits); le32(3)
                le16(subFormat); write(ByteArray(14))
            }.toByteArray()
            chunk("fmt ", body)
        }

        fun chunk(id: String, body: ByteArray, declaredSize: Long = body.size.toLong()) = apply {
            chunks.write(id.toByteArray(Charsets.US_ASCII))
            chunks.le32(declaredSize)
            chunks.write(body)
            if (body.size % 2 == 1) chunks.write(0)
        }

        fun build(): ByteArray {
            val content = chunks.toByteArray()
            return ByteArrayOutputStream().apply {
                write(riffId.toByteArray(Charsets.US_ASCII)); le32(4L + content.size)
                write(waveId.toByteArray(Charsets.US_ASCII)); write(content)
            }.toByteArray()
        }
    }

    private fun parse(bytes: ByteArray): WavParseResult =
        WavParser.parse({ offset, length ->
            if (offset >= bytes.size) ByteArray(0)
            else bytes.copyOfRange(offset.toInt(), minOf(bytes.size, offset.toInt() + length))
        }, bytes.size.toLong())

    private fun success(bytes: ByteArray) = (parse(bytes) as WavParseResult.Success).info
    private fun failure(bytes: ByteArray) = (parse(bytes) as WavParseResult.Failure).error

    @Test
    fun `le o mesmo layout dos WAVs do tablet com chunk clm de tamanho impar`() {
        // Cabeçalho real de Flauta.wav: PCM 16 bits mono 44,1 kHz, chunk "clm " de 39 bytes antes de "data".
        val bytes = WavBuilder()
            .fmt(tag = 1, channels = 1, rate = 44_100, bits = 16)
            .chunk("clm ", ByteArray(39) { 0x41 })
            .chunk("data", ByteArray(65_536))
            .build()

        val info = success(bytes)

        assertEquals(65_628, bytes.size)
        assertEquals(PcmEncoding.SIGNED_16, info.encoding)
        assertEquals(1, info.channels)
        assertEquals(44_100, info.sampleRate)
        assertEquals(92L, info.dataOffset)
        assertEquals(32_768L, info.frameCount)
        assertEquals(743L, info.durationMs)
        assertFalse(info.truncated)
    }

    @Test
    fun `reconhece todas as profundidades suportadas`() {
        assertEquals(PcmEncoding.UNSIGNED_8, success(WavBuilder().fmt(1, 2, 22_050, 8).chunk("data", ByteArray(8)).build()).encoding)
        assertEquals(PcmEncoding.SIGNED_24, success(WavBuilder().fmt(1, 2, 48_000, 24).chunk("data", ByteArray(12)).build()).encoding)
        assertEquals(PcmEncoding.SIGNED_32, success(WavBuilder().fmt(1, 1, 96_000, 32).chunk("data", ByteArray(8)).build()).encoding)
        assertEquals(PcmEncoding.FLOAT_32, success(WavBuilder().fmt(3, 2, 48_000, 32).chunk("data", ByteArray(16)).build()).encoding)
    }

    @Test
    fun `entende WAVE_FORMAT_EXTENSIBLE`() {
        val info = success(WavBuilder().fmtExtensible(subFormat = 1, channels = 2, rate = 48_000, bits = 24).chunk("data", ByteArray(60)).build())

        assertEquals(PcmEncoding.SIGNED_24, info.encoding)
        assertEquals(10L, info.frameCount)
    }

    @Test
    fun `marca arquivo truncado e usa apenas os bytes existentes`() {
        val bytes = WavBuilder().fmt(1, 2, 44_100, 16).chunk("data", ByteArray(402), declaredSize = 100_000).build()

        val info = success(bytes)

        assertTrue(info.truncated)
        assertEquals(100L, info.frameCount)
        assertEquals(400L, info.dataBytes)
    }

    @Test
    fun `rejeita formatos e cabecalhos invalidos`() {
        assertEquals(WavError.NotRiff, failure("abc".toByteArray()))
        assertEquals(WavError.NotRiff, failure(WavBuilder().riffId("JUNK").fmt(1, 1, 44_100, 16).build()))
        assertEquals(WavError.Rf64NotSupported, failure(WavBuilder().riffId("RF64").fmt(1, 1, 44_100, 16).build()))
        assertEquals(WavError.NotWave, failure(WavBuilder().waveId("AVI ").build()))
        assertEquals(WavError.MissingFormatChunk, failure(WavBuilder().chunk("data", ByteArray(4)).build()))
        assertEquals(WavError.MissingDataChunk, failure(WavBuilder().fmt(1, 1, 44_100, 16).build()))
        assertEquals(WavError.EmptyData, failure(WavBuilder().fmt(1, 1, 44_100, 16).chunk("data", ByteArray(0)).build()))
        assertEquals(WavError.UnsupportedFormatTag(2), failure(WavBuilder().fmt(2, 1, 44_100, 4, blockAlign = 256).chunk("data", ByteArray(512)).build()))
        assertEquals(WavError.UnsupportedBitDepth(12, false), failure(WavBuilder().fmt(1, 1, 44_100, 12, blockAlign = 2).chunk("data", ByteArray(4)).build()))
        assertEquals(WavError.UnsupportedBitDepth(64, true), failure(WavBuilder().fmt(3, 1, 44_100, 64).chunk("data", ByteArray(16)).build()))
        assertTrue(failure(WavBuilder().fmt(1, 2, 44_100, 16, blockAlign = 3).chunk("data", ByteArray(12)).build()) is WavError.InvalidHeader)
    }

    @Test
    fun `falha de leitura vira Unreadable`() {
        assertEquals(WavError.Unreadable, (WavParser.parse({ _, _ -> null }, 100) as WavParseResult.Failure).error)
    }
}

private fun ByteArrayOutputStream.le16(value: Int) {
    write(value and 0xFF); write((value shr 8) and 0xFF)
}

private fun ByteArrayOutputStream.le32(value: Long) {
    for (shift in 0 until 32 step 8) write(((value shr shift) and 0xFF).toInt())
}
