package com.matheus.trakvion.midi

/**
 * Tira o envelope do MIDI Bluetooth (BLE-MIDI) de cada pacote e devolve os bytes MIDI comuns, para
 * o [MidiParser] ler (Etapa 4.15.3, conexão direta). Pacote: cabeçalho (1º byte) e, antes de cada
 * byte de status, um byte de tempo (bit 7 ligado). Dados em running status vêm sem tempo; um
 * SysEx pode continuar no pacote seguinte (só dados depois do cabeçalho). Os bytes de SysEx são
 * mantidos (o MMC dos botões de transporte vem por SysEx).
 */
object BleMidiDecoder {
    fun decode(packet: ByteArray): ByteArray {
        if (packet.size < 2 || packet[0].toInt() and 0x80 == 0) return ByteArray(0)
        val out = ByteArray(packet.size)
        var length = 0
        // O byte anterior foi um tempo: um byte com bit 7 agora é status; senão, é outro tempo.
        var afterTimestamp = false
        for (i in 1 until packet.size) {
            val b = packet[i].toInt() and 0xFF
            if (b >= 0x80 && !afterTimestamp) {
                afterTimestamp = true
                continue
            }
            out[length++] = b.toByte()
            afterTimestamp = false
        }
        return out.copyOf(length)
    }
}
