package com.matheus.trakvion.ui.session

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class DurationFormatTest {

    private val ptBr = Locale.forLanguageTag("pt-BR")

    @Test
    fun `duracoes curtas aparecem em segundos com decimos`() {
        assertEquals("0,7 s", formatDuration(744, ptBr))
        assertEquals("0,0 s", formatDuration(20, ptBr))
        assertEquals("9,9 s", formatDuration(9_949, ptBr))
    }

    @Test
    fun `relogio do transporte mostra decimos`() {
        assertEquals("0:00,0", formatClock(0))
        assertEquals("0:00,7", formatClock(743))
        assertEquals("4:05,3", formatClock(245_350))
        assertEquals("1:02:03,0", formatClock(3_723_000))
    }

    @Test
    fun `duracoes a partir de 10 segundos usam minutos e segundos`() {
        assertEquals("0:10", formatDuration(10_000, ptBr))
        assertEquals("4:05", formatDuration(245_000, ptBr))
        assertEquals("1:02:03", formatDuration(3_723_000, ptBr))
    }
}
