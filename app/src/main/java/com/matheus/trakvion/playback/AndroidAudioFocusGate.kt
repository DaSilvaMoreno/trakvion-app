package com.matheus.trakvion.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper

/**
 * Foco com AUDIOFOCUS_GAIN e os mesmos atributos do stream Oboe (mídia, música).
 * `setWillPauseWhenDucked(false)`: num pedido de redução de volume o próprio sistema abaixa o som
 * e o app continua tocando (Android 8+).
 */
class AndroidAudioFocusGate(context: Context) : AudioFocusGate {
    private val audioManager = context.applicationContext.getSystemService(AudioManager::class.java)
    private var listener: (FocusChange) -> Unit = {}

    private val request: AudioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
        )
        .setWillPauseWhenDucked(false)
        .setAcceptsDelayedFocusGain(false)
        .setOnAudioFocusChangeListener({ change ->
            when (change) {
                AudioManager.AUDIOFOCUS_GAIN -> listener(FocusChange.Gain)
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> listener(FocusChange.LossTransient)
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> listener(FocusChange.LossTransientCanDuck)
                AudioManager.AUDIOFOCUS_LOSS -> listener(FocusChange.Loss)
            }
        }, Handler(Looper.getMainLooper()))
        .build()

    override fun request(): Boolean =
        audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED

    override fun abandon() {
        audioManager.abandonAudioFocusRequest(request)
    }

    override fun setListener(listener: (FocusChange) -> Unit) {
        this.listener = listener
    }
}
