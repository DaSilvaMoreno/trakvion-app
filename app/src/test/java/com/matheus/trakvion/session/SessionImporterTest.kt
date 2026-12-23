package com.matheus.trakvion.session

import com.matheus.trakvion.audio.AudioFormat
import com.matheus.trakvion.audio.AudioSourceReader
import com.matheus.trakvion.audio.ProbeResult
import com.matheus.trakvion.audio.SourceInspection
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionImporterTest {

    /** Leitor falso: cada URI responde o que o teste configurar; o resto é inacessível. */
    private class FakeReader(
        private val inspections: Map<String, SourceInspection> = emptyMap(),
        private val probes: Map<String, ProbeResult> = emptyMap(),
        private val persistable: Boolean = true,
    ) : AudioSourceReader {
        val persisted = mutableListOf<String>()

        override suspend fun inspect(uri: String) = inspections[uri] ?: SourceInspection.Inaccessible
        override suspend fun probe(uri: String) = probes[uri] ?: ProbeResult.Unreadable
        override fun persistReadAccess(uri: String): Boolean {
            if (persistable) persisted += uri
            return persistable
        }
        override fun releaseReadAccess(uri: String) = Unit
        override fun releaseReadAccessExcept(keep: Set<String>) = Unit
    }

    private fun found(name: String?, mime: String? = null, size: Long? = 1000L) =
        SourceInspection.Found(displayName = name, sizeBytes = size, mimeType = mime)

    private fun importer(reader: AudioSourceReader): SessionImporter {
        var next = 0
        return SessionImporter(reader) { "t${++next}" }
    }

    @Test
    fun `importa varios arquivos na ordem recebida`() = runBlocking {
        val reader = FakeReader(
            inspections = mapOf(
                "content://d/1" to found("Bateria.wav", "audio/x-wav"),
                "content://d/2" to found("Baixo.flac", "audio/flac"),
                "content://d/3" to found("Guia.mp3", "audio/mpeg"),
            )
        )

        val batch = importer(reader).importSources(listOf("content://d/1", "content://d/2", "content://d/3"), emptyList())

        assertEquals(listOf("Bateria.wav", "Baixo.flac", "Guia.mp3"), batch.tracks.map { it.displayName })
        assertEquals(listOf(AudioFormat.WAV, AudioFormat.FLAC, AudioFormat.MP3), batch.tracks.map { it.format })
        assertEquals(listOf("t1", "t2", "t3"), batch.tracks.map { it.id })
        assertTrue(batch.tracks.all { it.validation == TrackValidation.Pending })
        assertEquals(3, batch.report.addedCount)
        assertFalse(batch.report.hasProblems)
        assertEquals(3, reader.persisted.size)
    }

    @Test
    fun `ignora duplicatas da mesma selecao e da sessao existente`() = runBlocking {
        val reader = FakeReader(
            inspections = mapOf(
                "content://d/primary%3AMusic%2FA.wav" to found("A.wav"),
                "content://d/primary%3AMusic%2FB.wav" to found("B.wav"),
            )
        )

        val batch = importer(reader).importSources(
            uris = listOf(
                "content://d/primary%3AMusic%2FA.wav",
                "content://d/primary%3AMusic%2FA.wav",
                "content://d/primary%3AMusic%2FB.wav",
            ),
            existingTracks = listOf(
                SessionTrack("old", "content://d/primary%3AMusic%2FB.wav", "B.wav", AudioFormat.WAV)
            ),
        )

        assertEquals(listOf("A.wav"), batch.tracks.map { it.displayName })
        assertEquals(listOf("A.wav", "B.wav"), batch.report.duplicates)
        assertTrue(batch.report.hasProblems)
    }

    @Test
    fun `duplicata usa o nome real da faixa e nao o identificador do URI`() = runBlocking {
        val mediaUri = "content://com.android.providers.media.documents/document/audio%3A12709"
        val existing = SessionTrack("old", mediaUri, "Flauta.wav", AudioFormat.WAV)

        val batch = importer(FakeReader()).importSources(listOf(mediaUri), listOf(existing))

        assertTrue(batch.tracks.isEmpty())
        assertEquals(listOf("Flauta.wav"), batch.report.duplicates)
    }

    @Test
    fun `usa o nome do URI quando o provedor nao informa nome`() = runBlocking {
        val uri = "content://com.android.externalstorage.documents/document/primary%3ADownload%2FViolao.ogg"
        val reader = FakeReader(inspections = mapOf(uri to found(name = null, mime = null, size = null)))

        val track = importer(reader).importSources(listOf(uri), emptyList()).tracks.single()

        assertEquals("Violao.ogg", track.displayName)
        assertEquals(AudioFormat.OGG, track.format)
        assertNull(track.metadata.sizeBytes)
        assertNull(track.metadata.mimeType)
    }

    @Test
    fun `aceita arquivo sem nome quando o MIME identifica o formato`() = runBlocking {
        val reader = FakeReader(inspections = mapOf("content://media/audio/42" to found(name = "", mime = "audio/mpeg")))

        val track = importer(reader).importSources(listOf("content://media/audio/42"), emptyList()).tracks.single()

        assertEquals("42", track.displayName)
        assertEquals(AudioFormat.MP3, track.format)
    }

    @Test
    fun `recusa arquivo sem nome e sem MIME reconheciveis`() = runBlocking {
        val reader = FakeReader(inspections = mapOf("content://media/audio/42" to found(name = null, mime = null)))

        val batch = importer(reader).importSources(listOf("content://media/audio/42"), emptyList())

        assertTrue(batch.tracks.isEmpty())
        assertEquals(listOf("42"), batch.report.unsupported)
    }

    @Test
    fun `relata formatos nao suportados e arquivos inacessiveis`() = runBlocking {
        val reader = FakeReader(
            inspections = mapOf(
                "content://d/ok" to found("Teclado.m4a", "audio/mp4"),
                "content://d/img" to found("capa.jpg", "image/jpeg"),
                "content://d/aiff" to found("Synth.aiff", "audio/aiff"),
            )
        )

        val batch = importer(reader).importSources(
            listOf("content://d/ok", "content://d/img", "content://d/aiff", "content://d/Sumiu.wav", ""),
            emptyList(),
        )

        assertEquals(listOf("Teclado.m4a"), batch.tracks.map { it.displayName })
        assertEquals(listOf("capa.jpg", "Synth.aiff"), batch.report.unsupported)
        assertEquals(listOf("Sumiu.wav", null), batch.report.inaccessible)
        assertEquals(1, batch.report.addedCount)
    }

    @Test
    fun `registra quando o provedor nao permite manter o acesso`() = runBlocking {
        val reader = FakeReader(inspections = mapOf("content://d/1" to found("A.wav")), persistable = false)

        val track = importer(reader).importSources(listOf("content://d/1"), emptyList()).tracks.single()

        assertFalse(track.metadata.persistentAccess)
    }

    @Test
    fun `lista vazia nao gera faixas nem problemas`() = runBlocking {
        val batch = importer(FakeReader()).importSources(emptyList(), emptyList())

        assertTrue(batch.tracks.isEmpty())
        assertEquals(0, batch.report.addedCount)
        assertFalse(batch.report.hasProblems)
    }

    @Test
    fun `validacao preenche metadados quando ha decodificador`() = runBlocking {
        val reader = FakeReader(
            probes = mapOf("content://d/1" to ProbeResult.Decodable("audio/raw", 180_500L, 44_100, 2))
        )
        val track = SessionTrack("t1", "content://d/1", "A.wav", AudioFormat.WAV, TrackMetadata(sizeBytes = 10))

        val validated = importer(reader).validate(track)

        assertEquals(TrackValidation.Decodable, validated.validation)
        assertEquals(180_500L, validated.metadata.durationMs)
        assertEquals(44_100, validated.metadata.sampleRateHz)
        assertEquals(2, validated.metadata.channelCount)
        assertEquals("audio/raw", validated.metadata.codecMime)
        assertEquals(10L, validated.metadata.sizeBytes)
    }

    @Test
    fun `validacao diferencia falta de decodificador de arquivo ilegivel`() = runBlocking {
        val reader = FakeReader(probes = mapOf("content://d/1" to ProbeResult.NoDecoder("audio/x-ms-wma")))
        val noDecoder = SessionTrack("t1", "content://d/1", "A.wma", AudioFormat.WAV)
        val unreadable = SessionTrack("t2", "content://d/2", "B.wav", AudioFormat.WAV)

        val importer = importer(reader)

        assertEquals(TrackValidation.NoDecoder("audio/x-ms-wma"), importer.validate(noDecoder).validation)
        val failed = importer.validate(unreadable)
        assertEquals(TrackValidation.Unreadable, failed.validation)
        assertNull(failed.metadata.durationMs)
    }

    @Test
    fun `extrai nome de URIs variados`() {
        assertEquals("Baixo.wav", displayNameFromUri("content://x/document/primary%3ADownload%2FBaixo.wav"))
        assertEquals("Faixa 1.mp3", displayNameFromUri("content://x/document/Faixa%201.mp3?foo=bar"))
        assertEquals("a+b.wav", displayNameFromUri("content://x/a+b.wav"))
        assertNull(displayNameFromUri(""))
        assertNull(displayNameFromUri("semBarra"))
        assertNull(displayNameFromUri("content://x/document/primary%3A"))
    }
}
