package com.matheus.trakvion.waveform

import com.matheus.trakvion.audio.AudioFormat
import com.matheus.trakvion.setlist.Setlist
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import java.io.IOException

/**
 * Formas de onda das faixas da setlist (Etapa 3.7).
 *
 *  - Cache primeiro: ler o cache é barato e vale a qualquer momento.
 *  - Gerar (ler o WAV inteiro) só com [canGenerate] verdadeiro, isto é, com o transporte parado ou
 *    pausado. Se a reprodução começar no meio, a geração pausa no próximo passo (cerca de 2 s de
 *    áudio lidos por passo) e continua quando parar, sem competir com o streaming pelo armazenamento.
 *  - A música atual vem primeiro; depois as outras, na ordem da setlist.
 *  - Arquivos que saíram da setlist têm o cache apagado; uma geração em andamento deles é cancelada.
 *
 * Todo o trabalho roda em [workDispatcher] (uma thread de baixa prioridade).
 */
class WaveformRepository(
    private val source: PeakSource,
    private val cache: WaveformCache,
    private val setlist: StateFlow<Setlist>,
    private val canGenerate: StateFlow<Boolean>,
    scope: CoroutineScope,
    workDispatcher: CoroutineDispatcher,
    private val bucketsPerStep: Int = 200,
    /** Motivo de cada forma de onda indisponível (o app manda para o logcat). */
    private val log: (String) -> Unit = {},
) {
    private val _tracks = MutableStateFlow<Map<String, TrackWaveform>>(emptyMap())
    /** Situação por URI de arquivo. */
    val tracks: StateFlow<Map<String, TrackWaveform>> = _tracks.asStateFlow()

    /** Forma de onda da música atual, pronta para a linha do tempo. */
    val current: StateFlow<SongWaveform> = combine(setlist, _tracks, canGenerate) { list, tracks, allowed ->
        WaveformMath.songWaveform(list.current, tracks, allowed)
    }.stateIn(scope, SharingStarted.Eagerly, SongWaveform.None)

    private val kicks = Channel<Unit>(Channel.CONFLATED)
    // Só a thread de trabalho mexe nestes dois.
    private val fingerprints = mutableMapOf<String, String>()
    private val lookedUp = mutableSetOf<String>()

    init {
        scope.launch { setlist.collect { kicks.trySend(Unit) } }
        scope.launch { canGenerate.collect { if (it) kicks.trySend(Unit) } }
        scope.launch(workDispatcher) { for (kick in kicks) work() }
    }

    private suspend fun work() {
        val list = setlist.value
        val uris = usedUris(list)
        cache.retain(uris)
        _tracks.update { states -> states.filterKeys { it in uris } }
        lookedUp.retainAll(uris)
        fingerprints.keys.retainAll(uris)

        for (song in list.songs) for (track in song.tracks) {
            if (track.waveformUri == null) set(track.sourceUri, TrackWaveform.Unavailable(UnavailableReason.NotWav))
        }
        for (uri in orderedWavUris(list)) {
            if (lookedUp.add(uri)) lookUpCache(uri)
        }
        while (canGenerate.value) {
            val next = orderedWavUris(setlist.value).firstOrNull { needsWork(it) } ?: break
            generate(next)
        }
    }

    private fun needsWork(uri: String): Boolean = when (_tracks.value[uri]) {
        null, TrackWaveform.Pending, is TrackWaveform.Generating -> true
        else -> false
    }

    /**
     * Arquivos com forma de onda (WAV, cópias e faixas tocadas direto) com a música atual primeiro,
     * depois a setlist em ordem, sem repetir.
     */
    private fun orderedWavUris(list: Setlist): List<String> {
        val songs = listOfNotNull(list.current) + list.songs.filter { it.id != list.currentId }
        return songs.flatMap { song -> song.tracks.mapNotNull { it.waveformUri } }.distinct()
    }

    private fun lookUpCache(uri: String) {
        val fingerprint = source.fingerprint(uri)
        if (fingerprint == null) {
            set(uri, TrackWaveform.Unavailable(UnavailableReason.Unreadable))
            return
        }
        fingerprints[uri] = fingerprint
        set(uri, cache.read(uri, fingerprint)?.let { TrackWaveform.Ready(it) } ?: TrackWaveform.Pending)
    }

    private suspend fun generate(uri: String) {
        val fingerprint = fingerprints[uri] ?: source.fingerprint(uri)?.also { fingerprints[uri] = it }
        if (fingerprint == null) {
            set(uri, TrackWaveform.Unavailable(UnavailableReason.Unreadable))
            return
        }
        val job = when (val opened = source.open(uri)) {
            is PeakOpenResult.Unavailable -> {
                set(uri, TrackWaveform.Unavailable(opened.reason))
                return
            }
            is PeakOpenResult.Opened -> opened.job
        }
        job.use {
            set(uri, TrackWaveform.Generating(0f))
            while (!job.isDone) {
                if (!canGenerate.value) canGenerate.first { it }  // Tocando: espera parar ou pausar.
                if (uri !in usedUris(setlist.value)) return    // Saiu da setlist: cancela.
                val status = job.step(bucketsPerStep)
                if (status != 0) {
                    log("Erro ao ler os picos ($status): $uri")
                    set(uri, TrackWaveform.Unavailable(UnavailableReason.Unreadable))
                    return
                }
                val total = job.totalBuckets
                set(uri, TrackWaveform.Generating(if (total > 0) job.doneBuckets.toFloat() / total else 1f))
                yield()
            }
            val peaks = job.result()
            try {
                cache.write(uri, fingerprint, peaks)
            } catch (_: IOException) {
                // Sem espaço: a forma de onda vale nesta execução e é refeita na próxima.
            }
            set(uri, TrackWaveform.Ready(peaks))
        }
    }

    /** Chaves: o documento de cada faixa e, para as convertidas, a cópia WAV (Etapa 4.19). */
    private fun usedUris(list: Setlist): Set<String> =
        list.sourceUris() + list.songs.flatMap { it.tracks }.mapNotNull { it.playUri }

    private fun set(uri: String, state: TrackWaveform) {
        if (state is TrackWaveform.Unavailable && state.reason != UnavailableReason.NotWav) log("Forma de onda indisponível (${state.reason}): $uri")
        _tracks.update { it + (uri to state) }
    }
}
