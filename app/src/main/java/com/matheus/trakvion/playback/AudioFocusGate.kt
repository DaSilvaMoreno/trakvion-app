package com.matheus.trakvion.playback

/** Mudanças de foco de áudio relevantes para o transporte. */
enum class FocusChange { Gain, LossTransient, LossTransientCanDuck, Loss }

/** Foco de áudio do sistema. A implementação real usa AudioFocusRequest; os testes usam uma falsa. */
interface AudioFocusGate {
    /** Pede o foco para tocar. Falso quando o sistema nega (por exemplo, durante uma ligação). */
    fun request(): Boolean

    fun abandon()

    fun setListener(listener: (FocusChange) -> Unit)
}
