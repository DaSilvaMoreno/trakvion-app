package com.matheus.trakvion.metronome

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Vozes da contagem do metrônomo (Etapa 4.12): geradas uma vez pelo leitor de texto do aparelho
 * (offline) e guardadas como WAV em `files/metronome/voices/<idioma>/<n>.wav`. Depois, só lidas do
 * disco. Cada voz é preparada ([VoiceClipMath.prepare]) ao carregar: começa na palavra, sem
 * silêncio antes, para cair na batida.
 */
class MetronomeVoiceStore(private val context: Context) {
    private val root = File(context.filesDir, "metronome/voices")
    private val mutex = Mutex()

    /** Carrega (gerando o que faltar) as vozes de [language]. Fora da thread principal. */
    suspend fun load(language: CountLanguage): VoiceLoadResult = mutex.withLock {
        val dir = File(root, language.tag)
        val missing = (1..language.words.size).filter { !File(dir, "$it.wav").isFile }
        if (missing.isNotEmpty()) {
            synthesize(language, dir, missing)?.let { failure -> return@withLock failure }
        }
        val clips = withContext(Dispatchers.IO) {
            (1..language.words.size).mapNotNull { n ->
                val raw = File(dir, "$n.wav").takeIf { it.isFile }?.readBytes() ?: return@mapNotNull null
                VoiceClipMath.decodeWav(raw)?.let(VoiceClipMath::prepare)?.let { n to it }
            }.toMap()
        }
        Log.i(TAG, "Vozes ${language.tag}: ${clips.size} de ${language.words.size} " +
            clips.entries.joinToString(prefix = "(", postfix = ")") { "${it.key}=${it.value.durationMs} ms" })
        if (clips.isEmpty()) VoiceLoadResult.Failed else VoiceLoadResult.Ready(clips)
    }

    /** Gera os números [numbers] no disco; nulo se deu certo, senão o motivo da falha. */
    private suspend fun synthesize(language: CountLanguage, dir: File, numbers: List<Int>): VoiceLoadResult? {
        if (!dir.isDirectory && !dir.mkdirs()) return VoiceLoadResult.Failed
        val tts = createTts() ?: return VoiceLoadResult.Failed.also { Log.e(TAG, "Leitor de texto indisponível") }
        try {
            val locale = Locale.forLanguageTag(language.tag)
            val available = tts.isLanguageAvailable(locale)
            if (available < TextToSpeech.LANG_AVAILABLE) {
                Log.e(TAG, "Idioma ${language.tag} indisponível no leitor de texto ($available)")
                return VoiceLoadResult.LanguageUnavailable
            }
            tts.language = locale
            // Um pouco mais rápido: palavras curtas cabem entre os tempos.
            tts.setSpeechRate(1.4f)
            for (n in numbers) {
                val target = File(dir, "$n.wav")
                val partial = File(dir, "$n.wav.tmp")
                // O leitor às vezes recusa uma palavra isolada (o da Samsung recusa "dez" em pt-BR):
                // tenta de novo e, por fim, com o número em algarismos. Se ainda falhar, essa fica
                // sem voz (o motor toca o click no lugar) e as outras seguem.
                val texts = List(ATTEMPTS) { language.words[n - 1] } + n.toString()
                val ok = texts.any { speakToFile(tts, it, partial) } && partial.renameTo(target)
                if (!ok) {
                    partial.delete()
                    Log.e(TAG, "Falha ao gerar a voz ${language.tag} $n depois de ${ATTEMPTS + 1} tentativas")
                }
            }
            return null
        } finally {
            withContext(Dispatchers.Main) { tts.shutdown() }
        }
    }

    private suspend fun createTts(): TextToSpeech? = withContext(Dispatchers.Main) {
        withTimeoutOrNull(INIT_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                var engine: TextToSpeech? = null
                engine = TextToSpeech(context.applicationContext) { status ->
                    if (continuation.isActive) continuation.resume(if (status == TextToSpeech.SUCCESS) engine else null)
                }
            }
        }
    }

    private suspend fun speakToFile(tts: TextToSpeech, text: String, file: File): Boolean = withTimeoutOrNull(UTTERANCE_TIMEOUT_MS) {
        suspendCancellableCoroutine { continuation ->
            val id = "trakvion-${file.name}"
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) {
                    if (utteranceId == id && continuation.isActive) continuation.resume(file.isFile && file.length() > 44)
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId == id && continuation.isActive) continuation.resume(false)
                }
                override fun onError(utteranceId: String?, errorCode: Int) {
                    if (utteranceId == id && continuation.isActive) continuation.resume(false)
                }
            })
            if (tts.synthesizeToFile(text, Bundle(), file, id) != TextToSpeech.SUCCESS && continuation.isActive) {
                continuation.resume(false)
            }
        }
    } ?: false

    private companion object {
        const val TAG = "TrakvionMetronome"
        const val INIT_TIMEOUT_MS = 10_000L
        const val UTTERANCE_TIMEOUT_MS = 15_000L
        const val ATTEMPTS = 2
    }
}
