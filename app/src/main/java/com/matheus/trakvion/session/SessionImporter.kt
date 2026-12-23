package com.matheus.trakvion.session

import com.matheus.trakvion.audio.AudioFormat
import com.matheus.trakvion.audio.AudioSourceReader
import com.matheus.trakvion.audio.ProbeResult
import com.matheus.trakvion.audio.SourceInspection
import java.net.URLDecoder
import java.util.UUID

/** Faixas criadas a partir de uma seleção, mais o relatório do que não pôde ser adicionado. */
data class ImportBatch(
    val tracks: List<SessionTrack>,
    val report: ImportReport,
)

/** Nomes são nulos quando não foi possível descobrir o nome do arquivo. */
data class ImportReport(
    val addedCount: Int,
    val duplicates: List<String?> = emptyList(),
    val unsupported: List<String?> = emptyList(),
    val inaccessible: List<String?> = emptyList(),
) {
    val hasProblems: Boolean
        get() = duplicates.isNotEmpty() || unsupported.isNotEmpty() || inaccessible.isNotEmpty()
}

/**
 * Converte os URIs devolvidos pelo seletor em faixas de sessão e valida cada faixa.
 *
 * Duplicatas são detectadas pelo URI do documento: o mesmo documento escolhido de novo pelo
 * mesmo provedor gera o mesmo URI. Cópias do mesmo áudio em arquivos diferentes não são
 * consideradas duplicadas, porque nome e tamanho iguais não provam que o conteúdo é o mesmo.
 */
class SessionImporter(
    private val reader: AudioSourceReader,
    private val newTrackId: () -> String = { UUID.randomUUID().toString() },
) {

    suspend fun importSources(uris: List<String>, existingTracks: List<SessionTrack>): ImportBatch {
        // Nome conhecido de cada URI já presente, para que o relatório de duplicatas mostre o nome
        // real e não um identificador extraído do URI (ex.: "audio:12709" da biblioteca de mídia).
        val knownNames = existingTracks.associateTo(mutableMapOf()) { it.sourceUri to it.displayName }
        val seen = knownNames.keys.toMutableSet()
        val tracks = mutableListOf<SessionTrack>()
        val duplicates = mutableListOf<String?>()
        val unsupported = mutableListOf<String?>()
        val inaccessible = mutableListOf<String?>()

        for (uri in uris) {
            if (uri.isBlank()) {
                inaccessible += null
                continue
            }
            if (!seen.add(uri)) {
                duplicates += knownNames[uri] ?: displayNameFromUri(uri)
                continue
            }
            when (val inspection = reader.inspect(uri)) {
                SourceInspection.Inaccessible -> inaccessible += displayNameFromUri(uri)
                is SourceInspection.Found -> {
                    val name = inspection.displayName?.takeIf { it.isNotBlank() } ?: displayNameFromUri(uri)
                    val format = AudioFormat.detect(name, inspection.mimeType)
                    knownNames[uri] = name
                    if (format == null) {
                        unsupported += name
                    } else {
                        tracks += SessionTrack(
                            id = newTrackId(),
                            sourceUri = uri,
                            displayName = name,
                            format = format,
                            metadata = TrackMetadata(
                                sizeBytes = inspection.sizeBytes,
                                mimeType = inspection.mimeType,
                                persistentAccess = reader.persistReadAccess(uri),
                            ),
                            validation = TrackValidation.Pending,
                        )
                    }
                }
            }
        }

        return ImportBatch(
            tracks = tracks,
            report = ImportReport(
                addedCount = tracks.size,
                duplicates = duplicates,
                unsupported = unsupported,
                inaccessible = inaccessible,
            ),
        )
    }

    /** Abre o arquivo e devolve a faixa com metadados técnicos e o resultado da validação. */
    suspend fun validate(track: SessionTrack): SessionTrack =
        when (val probe = reader.probe(track.sourceUri)) {
            is ProbeResult.Decodable -> track.copy(
                metadata = track.metadata.copy(
                    codecMime = probe.codecMime,
                    durationMs = probe.durationMs,
                    sampleRateHz = probe.sampleRateHz,
                    channelCount = probe.channelCount,
                ),
                validation = TrackValidation.Decodable,
            )
            is ProbeResult.NoDecoder -> track.copy(
                metadata = track.metadata.copy(codecMime = probe.codecMime),
                validation = TrackValidation.NoDecoder(probe.codecMime),
            )
            ProbeResult.Unreadable -> track.copy(validation = TrackValidation.Unreadable)
        }
}

/**
 * Último recurso para obter um nome a partir do URI quando o provedor não informa DISPLAY_NAME.
 * Ex.: "content://…/document/primary%3ADownload%2FBaixo.wav" → "Baixo.wav".
 */
internal fun displayNameFromUri(uri: String): String? {
    val path = uri.substringBefore('?').substringBefore('#').trimEnd('/')
    if (!path.contains('/')) return null
    val lastSegment = path.substringAfterLast('/')
    val decoded = try {
        URLDecoder.decode(lastSegment.replace("+", "%2B"), "UTF-8")
    } catch (_: IllegalArgumentException) {
        lastSegment
    }
    return decoded.substringAfterLast('/').substringAfterLast(':').takeIf { it.isNotBlank() }
}
