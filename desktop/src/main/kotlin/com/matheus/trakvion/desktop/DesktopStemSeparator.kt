package com.matheus.trakvion.desktop

import android.util.Log
import com.matheus.trakvion.playback.AudioSourceOpener
import com.matheus.trakvion.separation.ModelFile
import com.matheus.trakvion.separation.NativeStemSeparator
import com.matheus.trakvion.separation.SeparatorEngine
import java.io.File

/**
 * Separação de faixas por IA no PC: o HT-Demucs (htdemucs.onnx) no ONNX Runtime. Windows: pela placa de vídeo
 * (DirectML) quando dá e pelo processador senão. Mac: pelo processador (libonnxruntime.dylib 1.23.2, macOS 13.4+;
 * desktop/separator/prepare-ai-mac.sh). O motor fica em `resources/separator` do app (ou em
 * native-libs-root/<plataforma>/separator no build); os stems, na pasta de dados do app.
 */
fun desktopStemSeparator(stemsDir: File, opener: AudioSourceOpener) = NativeStemSeparator(
    stemsDir, opener, ::uriOf,
    engine = { findEngineDir()?.let(::DesktopEngine) },
    log = { Log.i(TAG, it) },
)

private class DesktopEngine(dir: File) : SeparatorEngine {
    override val library: String = File(dir, ortLibrary()).path
    override val useGpu = !DesktopPlatform.isMac
    private val model = ModelFile(File(dir, MODEL).path)
    override fun <T> useModel(block: (ModelFile) -> T): T = block(model)
}

/** Pasta com o ONNX Runtime (e o DirectML no Windows) e o modelo: a do app instalado, ou a do build. */
private fun findEngineDir(): File? {
    val roots = buildList {
        System.getProperty("compose.application.resources.dir")?.let(::add)
        System.getProperty("java.library.path")?.split(File.pathSeparator)?.let(::addAll)
        add(if (DesktopPlatform.isMac) "native-libs-root/macos-x64" else "native-libs-root/windows-x64")
    }
    return roots.map { File(it, "separator") }
        .firstOrNull { File(it, ortLibrary()).isFile && File(it, MODEL).isFile }
        ?.also { Log.i(TAG, "Separador por IA em ${it.path}") }
}

private const val TAG = "TrakvionSeparator"
private const val MODEL = "htdemucs.onnx"

/** Nome do ONNX Runtime na pasta `separator` (a análise de estrutura usa o mesmo). */
internal fun ortLibrary() = if (DesktopPlatform.isMac) "libonnxruntime.dylib" else "onnxruntime.dll"
