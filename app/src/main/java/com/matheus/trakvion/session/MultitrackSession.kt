package com.matheus.trakvion.session

import com.matheus.trakvion.audio.AudioFormat
import java.util.UUID

/**
 * Sessão multitrack: um conjunto de faixas que serão tocadas juntas.
 *
 * A ordem de [tracks] é apenas a ordem de exibição escolhida pelo usuário. Ela não tem relação
 * com a sincronização: todas as faixas começam no mesmo instante da sessão, independentemente
 * da posição na lista.
 *
 * O modelo usa apenas tipos Kotlin (URIs como String) para poder ser testado sem Android e
 * serializado quando a persistência de sessões for implementada.
 */
/**
 * Trecho tocado da música (Etapa 4.13), em ms: começa em [startMs], termina em [endMs] (nulo = fim do
 * arquivo), com fade in nos primeiros [fadeInMs] e fade out nos últimos [fadeOutMs]. Só muda o que
 * toca; os arquivos ficam como estão.
 */
data class SongTrim(
    val startMs: Long = 0,
    val endMs: Long? = null,
    val fadeInMs: Long = 0,
    val fadeOutMs: Long = 0,
) {
    val isDefault: Boolean get() = this == SongTrim()

    /** Fim efetivo numa música de [durationMs]. */
    fun endIn(durationMs: Long): Long = endMs?.takeIf { it in 1 until durationMs } ?: durationMs

    /**
     * Dentro dos limites de uma música de [durationMs]: o trecho tem ao menos [MIN_LENGTH_MS]
     * (quando a música permite), o fim no fim do arquivo vira nulo e os fades cabem no trecho sem
     * se cruzar.
     */
    fun normalized(durationMs: Long): SongTrim {
        if (durationMs <= 0) return this
        val minLength = MIN_LENGTH_MS.coerceAtMost(durationMs)
        val end = endMs?.coerceIn(minLength, durationMs)?.takeIf { it < durationMs }
        val last = end ?: durationMs
        val start = startMs.coerceIn(0, last - minLength)
        val length = last - start
        val fadeIn = fadeInMs.coerceIn(0, length)
        return SongTrim(start, end, fadeIn, fadeOutMs.coerceIn(0, length - fadeIn))
    }

    companion object {
        /** Menor trecho que as alças deixam. */
        const val MIN_LENGTH_MS = 1_000L
    }
}

