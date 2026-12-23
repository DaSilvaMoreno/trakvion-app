package com.matheus.trakvion.midi

import android.content.Context

/** O que fazer com uma mensagem que chegou do pedal. */
sealed interface MidiInputResult {
    /** Nada: soltar, botão sem ação, ou repetição dentro da proteção. */
    data object Ignored : MidiInputResult
    /** O botão faz [action]. */
    data class Fire(val action: MidiAction) : MidiInputResult
    /** Estava aprendendo: [action] passou a ser feita por [trigger]. */
    data class Learned(val action: MidiAction, val trigger: MidiTrigger) : MidiInputResult
}

/**
 * Entrada do pedal (Etapa 4.15), sem Android: transforma mensagens em ações pelos comandos
 * aprendidos, aprende o próximo botão quando pedido e protege contra o pedal que "pisa duas vezes"
 * (recomendação E: a mesma ação de novo em menos de [REPEAT_GUARD_MS] é ignorada). Não é segura
 * entre threads: quem recebe do aparelho entrega numa thread só.
 */
class MidiInput(
    mapping: MidiMapping = MidiMapping(),
    private val nowMs: () -> Long,
) {
    var mapping: MidiMapping = mapping
        private set

    /** Ação esperando o próximo botão (modo "Aprender"); nula fora dele. */
    var learning: MidiAction? = null
        private set

    /** Último botão pisado (para o "Último sinal recebido" do menu), aprendido ou não. */
    var lastPress: MidiTrigger? = null
        private set

    private val lastFired = mutableMapOf<MidiAction, Long>()

    fun startLearning(action: MidiAction) {
        learning = action
    }

    fun cancelLearning() {
        learning = null
    }

    fun clear(action: MidiAction) {
        mapping = mapping.cleared(action)
    }

    fun replaceMapping(newMapping: MidiMapping) {
        mapping = newMapping
    }

    fun onEvent(event: MidiEvent): MidiInputResult {
        val trigger = MidiTrigger.pressOf(event) ?: return MidiInputResult.Ignored
        lastPress = trigger
        learning?.let { action ->
            learning = null
            mapping = mapping.learned(action, trigger)
            return MidiInputResult.Learned(action, trigger)
        }
        val action = mapping.actionFor(trigger) ?: return MidiInputResult.Ignored
        val now = nowMs()
        val previous = lastFired[action]
        if (previous != null && now - previous < REPEAT_GUARD_MS) return MidiInputResult.Ignored
        lastFired[action] = now
        return MidiInputResult.Fire(action)
    }

    companion object {
        const val REPEAT_GUARD_MS = 150L
    }
}

/** Comandos aprendidos e o último pedal USB conectado (recomendações C e D). */
interface MidiPreferences {
    var mapping: MidiMapping
    /** Nome do último pedal conectado; o app reconecta nele quando ele aparece. */
    var lastDeviceName: String?
    /** Pedal Bluetooth pareado (Etapa 4.15.3): endereço e nome; o app reconecta nele sozinho. */
    var bluetoothAddress: String?
    var bluetoothName: String?
}

class InMemoryMidiPreferences(
    override var mapping: MidiMapping = MidiMapping(),
    override var lastDeviceName: String? = null,
    override var bluetoothAddress: String? = null,
    override var bluetoothName: String? = null,
) : MidiPreferences

class SharedMidiPreferences(context: Context) : MidiPreferences {
    private val prefs = context.getSharedPreferences("midi", Context.MODE_PRIVATE)

    override var mapping: MidiMapping
        get() = MidiMapping.decode(prefs.getString(KEY_MAPPING, null))
        set(value) = prefs.edit().putString(KEY_MAPPING, value.encode()).apply()

    override var lastDeviceName: String?
        get() = prefs.getString(KEY_LAST_DEVICE, null)
        set(value) = prefs.edit().putString(KEY_LAST_DEVICE, value).apply()

    override var bluetoothAddress: String?
        get() = prefs.getString(KEY_BT_ADDRESS, null)
        set(value) = prefs.edit().putString(KEY_BT_ADDRESS, value).apply()

    override var bluetoothName: String?
        get() = prefs.getString(KEY_BT_NAME, null)
        set(value) = prefs.edit().putString(KEY_BT_NAME, value).apply()

    private companion object {
        const val KEY_MAPPING = "mapping"
        const val KEY_LAST_DEVICE = "last_device"
        const val KEY_BT_ADDRESS = "bluetooth_address"
        const val KEY_BT_NAME = "bluetooth_name"
    }
}
