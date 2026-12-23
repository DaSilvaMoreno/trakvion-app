package com.matheus.trakvion.analysis

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.os.Process
import android.util.Log
import com.matheus.trakvion.separation.ModelFile
import java.io.IOException

/**
 * Análise de estrutura no Android: o mesmo All-In-One do PC (os 8 membros, allin1_dobra0..7.onnx), no ONNX
 * Runtime da separação, pelo processador. Os modelos vêm no APK (assets/analyzer, sem compressão) e são lidos
 * direto de lá. O botão só aparece onde a separação também roda (64 bits, 4 GB; ver androidStemSeparator):
 * a análise precisa dos 4 stems.
 */
fun androidStructureAnalyzer(context: Context): StructureAnalyzer {
    val app = context.applicationContext
    return NativeStructureAnalyzer(
        engine = { AndroidStructureEngine(app).takeIf { it.supported() } },
        log = { Log.i(TAG, it) },
    )
}

private class AndroidStructureEngine(private val context: Context) : StructureEngine {
    override val library = "libonnxruntime.so"
    override val useGpu = false
    override val info = StructureModelInfo.AllInOneHarmonix

    override fun <T> useModels(block: (List<ModelFile>) -> T): T {
        val opened = mutableListOf<AssetFileDescriptor>()
        try {
            MODEL_ASSETS.forEach { opened += context.assets.openFd(it) }
            return block(opened.mapIndexed { i, a -> ModelFile("asset:${MODEL_ASSETS[i]}", a.parcelFileDescriptor.fd, a.startOffset, a.length) })
        } finally {
            opened.forEach { it.close() }
        }
    }

    fun supported(): Boolean {
        val hasModels = MODEL_ASSETS.all { asset ->
            try {
                context.assets.openFd(asset).use { true }
            } catch (_: IOException) {
                false  // Modelo fora do APK (build sem analyzer-model/), ou comprimido.
            }
        }
        val supported = Process.is64Bit() && hasModels
        Log.i(TAG, "Análise de estrutura: ${if (supported) "disponível" else "indisponível"} " +
            "(64 bits=${Process.is64Bit()}, modelos=$hasModels)")
        return supported
    }
}

private const val TAG = "TrakvionAnalyzer"

/** Os 8 membros do ensemble "harmonix-all" (analyzer/tools/export_onnx.py ... 8). */
private val MODEL_ASSETS = List(8) { "analyzer/allin1_dobra$it.onnx" }
