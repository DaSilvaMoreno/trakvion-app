package com.matheus.trakvion.session

import kotlin.math.log10
import kotlin.math.pow

/**
 * Mixagem de uma faixa (Etapa 3.10). [fader] é a posição do fader (0 a 1), não o ganho: a curva
 * fica em [FaderCurve]. Salva com a música.
 */
data class TrackMix(
    val fader: Float = FaderCurve.UNITY,
    val muted: Boolean = false,
    val solo: Boolean = false,
    val pan: Float = 0f,
)

/**
 * Curva de mesa: 0 = desligado; 0 a 75% vai de −60 dB a 0 dB (linear em dB); 75% = 0 dB; acima,
 * até +6 dB no topo.
 */
object FaderCurve {
    const val UNITY = 0.75f
    const val MIN_DB = -60f
    const val MAX_DB = 6f

    /** dB da posição; nulo = desligado (−∞). */
    fun toDb(position: Float): Float? {
        val p = position.coerceIn(0f, 1f)
        if (p <= 0f) return null
        return if (p <= UNITY) MIN_DB * (1f - p / UNITY) else MAX_DB * (p - UNITY) / (1f - UNITY)
    }

    fun toGain(position: Float): Float = toDb(position)?.let { 10f.pow(it / 20f) } ?: 0f

    /** Inverso de [toDb], para testes e para levar um ganho de volta ao fader. */
    fun fromDb(db: Float): Float = when {
        db <= MIN_DB -> 0f
        db <= 0f -> UNITY * (1f - db / MIN_DB)
        else -> UNITY + (1f - UNITY) * (db.coerceAtMost(MAX_DB) / MAX_DB)
    }

    fun fromGain(gain: Float): Float = if (gain <= 0f) 0f else fromDb(20f * log10(gain))
}

object MixMath {
    /**
     * Ganho efetivo de cada faixa (por id).
     *
     * Sem buses (Etapa 3.10): com alguma faixa em solo, só as em solo tocam (no seu volume); sem
     * solo, faixa em mudo fica em 0; as demais, no volume do fader.
     *
     * Com buses (Etapa 4.11): o volume é o fader da faixa × o fader do bus dela. Bus em mudo cala
     * todas as faixas dele (sempre vence). Com algum solo (de faixa, ou de um bus que tenha faixas),
     * tocam só as faixas em solo e as faixas dos buses em solo; dentro de um bus em solo, faixa em
     * mudo continua muda. Faixa apontando para um bus que não existe conta como sem bus.
     */
    fun effectiveGains(tracks: List<SessionTrack>, buses: List<Bus> = emptyList()): Map<String, Float> {
        val busById = buses.associateBy { it.id }
        val audible = audibleTracks(tracks, buses)
        return tracks.associate { track ->
            val busGain = track.busId?.let(busById::get)?.let { FaderCurve.toGain(it.mix.fader) } ?: 1f
            track.id to if (track.id in audible) FaderCurve.toGain(track.mix.fader) * busGain else 0f
        }
    }

    /** Faixas que tocam pela regra de mudo e solo (sem olhar os faders); o mixer acende as outras como caladas. */
    fun audibleTracks(tracks: List<SessionTrack>, buses: List<Bus> = emptyList()): Set<String> {
        val busById = buses.associateBy { it.id }
        val busOf = { track: SessionTrack -> track.busId?.let(busById::get) }
        val anySolo = tracks.any { it.mix.solo || busOf(it)?.mix?.solo == true }
        return tracks.filter { track ->
            val bus = busOf(track)
            when {
                bus?.mix?.muted == true -> false
                anySolo -> track.mix.solo || (bus?.mix?.solo == true && !track.mix.muted)
                else -> !track.mix.muted
            }
        }.mapTo(mutableSetOf()) { it.id }
    }
}
