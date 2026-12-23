package com.matheus.trakvion.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioFormatTest {

    @Test
    fun `detecta formato pelo MIME type`() {
        assertEquals(AudioFormat.WAV, AudioFormat.detect("faixa", "audio/x-wav"))
        assertEquals(AudioFormat.MP3, AudioFormat.detect(null, "audio/mpeg"))
        assertEquals(AudioFormat.OGG, AudioFormat.detect("faixa.bin", "application/ogg"))
        assertEquals(AudioFormat.M4A, AudioFormat.detect("faixa", "audio/mp4"))
    }

    @Test
    fun `usa a extensao quando o MIME type e generico ou ausente`() {
        assertEquals(AudioFormat.FLAC, AudioFormat.detect("Baixo.FLAC", "application/octet-stream"))
        assertEquals(AudioFormat.AAC, AudioFormat.detect("click.aac", null))
        assertEquals(AudioFormat.WAV, AudioFormat.detect("Bateria - take 2.wav", "audio/*"))
    }

    @Test
    fun `ignora parametros do MIME type`() {
        assertEquals(AudioFormat.MP3, AudioFormat.detect(null, "Audio/MPEG; charset=binary"))
    }

    @Test
    fun `retorna nulo para arquivos nao suportados`() {
        assertNull(AudioFormat.detect("capa.jpg", "image/jpeg"))
        assertNull(AudioFormat.detect("sem_extensao", null))
        assertNull(AudioFormat.detect("projeto.aiff", "audio/aiff"))
    }
}
