package com.matheus.trakvion.metronome

import android.util.Log
import com.matheus.trakvion.desktop.DesktopPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Versão de PC das vozes da contagem: geradas uma vez pela voz do sistema (System.Speech no Windows,
 * `say` no Mac, offline) e guardadas como WAV em `metronome/voices/<idioma>/<n>.wav`, como no Android.
 */
class MetronomeVoiceStore(filesDir: File) {
    private val root = File(filesDir, "metronome/voices")
    private val mutex = Mutex()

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
        if (clips.isEmpty()) VoiceLoadResult.Failed else VoiceLoadResult.Ready(clips)
    }

    /** Gera os números [numbers] com a voz do sistema; nulo se deu certo, senão o motivo da falha. */
    private suspend fun synthesize(language: CountLanguage, dir: File, numbers: List<Int>): VoiceLoadResult? =
        withContext(Dispatchers.IO) {
            if (!dir.isDirectory && !dir.mkdirs()) return@withContext VoiceLoadResult.Failed
            if (DesktopPlatform.isMac) synthesizeMac(language, dir, numbers) else synthesizeWindows(language, dir, numbers)
        }

    /**
     * No Mac: o comando `say`, com a primeira voz instalada do idioma (`say -v '?'` lista "Nome  pt_BR  # ...").
     * WAV de 16 bits mono a 22 050 Hz, como no Windows.
     */
    private fun synthesizeMac(language: CountLanguage, dir: File, numbers: List<Int>): VoiceLoadResult? = try {
        val locale = language.tag.replace('-', '_')
        val list = ProcessBuilder("say", "-v", "?").redirectErrorStream(true).start()
        val voices = list.inputStream.bufferedReader().readLines()
        list.waitFor(20, TimeUnit.SECONDS)
        val voice = voices.map { it.substringBefore('#').trim() }
            .firstOrNull { it.endsWith(locale) }
            ?.removeSuffix(locale)?.trim()
        if (voice == null) {
            Log.e(TAG, "Sem voz ${language.tag} no Mac")
            VoiceLoadResult.LanguageUnavailable
        } else {
            val ok = numbers.all { n ->
                val process = ProcessBuilder(
                    "say", "-v", voice, "-r", "220", "--file-format=WAVE", "--data-format=LEI16@22050",
                    "-o", File(dir, "$n.wav").absolutePath, language.words[n - 1],
                ).redirectErrorStream(true).start()
                process.inputStream.bufferedReader().readText()
                process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
            }
            if (ok) null else VoiceLoadResult.Failed
        }
    } catch (e: Exception) {
        Log.e(TAG, "Falha ao gerar as vozes: $e")
        VoiceLoadResult.Failed
    }

    /** No Windows: a voz do sistema (System.Speech) por um script do PowerShell. */
    private fun synthesizeWindows(language: CountLanguage, dir: File, numbers: List<Int>): VoiceLoadResult? =
        run {
            val script = File.createTempFile("trakvion-voices", ".ps1")
            try {
                val lines = StringBuilder()
                lines.appendLine("Add-Type -AssemblyName System.Speech")
                lines.appendLine("\$s = New-Object System.Speech.Synthesis.SpeechSynthesizer")
                lines.appendLine("\$v = \$s.GetInstalledVoices() | Where-Object { \$_.Enabled -and \$_.VoiceInfo.Culture.Name -eq '${language.tag}' } | Select-Object -First 1")
                lines.appendLine("if (-not \$v) { exit 3 }")
                lines.appendLine("\$s.SelectVoice(\$v.VoiceInfo.Name)")
                lines.appendLine("\$s.Rate = 3")
                lines.appendLine("\$f = New-Object System.Speech.AudioFormat.SpeechAudioFormatInfo(22050, [System.Speech.AudioFormat.AudioBitsPerSample]::Sixteen, [System.Speech.AudioFormat.AudioChannel]::Mono)")
                for (n in numbers) {
                    val path = File(dir, "$n.wav").absolutePath.replace("'", "''")
                    val word = language.words[n - 1].replace("'", "''")
                    lines.appendLine("\$s.SetOutputToWaveFile('$path', \$f); \$s.Speak('$word')")
                }
                lines.appendLine("\$s.SetOutputToNull(); \$s.Dispose()")
                // Com BOM: o PowerShell 5 lê o arquivo como UTF-8 (palavras com acento, como "três").
                script.writeText("﻿" + lines.toString(), Charsets.UTF_8)
                val process = ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", script.absolutePath)
                    .redirectErrorStream(true).start()
                process.inputStream.bufferedReader().readText()
                if (!process.waitFor(60, TimeUnit.SECONDS)) {
                    process.destroy()
                    return@run VoiceLoadResult.Failed
                }
                when (process.exitValue()) {
                    0 -> null
                    3 -> VoiceLoadResult.LanguageUnavailable.also { Log.e(TAG, "Sem voz ${language.tag} no Windows") }
                    else -> VoiceLoadResult.Failed
                }
            } catch (e: Exception) {
                Log.e(TAG, "Falha ao gerar as vozes: $e")
                VoiceLoadResult.Failed
            } finally {
                script.delete()
            }
        }

    private companion object {
        const val TAG = "TrakvionMetronome"
    }
}
