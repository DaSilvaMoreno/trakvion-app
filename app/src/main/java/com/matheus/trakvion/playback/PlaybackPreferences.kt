package com.matheus.trakvion.playback

import android.content.Context
import com.matheus.trakvion.metronome.CountLanguage
import com.matheus.trakvion.metronome.MetronomeMode
import com.matheus.trakvion.metronome.MetronomeSettings
import com.matheus.trakvion.session.FaderCurve

/** Preferências de reprodução que valem para todas as músicas e sobrevivem ao fechar o app. */
interface PlaybackPreferences {
    var fadeDurationMs: Int

    /** Posição do fader Master (global, Etapa 3.10). */
    var masterFader: Float

    /** Duração do crossfade entre músicas (global, Etapa 4.4); 0 = desligado. */
    var crossfadeMs: Int

    /** Ajustes do metrônomo (Etapa 4.12): modo, som do click, idioma da contagem e volume. */
    var metronomeSettings: MetronomeSettings

    companion object {
        /** Durações oferecidas no botão de fade. */
        val FadeDurationsMs = listOf(2_000, 4_000, 8_000)
        const val DEFAULT_FADE_MS = 4_000

        /** Opções de crossfade (separadas das do fade de performance); 0 = desligado (padrão). */
        val CrossfadeDurationsMs = listOf(0, 3_000, 5_000, 8_000)
        const val CROSSFADE_OFF = 0
    }
}

/** Em memória: para testes e pré-visualizações. */
class InMemoryPlaybackPreferences(
    override var fadeDurationMs: Int = PlaybackPreferences.DEFAULT_FADE_MS,
    override var masterFader: Float = FaderCurve.UNITY,
    override var crossfadeMs: Int = PlaybackPreferences.CROSSFADE_OFF,
    override var metronomeSettings: MetronomeSettings = MetronomeSettings(),
) : PlaybackPreferences

/** SharedPreferences do próprio Android (sem dependência nova). */
class SharedPlaybackPreferences(context: Context) : PlaybackPreferences {
    private val prefs = context.getSharedPreferences("playback", Context.MODE_PRIVATE)

    override var fadeDurationMs: Int
        get() = prefs.getInt(KEY_FADE_MS, PlaybackPreferences.DEFAULT_FADE_MS)
            .takeIf { it in PlaybackPreferences.FadeDurationsMs } ?: PlaybackPreferences.DEFAULT_FADE_MS
        set(value) {
            prefs.edit().putInt(KEY_FADE_MS, value).apply()
        }

    override var masterFader: Float
        get() = prefs.getFloat(KEY_MASTER, FaderCurve.UNITY).coerceIn(0f, 1f)
        set(value) {
            prefs.edit().putFloat(KEY_MASTER, value.coerceIn(0f, 1f)).apply()
        }

    override var crossfadeMs: Int
        get() = prefs.getInt(KEY_CROSSFADE_MS, PlaybackPreferences.CROSSFADE_OFF)
            .takeIf { it in PlaybackPreferences.CrossfadeDurationsMs } ?: PlaybackPreferences.CROSSFADE_OFF
        set(value) {
            prefs.edit().putInt(KEY_CROSSFADE_MS, value).apply()
        }

    override var metronomeSettings: MetronomeSettings
        get() = MetronomeSettings(
            mode = if (prefs.getString(KEY_METRONOME_MODE, null) == "count") MetronomeMode.Count else MetronomeMode.Click,
            clickKit = prefs.getInt(KEY_METRONOME_KIT, 0).coerceIn(0, MetronomeSettings.ClickKitNames.lastIndex),
            language = CountLanguage.entries.firstOrNull { it.tag == prefs.getString(KEY_METRONOME_LANGUAGE, null) }
                ?: CountLanguage.Portuguese,
            volume = prefs.getFloat(KEY_METRONOME_GAIN, MetronomeSettings.DEFAULT_VOLUME).coerceIn(0f, MetronomeSettings.MAX_VOLUME),
            pan = prefs.getFloat(KEY_METRONOME_PAN, 0f).coerceIn(-1f, 1f),
        )
        set(value) {
            prefs.edit()
                .putString(KEY_METRONOME_MODE, if (value.mode == MetronomeMode.Count) "count" else "click")
                .putInt(KEY_METRONOME_KIT, value.clickKit)
                .putString(KEY_METRONOME_LANGUAGE, value.language.tag)
                .putFloat(KEY_METRONOME_GAIN, value.volume.coerceIn(0f, MetronomeSettings.MAX_VOLUME))
                .putFloat(KEY_METRONOME_PAN, value.pan.coerceIn(-1f, 1f))
                .apply()
        }

    private companion object {
        const val KEY_FADE_MS = "fade_duration_ms"
        const val KEY_MASTER = "master_fader"
        const val KEY_CROSSFADE_MS = "crossfade_ms"
        const val KEY_METRONOME_GAIN = "metronome_gain"
        const val KEY_METRONOME_PAN = "metronome_pan"
        const val KEY_METRONOME_KIT = "metronome_click_kit"
        const val KEY_METRONOME_MODE = "metronome_mode"
        const val KEY_METRONOME_LANGUAGE = "metronome_language"
    }
}
