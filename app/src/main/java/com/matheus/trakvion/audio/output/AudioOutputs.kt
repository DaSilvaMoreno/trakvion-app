package com.matheus.trakvion.audio.output

import android.content.Context
import android.media.AudioDeviceInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Tipo de saída de áudio, do jeito que o músico reconhece (Etapa 4.16). */
enum class AudioOutputKind { Usb, Wired, Bluetooth, Speaker, Hdmi, Other, /** Driver ASIO (só na versão de PC). */ Asio }

/**
 * Uma saída de áudio do aparelho (Etapa 4.16). [channelCounts] e [sampleRates] são o que o Android
 * informa (lista vazia = ele não diz); quantas saídas ele realmente abre só o teste mostra.
 */
data class AudioOutputInfo(
    val id: Int,
    val name: String,
    val kind: AudioOutputKind,
    val channelCounts: List<Int>,
    val sampleRates: List<Int>,
) {
    /** Maior número de canais informado; nulo quando o Android não informa. */
    val maxChannels: Int? get() = channelCounts.maxOrNull()
}

/** Resultado do teste de saídas: quantos canais o Android abriu de fato, e em que taxa. */
sealed interface OutputProbe {
    data class Opened(val channels: Int, val sampleRate: Int) : OutputProbe
    data class Failed(val code: Int) : OutputProbe
}

/** O que aconteceu com as saídas (para o aviso na tela). */
sealed interface AudioOutputChange {
    data class Connected(val output: AudioOutputInfo) : AudioOutputChange
    data class Disconnected(val output: AudioOutputInfo) : AudioOutputChange
}

object AudioOutputMath {
    fun kindOf(type: Int): AudioOutputKind? = when (type) {
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY -> AudioOutputKind.Usb
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_LINE_ANALOG,
        AudioDeviceInfo.TYPE_LINE_DIGITAL, AudioDeviceInfo.TYPE_AUX_LINE -> AudioOutputKind.Wired
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> AudioOutputKind.Bluetooth
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> AudioOutputKind.Speaker
        AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC -> AudioOutputKind.Hdmi
        // Fone do ouvido de ligação, telefonia, saídas internas do sistema: não servem para tocar.
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, AudioDeviceInfo.TYPE_TELEPHONY, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX, AudioDeviceInfo.TYPE_FM, AudioDeviceInfo.TYPE_IP, AudioDeviceInfo.TYPE_BUS -> null
        else -> AudioOutputKind.Other
    }

    /** Pares estéreo de [channels] saídas: 4 → ["1-2", "3-4"]; ímpar sobra a última sozinha. */
    fun stereoPairs(channels: Int): List<String> = (0 until channels / 2).map { "${2 * it + 1}-${2 * it + 2}" }

    /** Quantos canais tentar no teste: do maior informado para baixo, até 2. */
    fun probeOrder(output: AudioOutputInfo): List<Int> {
        // O maior informado (limitado a 8); sem informação, USB começa em 8 e o resto em 2.
        val start = output.maxChannels?.coerceIn(2, MAX_PROBE_CHANNELS)
            ?: if (output.kind == AudioOutputKind.Usb) MAX_PROBE_CHANNELS else 2
        return (listOf(start) + listOf(8, 6, 4, 2).filter { it < start }).distinct()
    }

    const val MAX_PROBE_CHANNELS = 8

    /** Id da saída escolhida pelo nome entre as conectadas; 0 (automático) se não está conectada. */
    fun resolve(outputs: List<AudioOutputInfo>, chosenName: String?): Int =
        chosenName?.let { name -> outputs.firstOrNull { it.name == name }?.id } ?: 0
}

/** Saída escolhida (Etapa 4.16.2), pelo nome: o id muda a cada vez que a placa é plugada. */
interface OutputPreferences {
    /** Nome da saída escolhida; nulo = automático. */
    var chosenOutputName: String?
    /** Saídas (por nome) com o modo dividido ligado (Etapa 4.16.3). */
    var splitOutputs: Set<String>
}

class InMemoryOutputPreferences(
    override var chosenOutputName: String? = null,
    override var splitOutputs: Set<String> = emptySet(),
) : OutputPreferences

class SharedOutputPreferences(context: Context) : OutputPreferences {
    private val prefs = context.getSharedPreferences("outputs", Context.MODE_PRIVATE)

    override var chosenOutputName: String?
        get() = prefs.getString(KEY_CHOSEN, null)
        set(value) = prefs.edit().putString(KEY_CHOSEN, value).apply()

    override var splitOutputs: Set<String>
        get() = prefs.getStringSet(KEY_SPLIT, emptySet()).orEmpty().toSet()
        set(value) = prefs.edit().putStringSet(KEY_SPLIT, value).apply()

    private companion object {
        const val KEY_CHOSEN = "chosen_output"
        const val KEY_SPLIT = "split_outputs"
    }
}

/**
 * Lembra a placa (Etapa 4.16.2): a saída escolhida fica salva pelo nome. Enquanto ela está
 * conectada, o som vai para ela; desplugada, volta ao automático (fone ou tablet), sem esquecer a
 * escolha; plugada de novo, o som volta para ela sozinho. [apply] recebe o id (0 = automático) só
 * quando muda.
 */
class OutputRouting(
    private val outputs: StateFlow<List<AudioOutputInfo>>,
    private val preferences: OutputPreferences,
    scope: kotlinx.coroutines.CoroutineScope,
    /** Modo dividido (Etapa 4.16.3): liga só com a saída escolhida conectada e marcada. */
    private val applySplit: (on: Boolean) -> Unit = {},
    private val apply: (deviceId: Int) -> Unit,
) {
    private val _chosen = MutableStateFlow(preferences.chosenOutputName)
    /** Nome da saída escolhida (nulo = automático), conectada ou não. */
    val chosen: StateFlow<String?> = _chosen.asStateFlow()
    private var applied: Int? = null
    private val _split = MutableStateFlow(preferences.splitOutputs)
    /** Saídas com o modo dividido ligado (a chave do menu mostra a da escolhida). */
    val splitOutputs: StateFlow<Set<String>> = _split.asStateFlow()
    private var appliedSplit: Boolean? = null

    /** Liga ou desliga o modo dividido na saída escolhida (sem escolhida, não faz nada). */
    fun setSplit(on: Boolean) {
        val name = _chosen.value ?: return
        val updated = if (on) _split.value + name else _split.value - name
        preferences.splitOutputs = updated
        _split.value = updated
        update()
    }

    init {
        scope.launch { outputs.collect { update() } }
    }

    fun choose(output: AudioOutputInfo?) {
        preferences.chosenOutputName = output?.name
        _chosen.value = output?.name
        update()
    }

    private fun update() {
        val id = AudioOutputMath.resolve(outputs.value, _chosen.value)
        if (id != applied) {
            applied = id
            apply(id)
        }
        // Dividido só na saída escolhida e conectada (no fone ou no tablet, estéreo de sempre).
        val split = id != 0 && _chosen.value in _split.value
        if (split != appliedSplit) {
            appliedSplit = split
            applySplit(split)
        }
    }
}
