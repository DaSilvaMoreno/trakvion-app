package com.matheus.trakvion.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

/**
 * Observa ACTION_AUDIO_BECOMING_NOISY (fone desconectado) e as saídas adicionadas/removidas
 * (AudioDeviceCallback). Registrado uma vez, durante toda a vida do processo.
 */
class AndroidOutputMonitor(context: Context) : OutputMonitor {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var listener: (OutputEvent) -> Unit = {}

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) listener(OutputEvent.BecomingNoisy)
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        // O sistema chama onAudioDevicesAdded logo no registro com as saídas já existentes: ignorado.
        private var initialReportSeen = false

        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (!initialReportSeen) {
                initialReportSeen = true
                return
            }
            if (addedDevices.any { it.isSink }) listener(OutputEvent.OutputAdded)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (removedDevices.any { it.isSink }) listener(OutputEvent.OutputRemoved)
        }
    }

    init {
        ContextCompat.registerReceiver(
            appContext,
            noisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
    }

    override fun setListener(listener: (OutputEvent) -> Unit) {
        this.listener = listener
    }
}
