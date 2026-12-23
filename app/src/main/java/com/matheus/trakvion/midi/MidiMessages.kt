package com.matheus.trakvion.midi

/**
 * Mensagens de canal que interessam ao controle por pedal (Etapa 4.15). Canal de 1 a 16, como
 * os aparelhos mostram.
 */
sealed interface MidiEvent {
    val channel: Int

    data class NoteOn(override val channel: Int, val note: Int, val velocity: Int) : MidiEvent
    data class NoteOff(override val channel: Int, val note: Int) : MidiEvent
    data class ControlChange(override val channel: Int, val controller: Int, val value: Int) : MidiEvent
    data class ProgramChange(override val channel: Int, val program: Int) : MidiEvent
    /**
     * MMC (MIDI Machine Control, SysEx F0 7F <aparelho> 06 <comando> F7): botões de transporte de
     * teclados controladores (Stop 01, Play 02, Avançar 04, Voltar 05, Rec 06, Pause 09…). Sem canal.
     */
    data class MachineControl(val command: Int) : MidiEvent {
        override val channel: Int get() = 1
    }
}

/**
 * Lê o fluxo de bytes de uma conexão MIDI, com running status (o status pode não se repetir entre
 * mensagens). Mensagens de tempo real (clock, active sensing: F8 a FF) passam sem atrapalhar uma
 * mensagem pela metade; SysEx e outras mensagens de sistema são ignorados. Nota com velocidade 0
 * conta como solta. Um por conexão; não é seguro entre threads.
 */
class MidiParser {
    private var status = 0
    private var firstData = -1
    private var inSysex = false
    // Começo de um SysEx (até 6 bytes bastam para reconhecer o MMC).
    private val sysex = IntArray(6)
    private var sysexLength = 0

    fun parse(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size - offset, emit: (MidiEvent) -> Unit) {
        for (i in offset until offset + count) {
            val b = bytes[i].toInt() and 0xFF
            when {
                b >= 0xF8 -> Unit  // Tempo real: não muda nada.
                b == 0xF0 -> {
                    inSysex = true
                    status = 0
                    sysexLength = 0
                }
                b == 0xF7 -> {
                    if (inSysex) machineControl()?.let(emit)
                    inSysex = false
                }
                inSysex && b < 0x80 -> if (sysexLength < sysex.size) sysex[sysexLength++] = b
                b >= 0xF1 -> {
                    // Outras de sistema cancelam o running status.
                    status = 0
                    firstData = -1
                }
                b >= 0x80 -> {
                    inSysex = false
                    status = b
                    firstData = -1
                }
                inSysex || status == 0 -> Unit  // Dado sem status (ou dentro de SysEx).
                else -> data(b, emit)
            }
        }
    }

    /** O SysEx que acabou é um comando MMC (7F <aparelho> 06 <comando>)? */
    private fun machineControl(): MidiEvent? =
        if (sysexLength >= 4 && sysex[0] == 0x7F && sysex[2] == 0x06) MidiEvent.MachineControl(sysex[3]) else null

    private fun data(b: Int, emit: (MidiEvent) -> Unit) {
        val type = status and 0xF0
        val channel = (status and 0x0F) + 1
        when (type) {
            0xC0 -> emit(MidiEvent.ProgramChange(channel, b))
            0xD0 -> Unit  // Aftertouch de canal (1 byte): ignorado.
            else -> {
                // Mensagens de 2 bytes: nota, aftertouch polifônico, CC, pitch bend.
                if (firstData < 0) {
                    firstData = b
                    return
                }
                val first = firstData
                firstData = -1
                when (type) {
                    0x90 -> emit(if (b == 0) MidiEvent.NoteOff(channel, first) else MidiEvent.NoteOn(channel, first, b))
                    0x80 -> emit(MidiEvent.NoteOff(channel, first))
                    0xB0 -> emit(MidiEvent.ControlChange(channel, first, b))
                }
            }
        }
    }
}
