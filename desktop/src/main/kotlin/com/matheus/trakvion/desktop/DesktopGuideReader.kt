package com.matheus.trakvion.desktop

import android.util.Log
import com.matheus.trakvion.guide.GuideAudioInput
import com.matheus.trakvion.guide.GuideEngine
import com.matheus.trakvion.guide.NativeGuideReader
import com.matheus.trakvion.separation.ModelFile
import java.io.File
import java.net.URI

/**
 * Leitura da voz guia no PC: whisper.cpp 1.9.5, o modelo base e o Silero VAD em `resources/guide`, pelo processador.
 * Windows: bibliotecas do whisper.cpp ao lado da ponte (desktop/guide/build-guide.ps1). Mac: o whisper.cpp ligado dentro
 * da ponte, uma .dylib só (desktop/guide/build-guide-mac.sh). Ver desktop/guide/LEIA-ME.md.
 */
fun desktopGuideReader(language: String = "auto") = NativeGuideReader(
    engine = { findGuideEngine() },
    language = language,
    log = { Log.i(TAG, it) },
)

private class DesktopGuideEngine(private val dir: File) : GuideEngine {
    override val libraryDir: String = dir.path
    private val model = ModelFile(File(dir, MODEL).path)
    private val vad = ModelFile(File(dir, VAD).path)

    override fun <T> useModels(block: (model: ModelFile, vad: ModelFile) -> T): T = block(model, vad)

    override fun loadBridge() = bridgeLoaded

    private val bridgeLoaded: Unit by lazy { System.load(File(dir, bridgeFile()).absolutePath) }

    override fun open(audioUri: String): GuideAudioInput? =
        runCatching { File(URI(audioUri)) }.getOrNull()?.takeIf { it.isFile }?.let { GuideAudioInput(it.path) }
}

private fun findGuideEngine(): GuideEngine? {
    val roots = buildList {
        System.getProperty("compose.application.resources.dir")?.let(::add)
        System.getProperty("java.library.path")?.split(File.pathSeparator)?.let(::addAll)
        add(if (DesktopPlatform.isMac) "native-libs-root/macos-x64" else "native-libs-root/windows-x64")
    }
    val required = if (DesktopPlatform.isMac) listOf(bridgeFile(), MODEL, VAD)
    else listOf(bridgeFile(), "libwhisper.dll", "ggml.dll", MODEL, VAD)
    return roots.map { File(it, "guide") }.firstOrNull { dir ->
        required.all { File(dir, it).isFile }
    }?.let(::DesktopGuideEngine)?.also { Log.i(TAG, "Voz guia em ${File(it.libraryDir).absolutePath}") }
}

private const val TAG = "TrakvionGuide"
private fun bridgeFile() = if (DesktopPlatform.isMac) "libtrakvion_guide.dylib" else "trakvion_guide.dll"
private const val MODEL = "ggml-base-q8_0.bin"
private const val VAD = "ggml-silero-v6.2.0.bin"
