package com.matheus.trakvion.playback

/** Eventos das saídas de áudio do aparelho. */
enum class OutputEvent {
    /** O áudio está prestes a ir para o alto-falante (fone ou saída externa desconectada). */
    BecomingNoisy,
    OutputAdded,
    OutputRemoved,
}

interface OutputMonitor {
    fun setListener(listener: (OutputEvent) -> Unit)
}
