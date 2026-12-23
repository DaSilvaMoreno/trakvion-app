package com.matheus.trakvion.desktop

import android.util.Log
import com.matheus.trakvion.analysis.NativeStructureAnalyzer
import com.matheus.trakvion.analysis.StructureEngine
import com.matheus.trakvion.analysis.StructureModelInfo
import com.matheus.trakvion.separation.ModelFile
import java.io.File

/**
 * Análise de estrutura no PC (Windows): o All-In-One (os 8 membros do ensemble, allin1_dobra0..7.onnx, em
 * `resources\analyzer`) no ONNX Runtime da separação (`resources\separator`), pela placa de vídeo (DirectML)
 * quando dá. Ver desktop/analyzer/LEIA-ME.md.
 */
fun desktopStructureAnalyzer() = NativeStructureAnalyzer(
    engine = { findEngine() },
    log = { Log.i(TAG, it) },
)

private class DesktopStructureEngine(runtime: File, models: List<File>) : StructureEngine {
    override val library: String = File(runtime, ortLibrary()).path
    override val useGpu = !DesktopPlatform.isMac
    override val info = StructureModelInfo.AllInOneHarmonix
    private val modelFiles = models.map { ModelFile(it.path) }
    override fun <T> useModels(block: (List<ModelFile>) -> T): T = block(modelFiles)
}

private fun findEngine(): StructureEngine? {
    val roots = buildList {
        System.getProperty("compose.application.resources.dir")?.let(::add)
        System.getProperty("java.library.path")?.split(File.pathSeparator)?.let(::addAll)
        add(if (DesktopPlatform.isMac) "native-libs-root/macos-x64" else "native-libs-root/windows-x64")
    }
    return roots.map(::File).firstNotNullOfOrNull { root ->
        val runtime = File(root, "separator")
        val models = MODELS.map { File(root, "analyzer/$it") }
        if (File(runtime, ortLibrary()).isFile && models.all { it.isFile }) DesktopStructureEngine(runtime, models) else null
    }?.also { Log.i(TAG, "Análise de estrutura com ${MODELS.size} arquivos de modelo") }
}

private const val TAG = "TrakvionAnalyzer"

/** Os 8 membros do ensemble "harmonix-all" (analyzer/tools/export_onnx.py ... 8). */
private val MODELS = List(8) { "allin1_dobra$it.onnx" }
