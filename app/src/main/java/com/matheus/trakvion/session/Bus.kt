package com.matheus.trakvion.session

/**
 * Bus (Etapa 4.11): grupo de faixas da música com fader, mudo e solo próprios (ex.: Bateria, Vozes).
 * O volume de cada faixa do bus é o fader dela × o fader do bus; a regra completa fica em [MixMath].
 * Cada faixa fica em no máximo um bus ([SessionTrack.busId]). Salvo com a música, como a mixagem.
 */
data class Bus(
    val id: String,
    val name: String,
    val mix: TrackMix = TrackMix(),
) {
    companion object {
        /** Buses por música: cabe na tela do mixer, em paisagem e em retrato. */
        const val MAX_PER_SONG = 8
        const val MAX_NAME_LENGTH = 16

        /** Nomes sugeridos ao criar um bus (o usuário pode digitar outro). */
        val SuggestedNames = listOf("Bateria", "Percussão", "Baixo", "Guitarras", "Teclados", "Vozes", "Guia")

        /** Nome aparado; nulo se vazio ou longo demais. */
        fun validName(text: String): String? =
            text.trim().takeIf { it.isNotEmpty() && it.length <= MAX_NAME_LENGTH }
    }
}
