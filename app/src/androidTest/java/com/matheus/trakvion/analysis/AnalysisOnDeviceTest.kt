package com.matheus.trakvion.analysis

import android.net.Uri
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.matheus.trakvion.separation.Stem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * A análise de estrutura no aparelho, sem a separação: os 8 modelos do APK, o motor nativo e o pós-processamento,
 * sobre os 4 stems de uma música já separada no PC (desktop/analyzer/testar-android.ps1 copia os stems para
 * Android/data/<app>/files/analysis-test/<música>/). Escreve no log (TrakvionDeviceTest) o tempo e o pico de memória.
 *
 *   adb shell am instrument -w -e class com.matheus.trakvion.analysis.AnalysisOnDeviceTest \
 *       com.matheus.trakvion.debug.test/androidx.test.runner.AndroidJUnitRunner
 */
@RunWith(AndroidJUnit4::class)
class AnalysisOnDeviceTest {

    @Test
    fun welcomeToTheWar() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.getExternalFilesDir("analysis-test"), "welcome_to_the_war")
        val stems = Stem.entries.associateWith { File(dir, "${it.name.lowercase()}.wav") }
        assumeTrue("stems não copiados para $dir", stems.values.all { it.isFile })

        val analyzer = androidStructureAnalyzer(context)
        assertTrue("analisador indisponível neste aparelho", analyzer.available)
        val before = peakKb()
        val start = System.nanoTime()
        val result = runBlocking { analyzer.analyze(stems.mapValues { Uri.fromFile(it.value).toString() }) }
        val seconds = (System.nanoTime() - start) / 1e9
        val peak = peakKb()
        Log.i(TAG, "Resultado: $result".take(300))
        Log.i(TAG, "Tempo da análise (abrir os 8 modelos + rodar + pós-análise): %.1f s".format(seconds))
        Log.i(TAG, "Pico de memória do processo (VmHWM): antes ${before / 1024} MB, depois ${peak / 1024} MB")

        val done = result as StructureResult.Done
        val a = done.analysis
        Log.i(TAG, "BPM ${a.bpm}, ${a.beatsMs.size} batidas, ${a.downbeatsMs.size} tempos fortes, ${a.sections.size} seções, " +
            "motor ${if (done.gpu) "gpu" else "cpu"}")
        a.modelSegments.forEach { Log.i(TAG, "Modelo: ${it.label} %.2f-%.2f".format(it.start, it.end)) }
        // Referência: PyTorch original sobre os mesmos stems (tools/allin1-poc, results/summary.txt).
        assertEquals(143, a.bpm)
        assertEquals(349, a.beatsMs.size)
        assertEquals(88, a.downbeatsMs.size)
        assertEquals(
            listOf("start", "verse", "verse", "verse", "verse", "verse", "verse", "chorus"),
            a.modelSegments.map { it.label },
        )
    }

    /** Pico de memória residente do processo, em KB. */
    private fun peakKb(): Long = File("/proc/self/status").readLines()
        .first { it.startsWith("VmHWM:") }.filter(Char::isDigit).toLong()

    private companion object {
        const val TAG = "TrakvionDeviceTest"
    }
}
