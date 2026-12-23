package com.matheus.trakvion.setlist

import com.matheus.trakvion.audio.AudioFormat
import com.matheus.trakvion.session.BeatGrid
import com.matheus.trakvion.session.Bus
import com.matheus.trakvion.session.EndAction
import com.matheus.trakvion.session.MultitrackSession
import com.matheus.trakvion.session.Section
import com.matheus.trakvion.session.SongTrim
import com.matheus.trakvion.session.SectionKind
import com.matheus.trakvion.session.SectionSource
import com.matheus.trakvion.session.SessionTrack
import com.matheus.trakvion.session.SongDetails
import com.matheus.trakvion.session.FaderCurve
import com.matheus.trakvion.session.TrackMetadata
import com.matheus.trakvion.session.TrackMix
import com.matheus.trakvion.session.TrackValidation
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Converte a setlist em JSON e de volta (org.json do próprio Android). Só referências aos arquivos
 * são salvas (URIs do seletor); o áudio nunca é copiado. A validação salva é a última conhecida:
 * ao abrir o app, as faixas são verificadas de novo.
 */
object SetlistCodec {

    /**
     * 2 (Etapa 3.8): tom, BPM e compasso. 3 (Etapa 3.9): seções. 4 (Etapa 3.10): volume, mudo e
     * solo por faixa. 5 (Etapa 4.2): o que fazer ao fim da música. 6 (Etapa 4.10): capa do card.
     * 7 (Etapa 4.11): buses da música e bus de cada faixa. 8 (Etapa 4.13): trecho tocado (começo,
     * fim, fade in e fade out). 9 (Etapa 4.14): tom da música e "Não transpor" por faixa. 10
     * (Etapa 4.16.3): "Vai para o L" por faixa. Arquivos de versões anteriores são lidos com esses
     * campos no padrão (vazio, 0 dB, sem mudo/solo, parar no fim, sem capa, sem buses, música
     * inteira, tom original, todas transpõem, nenhuma no L) e gravados na versão atual na primeira
     * alteração.
     */
    const val VERSION = 12

    fun encode(setlist: Setlist): String = JSONObject().apply {
        put("version", VERSION)
        put("currentId", setlist.currentId ?: JSONObject.NULL)
        put("nextId", setlist.nextId ?: JSONObject.NULL)
        put("songs", JSONArray().apply { setlist.songs.forEach { put(encodeSong(it)) } })
    }.toString(2)

    /** @throws SetlistFormatException se o texto não for uma setlist válida. */
    fun decode(text: String): Setlist = try {
        val root = JSONObject(text)
        val version = root.getInt("version")
        if (version > VERSION) throw SetlistFormatException("versão $version não suportada")
        val songs = root.getJSONArray("songs").let { array -> List(array.length()) { decodeSong(array.getJSONObject(it)) } }
        Setlist(
            songs = songs,
            currentId = root.optStringOrNull("currentId"),
            nextId = root.optStringOrNull("nextId"),
        ).normalized()
    } catch (e: JSONException) {
        throw SetlistFormatException(e.message ?: "JSON inválido", e)
    }

    private fun encodeSong(song: MultitrackSession) = JSONObject().apply {
        put("id", song.id)
        put("name", song.name ?: JSONObject.NULL)
        put("tracks", JSONArray().apply { song.tracks.forEach { put(encodeTrack(it)) } })
        put("key", song.details.key ?: JSONObject.NULL)
        put("bpm", song.details.bpm ?: JSONObject.NULL)
        put("timeSignature", song.details.timeSignature ?: JSONObject.NULL)
        put("beatGrid", song.details.beatGrid?.let { grid ->
            JSONObject().apply {
                put("bpm", grid.bpm)
                put("phaseMs", grid.phaseMs)
                put("forBpm", grid.forBpm)
                put("autoBpm", grid.autoBpm)
                put("nameHint", grid.nameHint ?: JSONObject.NULL)
                put("meterChecked", grid.meterChecked)
            }
        } ?: JSONObject.NULL)
        put("endAction", if (song.endAction == EndAction.Continue) "continue" else "stop")
        put("cover", song.cover ?: JSONObject.NULL)
        put("transpose", song.transpose)
        put("trim", if (song.trim.isDefault) JSONObject.NULL else JSONObject().apply {
            put("startMs", song.trim.startMs)
            put("endMs", song.trim.endMs ?: JSONObject.NULL)
            put("fadeInMs", song.trim.fadeInMs)
            put("fadeOutMs", song.trim.fadeOutMs)
        })
        put("buses", JSONArray().apply {
            song.buses.forEach { bus ->
                put(JSONObject().apply {
                    put("id", bus.id)
                    put("name", bus.name)
                    put("fader", bus.mix.fader.toDouble())
                    put("muted", bus.mix.muted)
                    put("solo", bus.mix.solo)
                })
            }
        })
        put("sections", JSONArray().apply {
            song.sections.forEach { section ->
                put(JSONObject().apply {
                    put("id", section.id)
                    put("kind", section.kind.name)
                    put("startMs", section.startMs)
                    put("number", section.number ?: JSONObject.NULL)
                    put("customName", section.customName ?: JSONObject.NULL)
                    // Versão 12: dados da análise de estrutura (ausentes nas seções manuais antigas).
                    section.endMs?.let { put("endMs", it) }
                    if (section.source != SectionSource.Manual) put("source", section.source.name)
                    section.confidence?.let { put("confidence", it.toDouble()) }
                })
            }
        })
    }

