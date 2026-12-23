package com.matheus.trakvion.guide

import com.matheus.trakvion.session.Section
import com.matheus.trakvion.session.SectionKind
import java.text.Normalizer

/** Uma palavra reconhecida na voz guia, com o tempo na música (ms) e a probabilidade (0 a 1) do reconhecimento. */
data class GuideWord(val text: String, val startMs: Long, val endMs: Long, val probability: Float = 1f)

/**
 * Um anúncio de parte achado na voz guia: "Verso 2", "Refrão", "Bridge"… [startMs]-[endMs] é o trecho falado (não o
 * começo da parte, que vem depois: [GuideCueTiming]). [number] só para verso; [customName] só para [SectionKind.Custom].
 * [text]: o que foi ouvido, como veio do reconhecimento.
 */
data class GuideCue(
    val kind: SectionKind,
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val probability: Float,
    val number: Int? = null,
    val customName: String? = null,
)

/**
 * Do texto reconhecido na voz guia (palavras com tempo) aos anúncios de parte. Vocabulário fechado, em português e
 * inglês (as guias de multitracks brasileiras vêm nos dois). O resto é ignorado: contagem ("um, dois, três, quatro"),
 * avisos de dinâmica ("todos", "só voz", "build") e o que o reconhecimento inventa no silêncio ("Obrigado.").
 */
object GuideCueParser {

    /** Palavras com menos de [GAP_MS] entre elas são a mesma fala. */
    const val GAP_MS = 700L

    /** Anúncio do mesmo tipo repetido a menos disso é o mesmo anúncio (o reconhecimento às vezes duplica). */
    const val REPEAT_MS = 4_000L

    /** Termo (sem acento, minúsculo, palavras separadas por espaço) → tipo; nome livre para os que não são tipo. */
    private data class Term(val words: List<String>, val kind: SectionKind, val customName: String? = null)

    private val TERMS: List<Term> = buildList {
        fun add(kind: SectionKind, vararg phrases: String, name: String? = null) =
            phrases.forEach { add(Term(it.split(' '), kind, name)) }
        add(SectionKind.Intro, "intro", "introducao", "introduction")
        add(SectionKind.Verse, "verso", "verse", "estrofe")
        add(SectionKind.PreChorus, "pre refrao", "prerefrao", "pre chorus", "prechorus")
        // "frão": o reconhecimento às vezes parte "refrão" em "Ei, frão" (visto na guia real).
        add(SectionKind.Chorus, "refrao", "frao", "chorus", "refrain")
        add(SectionKind.Bridge, "ponte", "bridge")
        add(SectionKind.Instrumental, "instrumental")
        add(SectionKind.Interlude, "interludio", "interlude")
        add(SectionKind.Solo, "solo")
        add(SectionKind.Break, "break", "quebra")
        add(SectionKind.Outro, "final", "fim", "fin", "outro", "ending", "encerramento")
        add(SectionKind.Custom, "tag", name = "Tag")
        add(SectionKind.Custom, "vamp", name = "Vamp")
        add(SectionKind.Custom, "turnaround", name = "Turnaround")
        // Momento livre de adoração, comum nas guias de louvor brasileiras.
        add(SectionKind.Custom, "ministracao", name = "Ministração")
        add(SectionKind.Custom, "a capela", "acapela", "a cappella", "acapella", name = "A capela")
    }.sortedByDescending { it.words.size }  // o mais longo primeiro: "pré-refrão" antes de "refrão"

    /** "Refrão final", "último refrão", "last chorus": o modificador não vira outra parte. */
    private val MODIFIERS = setOf("final", "ultimo", "ultima", "last")

    private val CARDINALS = mapOf(
        "um" to 1, "uma" to 1, "dois" to 2, "duas" to 2, "tres" to 3, "quatro" to 4, "cinco" to 5, "seis" to 6,
        "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6,
    )
    private val ORDINALS = mapOf(
        "primeiro" to 1, "primeira" to 1, "segundo" to 2, "segunda" to 2, "terceiro" to 3, "terceira" to 3,
        "quarto" to 4, "quarta" to 4, "first" to 1, "second" to 2, "third" to 3, "fourth" to 4,
    )