data class MultitrackSession(
    val id: String,
    val name: String? = null,
    val tracks: List<SessionTrack> = emptyList(),
    /** Tom, BPM e compasso digitados pelo usuário (nunca calculados). */
    val details: SongDetails = SongDetails(),
    /** Seções marcadas pelo usuário, sempre em ordem de início. */
    val sections: List<Section> = emptyList(),
    /** O que acontece quando a música chega ao fim sozinha (Etapa 4.2). */
    val endAction: EndAction = EndAction.Stop,
    /**
     * Capa do card (Etapa 4.10): nome do arquivo de imagem guardado pelo app (cópia reduzida da foto
     * escolhida, na pasta privada de capas). Nula = card com as iniciais.
     */
    val cover: String? = null,
    /** Buses da música (Etapa 4.11), na ordem em que aparecem no mixer. */
    val buses: List<Bus> = emptyList(),
    /** Trecho tocado com fade in e fade out (Etapa 4.13); os WAV não mudam. */
    val trim: SongTrim = SongTrim(),
    /** Transpose (Etapa 4.14): semitons de [MIN_TRANSPOSE] a [MAX_TRANSPOSE]; 0 = tom original. */
    val transpose: Int = 0,
) {
    val trackCount: Int get() = tracks.size

    /** Alguma faixa que o motor pode tocar (WAV legível). Usado antes de seguir para ela. */
    val hasPlayableTracks: Boolean
        get() = tracks.any { it.playable && it.validation != TrackValidation.Unreadable }

    fun withDetails(newDetails: SongDetails): MultitrackSession = copy(details = newDetails)

    fun withCover(newCover: String?): MultitrackSession = copy(cover = newCover)

    // ---- Buses (Etapa 4.11) ----

    /** Cria um bus com [name] (aparado). Igual a si mesma se o nome é inválido ou já há o máximo. */
    fun withBusAdded(name: String, id: String = UUID.randomUUID().toString()): MultitrackSession {
        val valid = Bus.validName(name) ?: return this
        if (buses.size >= Bus.MAX_PER_SONG || buses.any { it.id == id }) return this
        return copy(buses = buses + Bus(id, valid))
    }

    fun withBusRenamed(busId: String, name: String): MultitrackSession {
        val valid = Bus.validName(name) ?: return this
        return copy(buses = buses.map { if (it.id == busId) it.copy(name = valid) else it })
    }

    /** Apaga o bus; as faixas dele ficam sem bus, cada uma com o volume que já tinha. */
    fun withoutBus(busId: String): MultitrackSession = copy(
        buses = buses.filterNot { it.id == busId },
        tracks = tracks.map { if (it.busId == busId) it.copy(busId = null) else it },
    )

    /** Põe a faixa no bus (ou tira, com nulo). Bus inexistente: não muda nada. */
    /** Tom em semitons, limitado a [MIN_TRANSPOSE]..[MAX_TRANSPOSE]. */
    fun withTranspose(semitones: Int): MultitrackSession = copy(transpose = semitones.coerceIn(MIN_TRANSPOSE, MAX_TRANSPOSE))

    fun withTrackTransposeFixed(trackId: String, fixed: Boolean): MultitrackSession =
        withTrackUpdated(trackId) { it.copy(transposeFixed = fixed) }

    /** Dá um nome à faixa (aparado); vazio volta para o nome do arquivo. */
    fun withTrackRenamed(trackId: String, name: String?): MultitrackSession =
        withTrackUpdated(trackId) { it.copy(customName = name?.trim()?.takeIf { n -> n.isNotEmpty() }) }

    fun withTrackSplitLeft(trackId: String, left: Boolean): MultitrackSession =
        withTrackUpdated(trackId) { it.copy(splitLeft = left) }

    /** Faixas que vão para o L no modo dividido (click, guia). */
    val splitLeftIds: Set<String> get() = tracks.filter { it.splitLeft }.mapTo(mutableSetOf()) { it.id }

    /** Faixas que não mudam de tom (click, guia). */
    val transposeFixedIds: Set<String> get() = tracks.filter { it.transposeFixed }.mapTo(mutableSetOf()) { it.id }

    fun withTrackBus(trackId: String, busId: String?): MultitrackSession {
        if (busId != null && buses.none { it.id == busId }) return this
        return withTrackUpdated(trackId) { it.copy(busId = busId) }
    }

    fun withBusMix(busId: String, transform: (TrackMix) -> TrackMix): MultitrackSession =
        copy(buses = buses.map { if (it.id == busId) it.copy(mix = transform(it.mix)) else it })

    fun bus(busId: String?): Bus? = busId?.let { id -> buses.firstOrNull { it.id == id } }

    fun withSectionAdded(section: Section): MultitrackSession =
        copy(sections = (sections + section).sortedBy { it.startMs })

    fun withSectionUpdated(sectionId: String, transform: (Section) -> Section): MultitrackSession =
        copy(sections = sections.map { if (it.id == sectionId) transform(it) else it }.sortedBy { it.startMs })

    fun withoutSection(sectionId: String): MultitrackSession =
        copy(sections = sections.filterNot { it.id == sectionId })

    fun containsSource(sourceUri: String): Boolean = tracks.any { it.sourceUri == sourceUri }

    fun withTracksAdded(newTracks: List<SessionTrack>): MultitrackSession =
        copy(tracks = tracks + newTracks.filterNot { containsSource(it.sourceUri) })

    fun withoutTrack(trackId: String): MultitrackSession =
        copy(tracks = tracks.filterNot { it.id == trackId })

    /**
     * Troca a faixa [trackId] por [replacements], na mesma posição da lista (ex.: a música inteira pelos stems da
     * separação). Faixas cujo arquivo já está na música não entram de novo. Sem a faixa, nada muda.
     */
    fun withTrackReplaced(trackId: String, replacements: List<SessionTrack>): MultitrackSession {
        val index = tracks.indexOfFirst { it.id == trackId }
        if (index < 0) return this
        val rest = tracks.filterNot { it.id == trackId }
        val fresh = replacements.filterNot { r -> rest.any { it.sourceUri == r.sourceUri } }
        return copy(tracks = rest.subList(0, index) + fresh + rest.subList(index, rest.size))
    }

    /** Remove todas as faixas, mantendo identificador e nome da sessão. */
    fun cleared(): MultitrackSession = copy(tracks = emptyList())

    fun renamed(newName: String?): MultitrackSession =
        copy(name = newName?.trim()?.takeIf { it.isNotEmpty() })

    /** Move a faixa [offset] posições na lista (negativo = para cima). Fora dos limites, não faz nada. */
    fun withTrackMoved(trackId: String, offset: Int): MultitrackSession {
        val from = tracks.indexOfFirst { it.id == trackId }
        if (from < 0) return this
        val to = from + offset
        if (to !in tracks.indices || to == from) return this
        val reordered = tracks.toMutableList().apply { add(to, removeAt(from)) }
        return copy(tracks = reordered)
    }

    fun withTrackUpdated(trackId: String, transform: (SessionTrack) -> SessionTrack): MultitrackSession =
        copy(tracks = tracks.map { if (it.id == trackId) transform(it) else it })

    companion object {
        const val MIN_TRANSPOSE = -6
        const val MAX_TRANSPOSE = 6

        fun empty(id: String = UUID.randomUUID().toString(), name: String? = null) =
            MultitrackSession(id = id, name = name)
    }
}

