package com.matheus.trakvion.separation

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.Process
import android.util.Log
import com.matheus.trakvion.playback.ContentAudioSourceOpener
import java.io.File
import java.io.IOException

/**
 * Separação de faixas por IA no Android: o mesmo HT-Demucs do PC, no ONNX Runtime pelo processador. Só em
 * aparelhos de 64 bits com 4 GB de memória ou mais (a separação usa cerca de 1,7 GB); nos outros o botão não
 * aparece. O modelo vem no APK (assets/separator/htdemucs.onnx, sem compressão) e é lido direto de lá; os stems
 * ficam na pasta do app (files/stems).
 */
fun androidStemSeparator(context: Context): StemSeparator {
    val app = context.applicationContext
    return NativeStemSeparator(
        stemsDir = File(app.filesDir, "stems"),
        opener = ContentAudioSourceOpener(app),
        uriOf = { Uri.fromFile(it).toString() },
        engine = { AndroidEngine(app).takeIf { it.supported() } },
        log = { Log.i(TAG, it) },
    )
}

private class AndroidEngine(private val context: Context) : SeparatorEngine {
    override val library = "libonnxruntime.so"
    override val useGpu = false

    override fun <T> useModel(block: (ModelFile) -> T): T =
        context.assets.openFd(MODEL_ASSET).use { asset ->
            block(ModelFile("asset:$MODEL_ASSET", asset.parcelFileDescriptor.fd, asset.startOffset, asset.length))
        }

    fun supported(): Boolean {
        val memory = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
        val hasModel = try {
            context.assets.openFd(MODEL_ASSET).use { true }
        } catch (_: IOException) {
            false  // Modelo fora do APK (build sem separator-model/), ou comprimido.
        }
        val supported = Process.is64Bit() && memory.totalMem >= MIN_MEMORY_BYTES && hasModel
        Log.i(TAG, "Separador por IA: ${if (supported) "disponível" else "indisponível"} " +
            "(64 bits=${Process.is64Bit()}, memória=${memory.totalMem / 1_000_000} MB, modelo=$hasModel)")
        return supported
    }
}

private const val TAG = "TrakvionSeparator"
private const val MODEL_ASSET = "separator/htdemucs.onnx"

/** "4 GB" dos aparelhos aparece como ~3,6 GB (o sistema reserva uma parte). */
private const val MIN_MEMORY_BYTES = 3_400_000_000L
