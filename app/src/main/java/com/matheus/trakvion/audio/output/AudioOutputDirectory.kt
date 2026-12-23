package com.matheus.trakvion.audio.output

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Saídas de áudio do aparelho (Etapa 4.16): a lista atual e um aviso a cada saída plugada ou
 * desplugada (as que já existiam na abertura não avisam). Thread principal.
 */
class AudioOutputDirectory(context: Context) {
    private val audioManager = context.applicationContext.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    private val _outputs = MutableStateFlow(read())
    val outputs: StateFlow<List<AudioOutputInfo>> = _outputs.asStateFlow()

    private val _changes = MutableSharedFlow<AudioOutputChange>(extraBufferCapacity = 8)
    val changes: SharedFlow<AudioOutputChange> = _changes.asSharedFlow()

    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = refresh()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = refresh()
    }

    init {
        audioManager.registerAudioDeviceCallback(callback, main)
    }

    private fun refresh() {
        val before = _outputs.value
        val now = read()
        _outputs.value = now
        now.filter { output -> before.none { it.id == output.id } }.forEach { _changes.tryEmit(AudioOutputChange.Connected(it)) }
        before.filter { output -> now.none { it.id == output.id } }.forEach { _changes.tryEmit(AudioOutputChange.Disconnected(it)) }
    }

    private fun read(): List<AudioOutputInfo> =
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).mapNotNull { device ->
            val kind = AudioOutputMath.kindOf(device.type) ?: return@mapNotNull null
            AudioOutputInfo(
                id = device.id,
                name = device.productName?.toString()?.trim().orEmpty().ifEmpty { kind.name },
                kind = kind,
                channelCounts = device.channelCounts.toList().distinct().sorted(),
                sampleRates = device.sampleRates.toList().distinct().sorted(),
            )
        }.sortedBy { it.kind.ordinal }
}
