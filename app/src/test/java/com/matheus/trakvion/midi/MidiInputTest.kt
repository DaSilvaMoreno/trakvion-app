package com.matheus.trakvion.midi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MidiInputTest {

    private fun parse(vararg bytes: Int): List<MidiEvent> {
        val events = mutableListOf<MidiEvent>()
        MidiParser().parse(ByteArray(bytes.size) { bytes[it].toByte() }) { events += it }
        return events
    }

    @Test
    fun `le nota cc e program change com running status e tempo real no meio`() {
        val events = parse(
            0x90, 60, 100,     // Nota 60 canal 1.
            62, 0,             // Running status: nota 62 com velocidade 0 = solta.
            0xB3, 64, 0xF8, 127,  // CC 64 canal 4, com um clock no meio da mensagem.
            0xC0, 5,           // Program Change 5.
            0xF0, 1, 2, 3, 0xF7,  // SysEx: ignorado.
            0x80, 60, 0,       // Nota solta.
        )
        assertEquals(
            listOf(
                MidiEvent.NoteOn(1, 60, 100),
                MidiEvent.NoteOff(1, 62),
                MidiEvent.ControlChange(4, 64, 127),
                MidiEvent.ProgramChange(1, 5),
                MidiEvent.NoteOff(1, 60),
            ),
            events,
        )
    }

    @Test
    fun `botoes de transporte mmc viram botoes que da para aprender`() {
        // Play e Stop de um teclado controlador (MMC), com outro SysEx qualquer no meio.
        val events = parse(0xF0, 0x7F, 0x7F, 0x06, 0x02, 0xF7, 0xF0, 0x43, 0x10, 0x4C, 0xF7, 0xF0, 0x7F, 0x00, 0x06, 0x01, 0xF7)
        assertEquals(listOf(MidiEvent.MachineControl(2), MidiEvent.MachineControl(1)), events)
        var now = 0L
        val input = MidiInput { now }
        input.startLearning(MidiAction.PlayPause)
        input.onEvent(MidiEvent.MachineControl(2))
        now += 1_000
        assertEquals(MidiInputResult.Fire(MidiAction.PlayPause), input.onEvent(MidiEvent.MachineControl(2)))
        assertEquals(input.mapping, MidiMapping.decode(input.mapping.encode()))  // Salvo e lido de volta.
    }

    @Test
    fun `mensagem dividida entre dois pacotes`() {
        val parser = MidiParser()
        val events = mutableListOf<MidiEvent>()
        parser.parse(byteArrayOf(0xB0.toByte(), 80)) { events += it }
        parser.parse(byteArrayOf(127)) { events += it }
        assertEquals(listOf(MidiEvent.ControlChange(1, 80, 127)), events)
    }

    @Test
    fun `so o pisar conta`() {
        assertEquals(MidiTrigger(MidiTrigger.Kind.Note, 1, 60), MidiTrigger.pressOf(MidiEvent.NoteOn(1, 60, 1)))
        assertNull(MidiTrigger.pressOf(MidiEvent.NoteOff(1, 60)))
        assertEquals(MidiTrigger(MidiTrigger.Kind.Control, 2, 80), MidiTrigger.pressOf(MidiEvent.ControlChange(2, 80, 64)))
        assertNull(MidiTrigger.pressOf(MidiEvent.ControlChange(2, 80, 63)))  // Soltar o botão (CC baixo).
        assertEquals(MidiTrigger(MidiTrigger.Kind.Program, 1, 3), MidiTrigger.pressOf(MidiEvent.ProgramChange(1, 3)))
    }

    @Test
    fun `aprender liga o botao e move de outra acao`() {
        var now = 0L
        val input = MidiInput { now }
        input.startLearning(MidiAction.PlayPause)
        val pedal = MidiEvent.ControlChange(1, 80, 127)
        assertEquals(MidiInputResult.Learned(MidiAction.PlayPause, MidiTrigger(MidiTrigger.Kind.Control, 1, 80)), input.onEvent(pedal))
        assertNull(input.learning)
        now += 1_000
        assertEquals(MidiInputResult.Fire(MidiAction.PlayPause), input.onEvent(pedal))

        // O mesmo botão aprendido em "Próxima música": sai do Tocar/Pausar.
        input.startLearning(MidiAction.NextSong)
        input.onEvent(pedal)
        assertNull(input.mapping.triggerFor(MidiAction.PlayPause))
        now += 1_000
        assertEquals(MidiInputResult.Fire(MidiAction.NextSong), input.onEvent(pedal))

        // Outro canal é outro botão.
        assertEquals(MidiInputResult.Ignored, input.onEvent(MidiEvent.ControlChange(2, 80, 127)))
        assertEquals(MidiTrigger(MidiTrigger.Kind.Control, 2, 80), input.lastPress)

        input.clear(MidiAction.NextSong)
        now += 1_000
        assertEquals(MidiInputResult.Ignored, input.onEvent(pedal))
    }

    @Test
    fun `repeticao em menos de 150 ms e ignorada`() {
        var now = 10_000L
        val input = MidiInput(MidiMapping().learned(MidiAction.TransposeUp, MidiTrigger(MidiTrigger.Kind.Note, 1, 40))) { now }
        val press = MidiEvent.NoteOn(1, 40, 90)
        assertEquals(MidiInputResult.Fire(MidiAction.TransposeUp), input.onEvent(press))
        now += 80
        assertEquals(MidiInputResult.Ignored, input.onEvent(press))  // Pisou duas vezes sem querer.
        now += MidiInput.REPEAT_GUARD_MS
        assertEquals(MidiInputResult.Fire(MidiAction.TransposeUp), input.onEvent(press))
        assertEquals(MidiInputResult.Ignored, input.onEvent(MidiEvent.NoteOff(1, 40)))  // Soltar não faz nada.
    }

    @Test
    fun `comandos sao salvos e lidos de volta`() {
        val mapping = MidiMapping()
            .learned(MidiAction.Section3, MidiTrigger(MidiTrigger.Kind.Program, 16, 2))
            .learned(MidiAction.TransposeDown, MidiTrigger(MidiTrigger.Kind.Control, 1, 21))
        assertEquals(mapping, MidiMapping.decode(mapping.encode()))
        assertEquals(3, MidiAction.Section3.sectionNumber)
        assertNull(MidiAction.NextSection.sectionNumber)
        assertTrue(MidiMapping.decode(null).triggers.isEmpty())
        assertTrue(MidiMapping.decode("isto não é json").triggers.isEmpty())
        // Ação desconhecida ou canal fora de 1–16: ignorados.
        val odd = """[{"action":"voar","kind":"cc","channel":1,"number":1},{"action":"stop","kind":"cc","channel":17,"number":1},{"action":"stop","kind":"note","channel":1,"number":36}]"""
        assertEquals(mapOf(MidiAction.Stop to MidiTrigger(MidiTrigger.Kind.Note, 1, 36)), MidiMapping.decode(odd).triggers)
    }
}