    /** Uma palavra da fala já normalizada, com o tempo e a probabilidade da palavra de onde veio. */
    private data class Token(val text: String, val word: GuideWord)

    fun parse(words: List<GuideWord>): List<GuideCue> {
        val cues = utterances(words.sortedBy { it.startMs }).flatMap(::cuesIn)
        return cues.fold(mutableListOf<GuideCue>()) { kept, cue ->
            val last = kept.lastOrNull()
            if (last != null && last.kind == cue.kind && last.customName == cue.customName &&
                last.number == cue.number && cue.startMs - last.endMs < REPEAT_MS
            ) {
                kept[kept.lastIndex] = last.copy(endMs = maxOf(last.endMs, cue.endMs))
            } else {
                kept += cue
            }
            kept
        }
    }

    /** Sem acento, minúsculo, só letras e números ("Pré-refrão!" → "pre refrao"). */
    internal fun normalize(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
            .lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()

    private fun utterances(words: List<GuideWord>): List<List<GuideWord>> {
        val groups = mutableListOf<MutableList<GuideWord>>()
        for (w in words) {
            val current = groups.lastOrNull()
            if (current != null && w.startMs - current.last().endMs < GAP_MS) current += w else groups += mutableListOf(w)
        }
        return groups
    }

    private fun cuesIn(utterance: List<GuideWord>): List<GuideCue> {
        // Uma palavra do reconhecimento pode trazer mais de uma ("Pré-refrão" → "pre", "refrao"; "verso2" → "verso", "2").
        val tokens = utterance.flatMap { w ->
            normalize(w.text).replace(Regex("(?<=[a-z])(?=[0-9])|(?<=[0-9])(?=[a-z])"), " ")
                .split(' ').filter { it.isNotEmpty() }.map { Token(it, w) }
        }
        val text = utterance.joinToString(" ") { it.text.trim() }
        val cues = mutableListOf<GuideCue>()
        var i = 0
        while (i < tokens.size) {
            val term = TERMS.firstOrNull { t -> t.words.indices.all { tokens.getOrNull(i + it)?.text == t.words[it] } }
            // "final" sozinho é o final; colado num tipo ("refrão final") é só modificador.
            val isModifier = term != null && term.words.size == 1 && term.words[0] in MODIFIERS &&
                (termAt(tokens, i + 1) != null || termAt(tokens, i - 1)?.let { it.words.single() !in MODIFIERS } == true)
            if (term == null || isModifier) {
                i++
                continue
            }
            var first = i
            var last = i + term.words.size - 1
            var number: Int? = null
            if (term.kind == SectionKind.Verse) {
                ORDINALS[tokens.getOrNull(i - 1)?.text]?.let { number = it; first = i - 1 }
                if (number == null) {
                    val next = tokens.getOrNull(last + 1)?.text
                    val value = next?.toIntOrNull() ?: CARDINALS[next]
                    // "Verso, 1, 2, 3, 4" é contagem, não o verso 1.
                    val after = tokens.getOrNull(last + 2)?.text
                    val afterValue = after?.toIntOrNull() ?: CARDINALS[after]
                    if (value != null && value in 1..9 && afterValue != value + 1) {
                        number = value
                        last += 1
                    }
                }
            }
            val words = tokens.subList(first, last + 1).map { it.word }.distinct()
            cues += GuideCue(
                kind = term.kind,
                startMs = words.first().startMs,
                endMs = words.last().endMs,
                text = text,
                probability = words.map { it.probability }.average().toFloat(),
                number = number,
                customName = term.customName?.let(Section::validCustomName),
            )
            i = last + 1
        }
        return cues
    }

    private fun termAt(tokens: List<Token>, i: Int): Term? =
        TERMS.firstOrNull { t -> t.words.indices.all { tokens.getOrNull(i + it)?.text == t.words[it] } }
}
