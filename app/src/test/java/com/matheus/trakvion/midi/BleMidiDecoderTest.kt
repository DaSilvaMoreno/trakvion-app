package com.matheus.trakvion.midi

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class BleMidiDecoderTest {

    private fun decode(vararg bytes: Int): List<Int> =
        BleMidiDecoder.decode(ByteArray(bytes.size) { bytes[it].toByte() }).map { it.toInt() and 0xFF }

    @Test
    fun `tira cabecalho e tempos e mantem running status`() {
        // Cabeçalho, tempo, nota 60; running status sem tempo; tempo + running status; tempo + CC.
        assertEquals(
            listOf(0x90, 60, 100, 62, 90, 64, 0, 0xB0, 80, 127),
            decode(0x80, 0x81, 0x90, 60, 100, 62, 90, 0x82, 64, 0, 0x83, 0xB0, 80, 127),
        )
    }

    @Test
    fun `mmc em sysex chega inteiro mesmo dividido em dois pacotes`() {
        val first = decode(0x80, 0x81, 0xF0, 0x7F, 0x7F)
        val second = decode(0x80, 0x06, 0x02, 0x81, 0xF7)  // Continuação: só dados; F7 com tempo.
        val events = mutableListOf<MidiEvent>()
        val parser = MidiParser()
        listOf(first, second).forEach { bytes -> parser.parse(ByteArray(bytes.size) { bytes[it].toByte() }) { events += it } }
        assertEquals(listOf(MidiEvent.MachineControl(2)), events)
    }

    @Test
    fun `pacote invalido nao da nada`() {
        assertArrayEquals(ByteArray(0), BleMidiDecoder.decode(ByteArray(0)))
        assertArrayEquals(ByteArray(0), BleMidiDecoder.decode(byteArrayOf(0x10, 0x90.toByte(), 60, 100)))  // Sem cabeçalho.
    }
}
