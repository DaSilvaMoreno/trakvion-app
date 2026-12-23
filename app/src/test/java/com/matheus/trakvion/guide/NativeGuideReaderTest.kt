package com.matheus.trakvion.guide

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NativeGuideReaderTest {

    @Test
    fun `desempacota palavras, tempos e probabilidade`() {
        val packed = floatArrayOf(2f, 1_000f, 1_400f, 0.9f, 1_400f, 1_700f, 0.5f, 60_000f)
        val words = NativeGuideReader.unpack(packed, arrayOf("Verso", "dois"))!!
        assertEquals(listOf(GuideWord("Verso", 1_000, 1_400, 0.9f), GuideWord("dois", 1_400, 1_700, 0.5f)), words)
        assertEquals(listOf(2), GuideCueParser.parse(words).map { it.number })
    }

    @Test
    fun `tamanho errado e nulo`() {
        assertNull(NativeGuideReader.unpack(floatArrayOf(2f, 1f, 2f, 0.5f, 60_000f), arrayOf("a", "b")))
        assertNull(NativeGuideReader.unpack(floatArrayOf(1f, 1f, 2f, 0.5f, 60_000f), arrayOf("a", "b")))
        assertEquals(emptyList<GuideWord>(), NativeGuideReader.unpack(floatArrayOf(0f, 60_000f), emptyArray()))
    }
}
