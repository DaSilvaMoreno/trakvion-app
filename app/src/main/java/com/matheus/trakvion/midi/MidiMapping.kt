package com.matheus.trakvion.midi

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Botão do pedal aprendido (Etapa 4.15): o tipo da mensagem, o canal (1 a 16) e o número (nota,
 * controlador ou programa). O comando fica preso a esse canal.
 */
data class MidiTrigger(val kind: Kind, val channel: Int, val number: Int) {
    enum class Kind(val key: String) { Note("note"), Control("cc"), Program("pc"), MachineControl("mmc") }

    companion object {
        /**
         * O pisar de um botão: nota tocando, CC com valor 64 ou mais (o soltar manda menos) ou
         * Program Change. Nulo para o resto (soltar a nota, CC baixo).
         */
        fun pressOf(event: MidiEvent): MidiTrigger? = when (event) {
            is MidiEvent.NoteOn -> MidiTrigger(Kind.Note, event.channel, event.note)
            is MidiEvent.ControlChange -> if (event.value >= PRESS_VALUE) MidiTrigger(Kind.Control, event.channel, event.controller) else null
            is MidiEvent.ProgramChange -> MidiTrigger(Kind.Program, event.channel, event.program)
            is MidiEvent.MachineControl -> MidiTrigger(Kind.MachineControl, 1, event.command)
            is MidiEvent.NoteOff -> null
        }

        const val PRESS_VALUE = 64
    }
}

/**
 * Ações do app que um botão do pedal pode fazer (recomendação A da Etapa 4.15). [key] é o nome
 * salvo; não muda entre versões.
 */
enum class MidiAction(val key: String) {
    PlayPause("play_pause"),
    Stop("stop"),
    NextSong("next_song"),
    PreviousSong("previous_song"),
    FadeOut("fade_out"),
    VolumeFade("volume_fade"),
    Loop("loop"),
    NextSection("next_section"),
    PreviousSection("previous_section"),
    Section1("section_1"),
    Section2("section_2"),
    Section3("section_3"),
    Section4("section_4"),
    Section5("section_5"),
    Section6("section_6"),
    Section7("section_7"),
    Section8("section_8"),
    Metronome("metronome"),
    TransposeUp("transpose_up"),
    TransposeDown("transpose_down"),
    ;

    /** Para "Ir para a seção N": N (1 a 8); nulo nas outras. */
    val sectionNumber: Int? get() = key.removePrefix("section_").toIntOrNull()

    companion object {
        fun ofKey(key: String): MidiAction? = entries.firstOrNull { it.key == key }
    }
}

/**
 * Comandos aprendidos: cada ação com no máximo um botão, e cada botão em no máximo uma ação
 * (recomendação B: aprender o mesmo botão em outra ação move ele para lá). Vale para todas as
 * músicas (recomendação C).
 */
data class MidiMapping(val triggers: Map<MidiAction, MidiTrigger> = emptyMap()) {
    fun triggerFor(action: MidiAction): MidiTrigger? = triggers[action]

    fun actionFor(trigger: MidiTrigger): MidiAction? = triggers.entries.firstOrNull { it.value == trigger }?.key

    /** [action] passa a ser feita por [trigger]; se outra ação usava esse botão, ela fica sem. */
    fun learned(action: MidiAction, trigger: MidiTrigger): MidiMapping =
        MidiMapping(triggers.filterValues { it != trigger } + (action to trigger))

    fun cleared(action: MidiAction): MidiMapping = MidiMapping(triggers - action)

    fun encode(): String = JSONArray().apply {
        triggers.forEach { (action, trigger) ->
            put(JSONObject().apply {
                put("action", action.key)
                put("kind", trigger.kind.key)
                put("channel", trigger.channel)
                put("number", trigger.number)
            })
        }
    }.toString()

    companion object {
        /** Lê o que [encode] gravou; entradas desconhecidas ou inválidas são ignoradas. */
        fun decode(text: String?): MidiMapping {
            if (text.isNullOrBlank()) return MidiMapping()
            return try {
                val array = JSONArray(text)
                var mapping = MidiMapping()
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val action = MidiAction.ofKey(item.optString("action")) ?: continue
                    val kind = MidiTrigger.Kind.entries.firstOrNull { it.key == item.optString("kind") } ?: continue
                    val channel = item.optInt("channel", -1)
                    val number = item.optInt("number", -1)
                    if (channel !in 1..16 || number !in 0..127) continue
                    mapping = mapping.learned(action, MidiTrigger(kind, channel, number))
                }
                mapping
            } catch (_: JSONException) {
                MidiMapping()
            }
        }
    }
}
