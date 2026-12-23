package com.matheus.trakvion.metronome

import com.matheus.trakvion.session.Section
import com.matheus.trakvion.session.SongDetails

/** Click (som forte no 1º tempo) ou Contagem (voz de cada tempo do compasso). */
enum class MetronomeMode { Click, Count }

/**
 * Ajustes do metrônomo que valem para todas as músicas (Etapa 4.12): modo, som do click, idioma da
 * contagem e volume. Tempo e compasso não ficam aqui: são da música (os mesmos do Tom/BPM).
 */
data class MetronomeSettings(
    val mode: MetronomeMode = MetronomeMode.Click,
    /** 0 Clássico, 1 Madeira, 2 Baqueta, 3 Cowbell (gerados no motor). */
    val clickKit: Int = 0,
    val language: CountLanguage = CountLanguage.Portuguese,
    /** 0 a [MAX_VOLUME] (ganho). */
    val volume: Float = DEFAULT_VOLUME,
    /** Panorama: -1 esquerda, 0 centro, 1 direita (R/L da faixa do metrônomo). */
    val pan: Float = 0f,
) {
    companion object {
        const val DEFAULT_VOLUME = 0.8f
        /** +6 dB, o topo do fader. */
        const val MAX_VOLUME = 2f
        val ClickKitNames = listOf("Clássico", "Madeira", "Baqueta", "Cowbell")
    }
}

/** O que o motor precisa para tocar o metrônomo agora (ver SessionTransport.setMetronome). */
data class MetronomeConfig(
    val enabled: Boolean = false,
    val bpm: Double = 0.0,
    val beatsPerBar: Int = 4,
    /** Partes de cada tempo: 3 no compasso composto ("1 e a"), senão 1. */
    val subdivisions: Int = 1,
    /** Posição da música do 1º tempo. */
    val originMs: Long = 0,
    val mode: MetronomeMode = MetronomeMode.Click,
    val clickKit: Int = 0,
    val volume: Float = MetronomeSettings.DEFAULT_VOLUME,
    val pan: Float = 0f,
    /** Tocar sozinho com a música parada (o motor mantém a saída ligada). O app não usa mais: só com play. */
    val freeRunning: Boolean = false,
)

object MetronomeMath {
    /** Compassos oferecidos no menu (o usuário também pode digitar outro no Tom/BPM). */
    val TimeSignatures = listOf("2/4", "3/4", "4/4", "6/8", "12/8")

    /** Compassos com contagem por voz; nos outros, o modo Contagem toca o click. Sem compasso = 4/4. */
    val CountSignatures = setOf("4/4", "6/8")

    fun hasCount(timeSignature: String?): Boolean = (timeSignature?.replace(" ", "") ?: "4/4") in CountSignatures

    private fun numerator(timeSignature: String?): Int? =
        timeSignature?.substringBefore('/')?.trim()?.toIntOrNull()?.takeIf { it in 1..16 }

    /**
     * Compasso composto (6/8, 9/8, 12/8): o tempo é a semínima pontuada e cada tempo tem 3 colcheias
     * (na Contagem do 6/8, "1, 2, 3, 4, 5, 6"). O BPM digitado é o da semínima, como no DAW e nos
     * arquivos de multitrack ("CLICK - 77_6-8": colcheias a 154); ver [engineBpm].
     */
    fun isCompound(timeSignature: String?): Boolean {
        val n = numerator(timeSignature) ?: return false
        return timeSignature?.substringAfter('/', "")?.trim() == "8" && n >= 6 && n % 3 == 0
    }

    /** Tempos por compasso: o numerador (no composto, um terço dele); sem compasso, 4. */
    fun beatsPerBar(timeSignature: String?): Int {
        val n = numerator(timeSignature) ?: return 4
        return if (isCompound(timeSignature)) n / 3 else n
    }

    fun subdivisions(timeSignature: String?): Int = if (isCompound(timeSignature)) 3 else 1

    /**
     * Tempo que o motor conta: no composto, a semínima pontuada (2/3 do BPM da semínima, que é o
     * digitado e o medido no áudio); nos outros, o próprio BPM.
     */
    fun engineBpm(bpm: Double, timeSignature: String?): Double = if (isCompound(timeSignature)) bpm * 2 / 3 else bpm

    /** 1º tempo do metrônomo: o início da 1ª seção; sem seções, o começo da música. */
    fun originMs(sections: List<Section>): Long = sections.minOfOrNull { it.startMs } ?: 0

    /**
     * Configuração para o motor. Liga só com o metrônomo ligado e a música com BPM, e só soa com a
     * música tocando (nunca sozinho com ela parada). Com o tempo detectado da música ([BeatGrid]
     * feito para o BPM atual), usa o BPM exato e o 1º tempo encaixado na batida.
     */
    fun config(
        enabled: Boolean,
        settings: MetronomeSettings,
        details: SongDetails?,
        sections: List<Section>,
        muted: Boolean = false,
    ): MetronomeConfig {
        val bpm = details?.bpm?.takeIf { it > 0 }
        val on = enabled && bpm != null
        val grid = details?.beatGrid?.takeIf { bpm != null && it.forBpm == bpm }
        return MetronomeConfig(
            enabled = on,
            bpm = engineBpm(grid?.bpm ?: bpm?.toDouble() ?: 0.0, details?.timeSignature),
            beatsPerBar = beatsPerBar(details?.timeSignature),
            subdivisions = subdivisions(details?.timeSignature),
            originMs = grid?.snap(originMs(sections)) ?: originMs(sections),
            mode = if (hasCount(details?.timeSignature)) settings.mode else MetronomeMode.Click,
            clickKit = settings.clickKit.coerceIn(0, MetronomeSettings.ClickKitNames.lastIndex),
            volume = if (muted) 0f else settings.volume.coerceIn(0f, MetronomeSettings.MAX_VOLUME),
            pan = settings.pan.coerceIn(-1f, 1f),
            freeRunning = false,
        )
    }
}

/** Situação das vozes do idioma escolhido (para o menu). */
enum class MetronomeVoiceStatus { NotLoaded, Loading, Ready, Unavailable, Failed }