/**
 * Fim da música quando não há próxima marcada (com marcada, ela sempre toca em seguida): [Stop]
 * para e volta ao início (padrão seguro, como antes da Etapa 4.2); [Continue] segue sozinho para a
 * seguinte na ordem da setlist.
 */
enum class EndAction { Stop, Continue }

data class SessionTrack(
    val id: String,
    /** URI do documento de origem (Storage Access Framework). O arquivo não é copiado. */
    val sourceUri: String,
    /** Nome de exibição. Nulo quando nem o provedor nem o URI informam um nome. */
    val displayName: String?,
    val format: AudioFormat,
    val metadata: TrackMetadata = TrackMetadata(),
    val validation: TrackValidation = TrackValidation.Pending,
    /** Volume, mudo e solo (Etapa 3.10). */
    val mix: TrackMix = TrackMix(),
    /** Bus da faixa (Etapa 4.11); nulo = sem bus. */
    val busId: String? = null,
    /** "Não transpor" (Etapa 4.14): fica no tom original quando a música é transposta. */
    val transposeFixed: Boolean = false,
    /** "Vai para o L (banda)" (Etapa 4.16.3): no modo dividido, sai em mono no L. */
    val splitLeft: Boolean = false,
    /**
     * Cópia WAV de uma faixa em outro formato (Etapa 4.19), na pasta privada do app ("file://…");
     * nula enquanto não foi convertida. O arquivo de origem não muda.
     */
    val convertedUri: String? = null,
    /**
     * Faixa em outro formato tocada direto, sem cópia WAV (escolha feita ao adicionar): o arquivo é
     * decodificado para a memória a cada carga da música.
     */
    val playDirect: Boolean = false,
    /** Nome dado pelo usuário no editor; nulo = o nome do arquivo. O arquivo não muda. */
    val customName: String? = null,
) {
    /** Nome mostrado: o escolhido pelo usuário ou o do arquivo, sem a extensão. */
    val title: String? get() = customName ?: displayName?.substringBeforeLast('.')

    /** O WAV que o motor abre: o próprio arquivo ou a cópia convertida; nulo enquanto não há cópia. */
    val playUri: String? get() = if (format == AudioFormat.WAV) sourceUri else convertedUri

    /** Tocada direto agora: outro formato, sem cópia e com decodificador no aparelho. */
    val decodesDirect: Boolean
        get() = playDirect && playUri == null && validation == TrackValidation.Decodable

    /** De onde sai a forma de onda: o WAV tocado ou, na leitura direta, o próprio arquivo (MP3…). */
    val waveformUri: String? get() = playUri ?: sourceUri.takeIf { decodesDirect }

    /** O motor consegue tocar: WAV, cópia convertida ou leitura direta. */
    val playable: Boolean get() = playUri != null || decodesDirect

    /** Faixa em outro formato, com decodificador no aparelho e ainda sem cópia WAV (nem leitura direta). */
    val needsConversion: Boolean
        get() = format != AudioFormat.WAV && convertedUri == null && !playDirect && validation == TrackValidation.Decodable
}

data class TrackMetadata(
    val sizeBytes: Long? = null,
    /** MIME informado pelo provedor do documento (pode ser genérico ou ausente). */
    val mimeType: String? = null,
    /** MIME do fluxo de áudio encontrado dentro do arquivo, ex.: "audio/raw", "audio/mpeg". */
    val codecMime: String? = null,
    /** Duração informada pelo contêiner; nula quando o arquivo não a declara. */
    val durationMs: Long? = null,
    val sampleRateHz: Int? = null,
    val channelCount: Int? = null,
    /** Se o app conseguiu manter permissão de leitura para usar o arquivo depois. */
    val persistentAccess: Boolean = false,
)

/**
 * Resultado da verificação técnica de uma faixa. Identificar o formato pelo nome ou MIME não basta:
 * só [Decodable] indica que o aparelho tem um decodificador para o fluxo de áudio do arquivo.
 */
sealed interface TrackValidation {
    /** Arquivo identificado; verificação ainda em andamento. */
    data object Pending : TrackValidation

    /** O contêiner foi lido e existe um decodificador no aparelho para o áudio contido. */
    data object Decodable : TrackValidation

    /** O arquivo foi aberto, mas este aparelho não tem decodificador para o áudio (ou não há faixa de áudio). */
    data class NoDecoder(val codecMime: String?) : TrackValidation

    /** O arquivo não pôde ser aberto ou lido. */
    data object Unreadable : TrackValidation
}
