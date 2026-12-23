package com.matheus.trakvion.guide

import android.net.Uri
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.matheus.trakvion.session.SectionKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Leitura da voz guia no aparelho: a biblioteca (whisper.cpp dentro da libtrakvion_guide), os modelos do APK e o
 * Kotlin, sobre uma guia real copiada para Android/data/<app>/files/guide-test/Guide.mp3 (arquivo do usuário, só no
 * aparelho). Escreve no log (TrakvionDeviceTest) o tempo, o pico de memória e as partes achadas.
 *
 *   adb shell am instrument -w -e class com.matheus.trakvion.guide.GuideOnDeviceTest \
 *       com.matheus.trakvion.debug.test/androidx.test.runner.AndroidJUnitRunner
 */
@RunWith(AndroidJUnit4::class)
class GuideOnDeviceTest {

    @Test
    fun guiaReal() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.getExternalFilesDir("guide-test"), "Guide.mp3")
        assumeTrue("guia não copiada para $file", file.isFile)

        val reader = androidGuideReader(context)
        assertTrue("leitura da voz guia indisponível neste aparelho", reader.available)
        val before = peakKb()
        val start = System.nanoTime()
        val result = runBlocking { reader.read(Uri.fromFile(file).toString()) }
        val seconds = (System.nanoTime() - start) / 1e9
        Log.i(TAG, "Tempo da leitura (abrir modelos + ler MP3 + VAD + Whisper): %.1f s".format(seconds))
        Log.i(TAG, "Pico de memória do processo (VmHWM): antes ${before / 1024} MB, depois ${peakKb() / 1024} MB")
        val done = result as? GuideResult.Done ?: error("falhou: $result")
        Log.i(TAG, "Resultado: ${done.info}; ${done.words.size} palavras")
        done.words.forEach { Log.i(TAG, "Palavra: ${it.startMs}-${it.endMs} %.2f \"${it.text}\"".format(it.probability)) }
        val sections = GuideCueTiming.suggestions(GuideCueParser.parse(done.words), done.durationMs, GuideCueTiming.Reference.None)
        Log.i(TAG, "Partes (${sections.size}): " + sections.joinToString(" ") { "${it.kind}${it.number ?: ""}@${it.startMs / 1000}s" })
        // No PC a mesma guia deu 26 partes, com todos estes tipos (desktop/guide/LEIA-ME.md).
        assertTrue("só ${sections.size} partes", sections.size >= 20)
        val kinds = sections.map { it.kind }.toSet()
        listOf(SectionKind.Verse, SectionKind.PreChorus, SectionKind.Chorus, SectionKind.Bridge, SectionKind.Solo, SectionKind.Outro)
            .forEach { assertTrue("faltou $it", it in kinds) }
    }

    /** Pico de memória residente do processo, em KB. */
    private fun peakKb(): Long = File("/proc/self/status").readLines()
        .first { it.startsWith("VmHWM:") }.filter(Char::isDigit).toLong()

    private companion object {
        const val TAG = "TrakvionDeviceTest"
    }
}
