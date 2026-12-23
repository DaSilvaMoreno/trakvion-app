package com.matheus.trakvion.midi

/** Situação do MIDI para o menu (Etapa 4.15). */
data class MidiState(
    /** O aparelho tem MIDI (Android com o recurso). */
    val available: Boolean = false,
    /** Pedal conectado agora; nulo sem pedal. */
    val connectedName: String? = null,
    val mapping: MidiMapping = MidiMapping(),
    /** Ação esperando o próximo botão (Aprender). */
    val learning: MidiAction? = null,
    /** Último botão pisado ("Último sinal recebido"). */
    val lastPress: MidiTrigger? = null,
    /** Pedal Bluetooth pareado (Etapa 4.15.3), conectado ou não. */
    val bluetoothName: String? = null,
    /** Tentando conectar ao pedal Bluetooth agora. */
    val bluetoothConnecting: Boolean = false,
)