    private fun decodeSections(json: JSONObject): List<Section> {
        val array = json.optJSONArray("sections") ?: return emptyList()  // Versões 1 e 2.
        return List(array.length()) { index ->
            val item = array.getJSONObject(index)
            val kindName = item.getString("kind")
            Section(
                id = item.getString("id"),
                kind = SectionKind.entries.firstOrNull { it.name == kindName }
                    ?: throw SetlistFormatException("tipo de seção desconhecido: $kindName"),
                startMs = item.getLong("startMs").coerceAtLeast(0),
                number = item.optLongOrNull("number")?.toInt(),
                customName = item.optStringOrNull("customName"),
                endMs = item.optLongOrNull("endMs")?.coerceAtLeast(0),
                source = item.optStringOrNull("source")
                    ?.let { name -> SectionSource.entries.firstOrNull { it.name == name } } ?: SectionSource.Manual,
                confidence = item.optDoubleOrNull("confidence")?.toFloat()?.coerceIn(0f, 1f),
            )
        }.sortedBy { it.startMs }
    }

    private fun decodeBuses(json: JSONObject): List<Bus> {
        val array = json.optJSONArray("buses") ?: return emptyList()  // Até a versão 6.
        return List(array.length()) { index ->
            val item = array.getJSONObject(index)
            Bus(
                id = item.getString("id"),
                name = item.getString("name"),
                mix = TrackMix(
                    fader = (if (item.isNull("fader")) FaderCurve.UNITY.toDouble() else item.getDouble("fader")).toFloat().coerceIn(0f, 1f),
                    muted = item.optBoolean("muted", false),
                    solo = item.optBoolean("solo", false),
                ),
            )
        }.distinctBy { it.id }.take(Bus.MAX_PER_SONG)
    }

    private fun decodeSong(json: JSONObject): MultitrackSession {
        val tracks = json.getJSONArray("tracks")
        val buses = decodeBuses(json)
        val busIds = buses.mapTo(mutableSetOf()) { it.id }
        return MultitrackSession(
            id = json.getString("id"),
            name = json.optStringOrNull("name"),
            // Faixa apontando para um bus que não existe mais fica sem bus.
            tracks = List(tracks.length()) { decodeTrack(tracks.getJSONObject(it)) }
                .map { if (it.busId != null && it.busId !in busIds) it.copy(busId = null) else it },
            buses = buses,
            // Ausentes na versão 1: ficam vazios.
            details = SongDetails(
                key = json.optStringOrNull("key"),
                bpm = json.optLongOrNull("bpm")?.toInt(),
                timeSignature = json.optStringOrNull("timeSignature"),
                // Ausente nas setlists antigas: sem tempo medido.
                beatGrid = json.optJSONObject("beatGrid")?.let { grid ->
                    val bpm = grid.getDouble("bpm")
                    val forBpm = grid.getInt("forBpm")
                    BeatGrid(
                        bpm, grid.getDouble("phaseMs"), forBpm,
                        // Sem a marca (primeira versão): BPM igual ao medido arredondado = preenchido pela medição.
                        autoBpm = if (grid.has("autoBpm")) grid.getBoolean("autoBpm") else forBpm == Math.round(bpm).toInt(),
                        nameHint = grid.optLongOrNull("nameHint")?.toInt(),
                        meterChecked = grid.optBoolean("meterChecked", false),
                    ).takeIf { it.bpm in SongDetails.MIN_BPM.toDouble()..SongDetails.MAX_BPM.toDouble() }
                },
            ),
            sections = decodeSections(json),
            // Ausente até a versão 4: para no fim.
            endAction = if (json.optStringOrNull("endAction") == "continue") EndAction.Continue else EndAction.Stop,
            // Ausente até a versão 5: sem capa.
            cover = json.optStringOrNull("cover"),
            trim = decodeTrim(json),
            // Ausente até a versão 8: tom original.
            transpose = json.optInt("transpose", 0).coerceIn(MultitrackSession.MIN_TRANSPOSE, MultitrackSession.MAX_TRANSPOSE),
        )
    }

    private fun decodeTrim(json: JSONObject): SongTrim {
        val item = json.optJSONObject("trim") ?: return SongTrim()  // Até a versão 7: música inteira.
        return SongTrim(
            startMs = item.optLong("startMs", 0).coerceAtLeast(0),
            endMs = item.optLongOrNull("endMs")?.takeIf { it > 0 },
            fadeInMs = item.optLong("fadeInMs", 0).coerceAtLeast(0),
            fadeOutMs = item.optLong("fadeOutMs", 0).coerceAtLeast(0),
        )
    }

