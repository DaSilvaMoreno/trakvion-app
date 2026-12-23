package com.matheus.trakvion.setlist

import com.matheus.trakvion.audio.AudioFormat
import com.matheus.trakvion.session.EndAction
import com.matheus.trakvion.session.MultitrackSession
import com.matheus.trakvion.session.SessionTrack
import com.matheus.trakvion.session.TrackMetadata
import com.matheus.trakvion.session.TrackValidation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SetlistStoreTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val sample = Setlist(
        songs = listOf(
            MultitrackSession(
                id = "s1",
                name = "Abertura",
                tracks = listOf(
                    SessionTrack(
                        id = "t1",
                        sourceUri = "content://docs/document/raw%3A%2Fstorage%2FDownload%2FBateria.wav",
                        displayName = "Bateria.wav",
                        format = AudioFormat.WAV,
                        metadata = TrackMetadata(
                            sizeBytes = 52_000_000,
                            mimeType = "audio/x-wav",
                            codecMime = "audio/raw",
                            durationMs = 295_000,
                            sampleRateHz = 44_100,
                            channelCount = 2,
                            persistentAccess = true,
                        ),
                        validation = TrackValidation.Decodable,
                    ),
                    SessionTrack("t2", "content://docs/2", null, AudioFormat.MP3, validation = TrackValidation.NoDecoder("audio/mpeg")),
                    SessionTrack("t3", "content://docs/3", "Guia.wav", AudioFormat.WAV, validation = TrackValidation.Unreadable),
                ),
            ),
            MultitrackSession(id = "s2", name = null, tracks = emptyList()),
        ),
        currentId = "s2",
        nextId = "s1",
    )

    private fun store(dir: File = folder.root) = FileSetlistStore(dir, clock = { 1234L })

    @Test
    fun `sem arquivo a setlist comeca vazia`() {
        assertEquals(SetlistLoad.Empty, store().load())
    }

    @Test
    fun `salvar e carregar devolve a mesma setlist`() {
        store().save(sample)
        assertEquals(SetlistLoad.Loaded(sample), store().load())
    }

    @Test
    fun `codec preserva acentos nulos e validacao`() {
        val text = SetlistCodec.encode(sample.copy(songs = sample.songs.map { it.copy(name = it.name?.let { n -> "$n – Canção" }) }))
        val decoded = SetlistCodec.decode(text)
        assertEquals("Abertura – Canção", decoded.songs[0].name)
        assertEquals(null, decoded.songs[1].name)
        assertEquals(null, decoded.songs[0].tracks[1].displayName)
        assertEquals(TrackValidation.NoDecoder("audio/mpeg"), decoded.songs[0].tracks[1].validation)
    }

    @Test
    fun `gravar de novo substitui sem deixar temporario`() {
        store().save(sample)
        val changed = sample.withoutSong("s1")
        store().save(changed)

        assertEquals(SetlistLoad.Loaded(changed), store().load())
        assertFalse(File(folder.root, "setlist.json.tmp").exists())
    }

    @Test
    fun `arquivo corrompido e guardado e nao impede abrir`() {
        File(folder.root, FileSetlistStore.FILE_NAME).writeText("{\"version\": 1, \"songs\": [ {\"id\": ")

        val result = store().load()

        assertEquals(SetlistLoad.Corrupted("setlist-ilegivel-1234.json"), result)
        assertTrue(File(folder.root, "setlist-ilegivel-1234.json").exists())
        assertEquals(SetlistLoad.Empty, store().load())  // O próximo save não apaga o original.
    }

    @Test
    fun `json valido com estrutura errada conta como corrompido`() {
        File(folder.root, FileSetlistStore.FILE_NAME).writeText("""{"version": 1, "songs": [{"id": "x", "tracks": [{"id": "t", "sourceUri": "u", "format": "XYZ"}]}]}""")
        assertTrue(store().load() is SetlistLoad.Corrupted)
    }

    @Test
    fun `ao terminar e salvo e versoes antigas param no fim`() {
        val continues = sample.copy(songs = sample.songs.mapIndexed { i, s -> if (i == 0) s.copy(endAction = EndAction.Continue) else s })
        val decoded = SetlistCodec.decode(SetlistCodec.encode(continues))
        assertEquals(EndAction.Continue, decoded.songs[0].endAction)
        assertEquals(EndAction.Stop, decoded.songs[1].endAction)

        // Arquivo da versão 4 (sem o campo): para no fim.
        val v4 = """{"version": 4, "currentId": "x", "nextId": null, "songs": [{"id": "x", "name": "A", "tracks": []}]}"""
        assertEquals(EndAction.Stop, SetlistCodec.decode(v4).songs[0].endAction)
    }

    @Test
    fun `capa e salva e versoes antigas ficam sem capa`() {
        val withCover = sample.copy(songs = sample.songs.mapIndexed { i, s -> if (i == 0) s.withCover("abc.jpg") else s })
        val decoded = SetlistCodec.decode(SetlistCodec.encode(withCover))
        assertEquals("abc.jpg", decoded.songs[0].cover)
        assertNull(decoded.songs[1].cover)
        // Arquivo da versão 5 (sem o campo): sem capa.
        val v5 = """{"version": 5, "currentId": "x", "nextId": null, "songs": [{"id": "x", "name": "A", "tracks": [], "endAction": "stop"}]}"""
        assertNull(SetlistCodec.decode(v5).songs[0].cover)
    }

    @Test
    fun `trecho tocado e salvo e versoes antigas tocam a musica inteira`() {
        val trim = com.matheus.trakvion.session.SongTrim(startMs = 1_500, endMs = 90_000, fadeInMs = 800, fadeOutMs = 6_000)
        val trimmed = sample.copy(songs = sample.songs.mapIndexed { i, s -> if (i == 0) s.copy(trim = trim) else s })
        val decoded = SetlistCodec.decode(SetlistCodec.encode(trimmed))
        assertEquals(trim, decoded.songs[0].trim)
        assertTrue(decoded.songs[1].trim.isDefault)
        // Só o fade out, fim no fim do arquivo.
        val fadeOnly = com.matheus.trakvion.session.SongTrim(fadeOutMs = 4_000)
        val onlyFade = sample.copy(songs = sample.songs.map { it.copy(trim = fadeOnly) })
        assertEquals(fadeOnly, SetlistCodec.decode(SetlistCodec.encode(onlyFade)).songs[0].trim)
        // Arquivo da versão 7 (sem o campo): música inteira.
        val v7 = """{"version": 7, "currentId": "x", "nextId": null, "songs": [{"id": "x", "name": "A", "tracks": []}]}"""
        assertTrue(SetlistCodec.decode(v7).songs[0].trim.isDefault)
    }

    @Test
    fun `tom e nao transpor sao salvos e versoes antigas ficam no tom original`() {
        val first = sample.songs[0]
        val changed = first.withTranspose(-2).let { song ->
            song.tracks.firstOrNull()?.let { song.withTrackTransposeFixed(it.id, true) } ?: song
        }
        val decoded = SetlistCodec.decode(SetlistCodec.encode(sample.copy(songs = listOf(changed) + sample.songs.drop(1))))
        assertEquals(-2, decoded.songs[0].transpose)
        assertEquals(changed.transposeFixedIds, decoded.songs[0].transposeFixedIds)
        assertEquals(0, decoded.songs[1].transpose)
        // Arquivo da versão 8 (sem os campos): tom original, todas transpõem.
        val v8 = """{"version": 8, "currentId": "x", "nextId": null, "songs": [{"id": "x", "name": "A", "tracks": [{"id": "t", "sourceUri": "u", "displayName": "t", "format": "WAV"}]}]}"""
        val old = SetlistCodec.decode(v8).songs[0]
        assertEquals(0, old.transpose)
        assertTrue(old.transposeFixedIds.isEmpty())
        // Fora da faixa (arquivo editado à mão): limitado.
        val wild = """{"version": 9, "currentId": "x", "nextId": null, "songs": [{"id": "x", "name": "A", "tracks": [], "transpose": 40}]}"""
        assertEquals(MultitrackSession.MAX_TRANSPOSE, SetlistCodec.decode(wild).songs[0].transpose)
    }

    @Test
    fun `copia convertida e salva e versoes antigas ficam sem copia`() {
        val first = sample.songs[0]
        val track = first.tracks.first()
        val changed = first.copy(tracks = first.tracks.map { if (it.id == track.id) it.copy(convertedUri = "file:///c/x.wav") else it })
        val decoded = SetlistCodec.decode(SetlistCodec.encode(sample.copy(songs = listOf(changed) + sample.songs.drop(1))))
        assertEquals("file:///c/x.wav", decoded.songs[0].tracks.first { it.id == track.id }.convertedUri)
        val v10 = """{"version": 10, "currentId": "x", "nextId": null, "songs": [{"id": "x", "name": "A", "tracks": [{"id": "t", "sourceUri": "u", "displayName": "t", "format": "MP3"}]}]}"""
        assertNull(SetlistCodec.decode(v10).songs[0].tracks[0].convertedUri)
    }

    @Test
    fun `vai para o L e salvo e versoes antigas ficam no R`() {
        val first = sample.songs[0]
        val trackId = first.tracks.firstOrNull()?.id ?: return
        val changed = first.withTrackSplitLeft(trackId, true)
        val decoded = SetlistCodec.decode(SetlistCodec.encode(sample.copy(songs = listOf(changed) + sample.songs.drop(1))))
        assertEquals(setOf(trackId), decoded.songs[0].splitLeftIds)
        val v9 = """{"version": 9, "currentId": "x", "nextId": null, "songs": [{"id": "x", "name": "A", "tracks": [{"id": "t", "sourceUri": "u", "displayName": "t", "format": "WAV"}]}]}"""
        assertTrue(SetlistCodec.decode(v9).songs[0].splitLeftIds.isEmpty())
    }

    @Test
    fun `nome da faixa e salvo e vazio volta ao nome do arquivo`() {
        val first = sample.songs[0]
        val track = first.tracks.firstOrNull() ?: return
        val renamed = first.withTrackRenamed(track.id, "  Baixo  ")
        val decoded = SetlistCodec.decode(SetlistCodec.encode(sample.copy(songs = listOf(renamed) + sample.songs.drop(1))))
        assertEquals("Baixo", decoded.songs[0].tracks.first { it.id == track.id }.title)
        val cleared = renamed.withTrackRenamed(track.id, " ")
        assertNull(cleared.tracks.first { it.id == track.id }.customName)
        assertEquals(track.displayName?.substringBeforeLast('.'), cleared.tracks.first { it.id == track.id }.title)
    }

    @Test
    fun `versao mais nova que o app conta como corrompida`() {
        File(folder.root, FileSetlistStore.FILE_NAME).writeText("""{"version": 99, "songs": []}""")
        assertTrue(store().load() is SetlistLoad.Corrupted)
    }

    @Test
    fun `referencias quebradas sao corrigidas ao carregar`() {
        File(folder.root, FileSetlistStore.FILE_NAME).writeText(
            """{"version": 1, "currentId": "sumiu", "nextId": null, "songs": [{"id": "a", "name": null, "tracks": []}]}"""
        )
        val loaded = store().load() as SetlistLoad.Loaded
        assertEquals("a", loaded.setlist.currentId)
    }

    @Test
    fun `cria a pasta se nao existir`() {
        val dir = File(folder.root, "novo/sub")
        store(dir).save(sample)
        assertEquals(SetlistLoad.Loaded(sample), store(dir).load())
    }
}
