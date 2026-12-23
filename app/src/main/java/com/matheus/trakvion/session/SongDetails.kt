package com.matheus.trakvion.session

import kotlin.math.roundToLong

/**
 * Tempo medido no áudio da música (para o metrônomo): BPM exato e onde caem as batidas. Vale só
 * enquanto o BPM da música for [forBpm] (o BPM que estava valendo quando foi medido); mudado à mão,
 * o metrônomo volta para o BPM digitado até medir de novo.
 */
data class BeatGrid(
    val bpm: Double,
    /** Uma batida qualquer, em ms da música; as outras caem a cada 60000 / [bpm] ms. */
    val phaseMs: Double,
    val forBpm: Int,
    /** O BPM da música foi preenchido pela medição (não digitado): pode ser refeito sozinho. */
    val autoBpm: Boolean = false,
    /** BPM lido nos nomes dos arquivos ("…-69bpm-…") usado na medição, se havia. */
    val nameHint: Int? = null,
    /** O compasso já foi medido com esta grade (achado ou não): não mede de novo. */
    val meterChecked: Boolean = false,
) {
    val periodMs: Double get() = 60_000.0 / bpm

    /**
     * A batida mais perto de [ms] (para o 1º tempo cair no lugar certo). Antes do começo da música
     * não vale: aí é a primeira batida depois dele.
     */
    fun snap(ms: Long): Long {
        var k = Math.round((ms - phaseMs) / periodMs)
        if (phaseMs + k * periodMs < 0) k++
        return (phaseMs + k * periodMs).roundToLong()
    }
}

/**
 * Dados musicais da música. Tom, BPM e compasso são digitados pelo usuário; sem BPM digitado, o
 * app preenche com o medido no áudio ([beatGrid]). Campo vazio fica vazio, e a tela não mostra nada
 * no lugar.
 */
data class SongDetails(
    /** Ex.: "C", "F#", "Bb", "Am". */
    val key: String? = null,
    val bpm: Int? = null,
    /** Ex.: "4/4", "6/8". */
    val timeSignature: String? = null,
    /** Tempo medido no áudio (metrônomo no BPM exato e na batida). */
    val beatGrid: BeatGrid? = null,
) {
    companion object {
        const val MIN_BPM = 20
        const val MAX_BPM = 300
        private val KeyPattern = Regex("^[A-G](#|b)?m?$")
        private val TimeSignaturePattern = Regex("^([1-9]|1[0-6])/(1|2|4|8|16)$")

        /**
         * Valida o texto digitado. Campos em branco viram nulos. Retorna os erros por campo; o
         * resultado só é usado quando não há erro.
         */
        fun parse(key: String, bpm: String, timeSignature: String): Parsed {
            val keyText = normalizeKey(key)
            val bpmText = bpm.trim()
            val signatureText = timeSignature.trim().replace(" ", "")
            val bpmValue = bpmText.toIntOrNull()
            val errors = buildSet {
                if (keyText != null && !KeyPattern.matches(keyText)) add(Field.Key)
                if (bpmText.isNotEmpty() && (bpmValue == null || bpmValue !in MIN_BPM..MAX_BPM)) add(Field.Bpm)
                if (signatureText.isNotEmpty() && !TimeSignaturePattern.matches(signatureText)) add(Field.TimeSignature)
            }
            return Parsed(
                details = SongDetails(
                    key = keyText,
                    bpm = bpmValue.takeIf { bpmText.isNotEmpty() },
                    timeSignature = signatureText.ifEmpty { null },
                ),
                errors = errors,
            )
        }

        /** "f#" → "F#", "bbm" → "Bbm": primeira letra maiúscula, o resto como digitado. */
        private fun normalizeKey(text: String): String? {
            val trimmed = text.trim().replace(" ", "")
            if (trimmed.isEmpty()) return null
            return trimmed.first().uppercaseChar() + trimmed.drop(1)
        }
    }

    enum class Field { Key, Bpm, TimeSignature }

    class Parsed(val details: SongDetails, val errors: Set<Field>) {
        val isValid: Boolean get() = errors.isEmpty()
    }
}