    private fun encodeTrack(track: SessionTrack) = JSONObject().apply {
        put("id", track.id)
        put("sourceUri", track.sourceUri)
        put("displayName", track.displayName ?: JSONObject.NULL)
        put("format", track.format.name)
        val m = track.metadata
        put("sizeBytes", m.sizeBytes ?: JSONObject.NULL)
        put("mimeType", m.mimeType ?: JSONObject.NULL)
        put("codecMime", m.codecMime ?: JSONObject.NULL)
        put("durationMs", m.durationMs ?: JSONObject.NULL)
        put("sampleRateHz", m.sampleRateHz ?: JSONObject.NULL)
        put("channelCount", m.channelCount ?: JSONObject.NULL)
        put("persistentAccess", m.persistentAccess)
        put("validation", encodeValidation(track.validation))
        if (track.validation is TrackValidation.NoDecoder) put("noDecoderCodec", track.validation.codecMime ?: JSONObject.NULL)
        put("fader", track.mix.fader.toDouble())
        put("muted", track.mix.muted)
        put("solo", track.mix.solo)
        put("pan", track.mix.pan.toDouble())
        put("busId", track.busId ?: JSONObject.NULL)
        put("transposeFixed", track.transposeFixed)
        put("splitLeft", track.splitLeft)
        put("convertedUri", track.convertedUri ?: JSONObject.NULL)
        put("playDirect", track.playDirect)
        put("customName", track.customName ?: JSONObject.NULL)
    }

    private fun decodeTrack(json: JSONObject): SessionTrack {
        val formatName = json.getString("format")
        val format = AudioFormat.entries.firstOrNull { it.name == formatName }
            ?: throw SetlistFormatException("formato desconhecido: $formatName")
        return SessionTrack(
            id = json.getString("id"),
            sourceUri = json.getString("sourceUri"),
            displayName = json.optStringOrNull("displayName"),
            format = format,
            metadata = TrackMetadata(
                sizeBytes = json.optLongOrNull("sizeBytes"),
                mimeType = json.optStringOrNull("mimeType"),
                codecMime = json.optStringOrNull("codecMime"),
                durationMs = json.optLongOrNull("durationMs"),
                sampleRateHz = json.optLongOrNull("sampleRateHz")?.toInt(),
                channelCount = json.optLongOrNull("channelCount")?.toInt(),
                persistentAccess = json.optBoolean("persistentAccess", false),
            ),
            validation = when (json.optStringOrNull("validation")) {
                "decodable" -> TrackValidation.Decodable
                "noDecoder" -> TrackValidation.NoDecoder(json.optStringOrNull("noDecoderCodec"))
                "unreadable" -> TrackValidation.Unreadable
                else -> TrackValidation.Pending
            },
            // Ausentes até a versão 3: 0 dB, sem mudo nem solo.
            mix = TrackMix(
                fader = (if (json.isNull("fader")) FaderCurve.UNITY.toDouble() else json.getDouble("fader")).toFloat().coerceIn(0f, 1f),
                muted = json.optBoolean("muted", false),
                solo = json.optBoolean("solo", false),
                pan = (if (json.isNull("pan")) 0.0 else json.getDouble("pan")).toFloat().coerceIn(-1f, 1f),
            ),
            // Ausente até a versão 6: sem bus.
            busId = if (json.has("busId")) json.optStringOrNull("busId") else null,
            // Ausente até a versão 8: transpõe.
            transposeFixed = json.optBoolean("transposeFixed", false),
            // Ausente até a versão 9: fica no R (com a música).
            splitLeft = json.optBoolean("splitLeft", false),
            // Ausente até a versão 10: sem cópia convertida (Etapa 4.19).
            convertedUri = json.optStringOrNull("convertedUri"),
            // Ausente nas setlists antigas: converte para WAV.
            playDirect = json.optBoolean("playDirect", false),
            // Ausente nas setlists antigas: o nome do arquivo.
            customName = json.optStringOrNull("customName"),
        )
    }

    private fun encodeValidation(validation: TrackValidation): String = when (validation) {
        TrackValidation.Pending -> "pending"
        TrackValidation.Decodable -> "decodable"
        is TrackValidation.NoDecoder -> "noDecoder"
        TrackValidation.Unreadable -> "unreadable"
    }

    private fun JSONObject.optStringOrNull(key: String): String? = if (isNull(key)) null else getString(key)

    private fun JSONObject.optLongOrNull(key: String): Long? = if (isNull(key)) null else getLong(key)

    private fun JSONObject.optDoubleOrNull(key: String): Double? = if (isNull(key)) null else getDouble(key)
}

class SetlistFormatException(message: String, cause: Throwable? = null) : Exception(message, cause)
