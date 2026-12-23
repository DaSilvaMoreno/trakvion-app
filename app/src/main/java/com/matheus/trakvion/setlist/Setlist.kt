package com.matheus.trakvion.setlist

import com.matheus.trakvion.session.EndAction
import com.matheus.trakvion.session.MultitrackSession

/**
 * Setlist: músicas em ordem de apresentação. Cada música é uma [MultitrackSession] (faixas que
 * tocam juntas). [currentId] é a música do transporte (a que toca ou tocará no próximo play);
 * [nextId] é a marcada como próxima enquanto outra toca. Marcar a próxima não mexe no áudio: ela
 * só passa a ser a atual quando o usuário para e toca de novo, ou no avanço automático (Etapa 4.2).
 */
data class Setlist(
    val songs: List<MultitrackSession> = emptyList(),
    val currentId: String? = null,
    val nextId: String? = null,
) {
    val current: MultitrackSession? get() = currentId?.let(::song)
    val next: MultitrackSession? get() = nextId?.let(::song)

    fun song(id: String): MultitrackSession? = songs.firstOrNull { it.id == id }

    /** Arquivos usados por qualquer música; suas permissões de leitura devem ser mantidas. */
    fun sourceUris(): Set<String> = songs.flatMapTo(mutableSetOf()) { song -> song.tracks.map { it.sourceUri } }

    /** Adiciona ao fim. A primeira música da lista vira a atual. */
    fun withSongAdded(song: MultitrackSession): Setlist =
        if (song(song.id) != null) this
        else copy(songs = songs + song, currentId = currentId ?: song.id)

    fun withSongUpdated(id: String, transform: (MultitrackSession) -> MultitrackSession): Setlist =
        copy(songs = songs.map { if (it.id == id) transform(it) else it })

    /**
     * Remove a música. Se era a atual, a marcada como próxima assume; sem próxima, a que estava
     * logo abaixo (ou a última da lista).
     */
    fun withoutSong(id: String): Setlist {
        val index = songs.indexOfFirst { it.id == id }
        if (index < 0) return this
        val remaining = songs.filterIndexed { i, _ -> i != index }
        val next = nextId.takeIf { it != id }
        val current = when {
            currentId != id -> currentId
            next != null -> next
            else -> (remaining.getOrNull(index) ?: remaining.lastOrNull())?.id
        }
        return Setlist(remaining, current, next.takeIf { it != current })
    }

    /** Move a música [offset] posições (negativo = para cima). Fora dos limites, não faz nada. */
    fun withSongMoved(id: String, offset: Int): Setlist {
        val from = songs.indexOfFirst { it.id == id }
        if (from < 0) return this
        val to = from + offset
        if (to !in songs.indices || to == from) return this
        return copy(songs = songs.toMutableList().apply { add(to, removeAt(from)) })
    }

    /** Torna a música a atual (usado com o transporte parado ou pausado). */
    fun selected(id: String): Setlist =
        if (song(id) == null) this else copy(currentId = id, nextId = nextId.takeIf { it != id })

    /** Marca a música como próxima; tocar de novo na mesma (ou na atual) desmarca. */
    fun cued(id: String): Setlist = when {
        song(id) == null -> this
        id == currentId || id == nextId -> copy(nextId = null)
        else -> copy(nextId = id)
    }

    /** A próxima marcada passa a ser a atual. */
    fun advanced(): Setlist = nextId?.let { copy(currentId = it, nextId = null) } ?: this

    /**
     * A música atual segue sozinha ao terminar (Etapa 4.2): sempre que há uma próxima marcada (marcar
     * já é a escolha) ou, sem marcação, quando ela tem "seguir" ligado.
     */
    val continuesAtEnd: Boolean
        get() = next != null || current?.endAction == EndAction.Continue

    /**
     * Para onde o avanço automático vai: a próxima marcada; sem marcação e com "seguir", a seguinte
     * na ordem. Nula quando a música atual para no fim ou é a última sem próxima marcada.
     */
    val following: MultitrackSession?
        get() {
            next?.let { return it }
            if (current?.endAction != EndAction.Continue) return null
            val index = songs.indexOfFirst { it.id == currentId }
            return if (index < 0) null else songs.getOrNull(index + 1)
        }

    /**
     * Avanço automático: [following] vira a atual e a marcação de próxima passa para a seguinte a
     * ela na ordem (nenhuma se ela for a última).
     */
    fun autoAdvanced(): Setlist = following?.let { autoAdvancedTo(it.id) } ?: this

    /**
     * Avanço para [id] (no crossfade, a música que já entrou no motor), com a mesma regra da
     * marcação: a próxima passa a ser a seguinte a ela na ordem. Música inexistente: nada muda.
     */
    fun autoAdvancedTo(id: String): Setlist {
        val target = song(id) ?: return this
        val after = songs.getOrNull(songs.indexOf(target) + 1)?.id
        return copy(currentId = target.id, nextId = after)
    }

    /** Corrige referências a músicas inexistentes (arquivo salvo editado à mão ou antigo). */
    fun normalized(): Setlist {
        val current = currentId?.takeIf { song(it) != null } ?: songs.firstOrNull()?.id
        val next = nextId?.takeIf { song(it) != null && it != current }
        return if (current == currentId && next == nextId) this else copy(currentId = current, nextId = next)
    }
}
