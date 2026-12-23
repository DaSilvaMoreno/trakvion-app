package com.matheus.trakvion.audio.convert

import com.matheus.trakvion.audio.wav.PcmEncoding
import com.matheus.trakvion.audio.wav.WavParseResult
import com.matheus.trakvion.audio.wav.WavParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

class WavWriterTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun parse(file: File) = RandomAccessFile(file, "r").use { raf ->
        WavParser.parse({ offset, length ->
            raf.seek(offset)
            val bytes = ByteArray(minOf(length.toLong(), raf.length() - offset).toInt().coerceAtLeast(0))
            raf.readFully(bytes)
            bytes
        }, raf.length())
    }

    /** Amostras de 16 bits (com sinal) a partir do byte 44. */
    private fun samples16(file: File): List<Int> {
        val b = file.readBytes()
        return (44 until b.size step 2).map { ((b[it].toInt() and 0xFF) or (b[it + 1].toInt() shl 8)).toShort().toInt() }
    }

    @Test
    fun `16 bits estereo lido de volta pelo leitor do app`() {
        val file = folder.newFile("a.wav")
        val writer = WavWriter(file, 44_100, 2, 16)
        writer.writePcm16(shortArrayOf(1, -1, 1000, -1000, 32767, -32768))
        assertEquals(3L, writer.finish())
        val info = (parse(file) as WavParseResult.Success).info
        assertEquals(PcmEncoding.SIGNED_16, info.encoding)
        assertEquals(2, info.channels)
        assertEquals(44_100, info.sampleRate)
        assertEquals(3L, info.frameCount)
        assertEquals(listOf(1, -1, 1000, -1000, 32767, -32768), samples16(file))  // 16 → 16 bits: sem perda.
    }

    @Test
    fun `corta o atraso do comeco e o enchimento do fim`() {
        val file = folder.newFile("b.wav")
        // Mono, 2 quadros de atraso: chegam em pedaços (1 e depois 5 amostras).
        val writer = WavWriter(file, 48_000, 1, 16, skipStartFrames = 2)
        writer.writeFloat(floatArrayOf(0.9f))
        writer.writeFloat(floatArrayOf(0.9f, 0.5f, -0.5f, 0.25f, 0.9f))
        assertEquals(3L, writer.finish(dropEndFrames = 1))  // Sobram 0,5 / −0,5 / 0,25.
        // 0,5 × 32767 = 16383,5 → 16384; −16383,5 → −16383 (arredonda para cima); 0,25 → 8191,75 → 8192.
        assertEquals(listOf(16384, -16383, 8192), samples16(file))
        assertEquals(3L, (parse(file) as WavParseResult.Success).info.frameCount)
    }

    @Test
    fun `24 bits do flac e valores fora da faixa sao limitados`() {
        val file = folder.newFile("c.wav")
        val writer = WavWriter(file, 96_000, 2, 24)
        writer.writeFloat(floatArrayOf(1.5f, -2f, 0.5f, 0f))
        assertEquals(2L, writer.finish())
        val info = (parse(file) as WavParseResult.Success).info
        assertEquals(PcmEncoding.SIGNED_24, info.encoding)
        assertEquals(2L, info.frameCount)
        val b = file.readBytes()
        fun s24(at: Int) = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or (b[at + 2].toInt() shl 16)
        assertEquals(8_388_607, s24(44))   // 1,5 → máximo.
        assertEquals(-8_388_607, s24(47))  // −2 → mínimo.
        assertEquals(4_194_304, s24(50))   // 0,5.
        assertEquals(0, s24(53))
    }

    @Test
    fun `cortar mais do que existe deixa o arquivo vazio e valido`() {
        val file = folder.newFile("d.wav")
        val writer = WavWriter(file, 44_100, 1, 16, skipStartFrames = 10)
        writer.writePcm16(shortArrayOf(1, 2, 3))
        assertEquals(0L, writer.finish(dropEndFrames = 5))
        assertEquals(44L, file.length())
        assertTrue(WavWriter.estimatedBytes(60_000, 48_000, 2, 16) > 11_000_000)  // ~11 MB por minuto estéreo.
    }
}
