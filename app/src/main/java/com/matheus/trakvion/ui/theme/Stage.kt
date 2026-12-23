package com.matheus.trakvion.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Cores funcionais do palco, num lugar só. São discretas (dessaturadas) para não competir com o
 * verde do tema: identificam tipo de seção, mudo e solo, e diferenciam os cards sem capa.
 */
object StageColors {
    // Seções (marcador e faixa de fundo).
    val SectionIntro = Color(0xFF4FA89A)
    val SectionVerse = Color(0xFF7D93C9)
    val SectionPreChorus = Color(0xFF9C86C2)
    val SectionChorus = Color(0xFFD39A5E)
    val SectionBridge = Color(0xFFC07F96)
    val SectionInstrumental = Color(0xFF8CAF6E)
    val SectionInterlude = Color(0xFF6FAFB8)
    val SectionSolo = Color(0xFFD27C6A)
    val SectionBreak = Color(0xFFB5A58A)
    val SectionOutro = Color(0xFF8F8F8F)
    val SectionCustom = Color(0xFFC9B05A)

    // Mixer.
    val Mute = Color(0xFFC9564F)
    val Solo = Color(0xFFD9B648)

    /** Botão do fader (cinza de mesa). */
    val FaderThumb = Color(0xFF2E2E2E)

    // Barra de transporte (Etapa 4.7, cores da referência do Playback).
    /** Voltar ao início (|◀). */
    val TransportReturn = Color(0xFFEE7036)
    /** Fade de performance. */
    val FadeYellow = Color(0xFFE8C12E)

    /** Texto sobre um preenchimento colorido (marcador, M/S ligados). */
    val OnColored = Color(0xFF050505)

    /** Cards sem capa: cinzas com leve variação, estáveis por música. */
    val CardTiles = listOf(
        Color(0xFF1E1E1E), Color(0xFF232323), Color(0xFF282828), Color(0xFF1B1B1B),
        Color(0xFF262626), Color(0xFF202020), Color(0xFF2B2B2B), Color(0xFF191919),
    )
    val CardInitials = Color(0xFFE6E6E6)
}

/** Formas do palco: cantos pequenos, como em equipamento. */
object StageShapes {
    /** Painéis grandes (barra superior, linha do tempo, mixer). */
    val Panel = RoundedCornerShape(8.dp)
    /** Botões e caixas da barra, cards, colunas do mixer. */
    val Control = RoundedCornerShape(6.dp)
    /** Marcadores, etiquetas, M/S. */
    val Small = RoundedCornerShape(4.dp)
}
