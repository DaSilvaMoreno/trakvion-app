package com.matheus.trakvion.guide

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.os.Build
import android.util.Log
import com.matheus.trakvion.playback.ContentAudioSourceOpener
import com.matheus.trakvion.separation.ModelFile
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/**
 * Leitura da voz guia no Android: o mesmo whisper.cpp 1.9.5 do PC, ligado dentro da libtrakvion_guide.so (carregada
 * só quando a leitura é usada), pelo processador. Os modelos vêm no APK (assets/guide, sem compressão) e são lidos
 * direto de lá; a faixa, pelo descritor do arquivo. Não depende da separação: roda também em aparelhos onde ela não
 * aparece (o pico medido está em desktop/guide/LEIA-ME.md).
 */
fun androidGuideReader(context: Context): GuideReader {
    val app = context.applicationContext
    return NativeGuideReader(
        engine = { AndroidGuideEngine(app).takeIf { it.supported() } },
        log = { Log.i(TAG, it) },
    )
}

private class AndroidGuideEngine(private val context: Context) : GuideEngine {
    override val libraryDir = ""

    override fun loadBridge() = bridgeLoaded

    private val bridgeLoaded: Unit by lazy { System.loadLibrary("trakvion_guide") }

    override fun <T> useModels(block: (model: ModelFile, vad: ModelFile) -> T): T =
        context.assets.openFd(MODEL_ASSET).use { model ->
            context.assets.openFd(VAD_ASSET).use { vad -> block(model.toModelFile(MODEL_ASSET), vad.toModelFile(VAD_ASSET)) }
        }

    override fun open(audioUri: String): GuideAudioInput? {
        val source = ContentAudioSourceOpener(context).open(audioUri) ?: return null
        return GuideAudioInput("", source.nativeFd, 0, source.sizeBytes).apply { onClose = source::close }
    }

    fun supported(): Boolean {
        val hasModels = listOf(MODEL_ASSET, VAD_ASSET).all { asset ->
            try {
                context.assets.openFd(asset).use { true }
            } catch (_: IOException) {
                false  // Modelo fora do APK (build sem guide-model/), ou comprimido.
            }
        }
        // As .so ficam dentro do APK (não são extraídas para nativeLibraryDir): procura lá, sem carregar a biblioteca.
        val hasLibrary = File(context.applicationInfo.nativeLibraryDir ?: "", LIBRARY).exists() || runCatching {
            ZipFile(context.applicationInfo.sourceDir).use { apk ->
                Build.SUPPORTED_ABIS.any { abi -> apk.getEntry("lib/$abi/$LIBRARY") != null }
            }
        }.getOrDefault(false)
        val supported = hasModels && hasLibrary
        Log.i(TAG, "Voz guia: ${if (supported) "disponível" else "indisponível"} (modelos=$hasModels, biblioteca=$hasLibrary)")
        return supported
    }
}

private fun AssetFileDescriptor.toModelFile(asset: String) =
    ModelFile("asset:$asset", parcelFileDescriptor.fd, startOffset, length)

private const val TAG = "TrakvionGuide"
private const val LIBRARY = "libtrakvion_guide.so"
private const val MODEL_ASSET = "guide/ggml-base-q8_0.bin"
private const val VAD_ASSET = "guide/ggml-silero-v6.2.0.bin"
