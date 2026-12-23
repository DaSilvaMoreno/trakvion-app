package com.matheus.trakvion.separation

import com.matheus.trakvion.audio.AudioFormat
import com.matheus.trakvion.audio.wav.WavParseResult
import com.matheus.trakvion.audio.wav.WavParser
import com.matheus.trakvion.playback.AudioSourceOpener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URI

/**
 * O modelo .onnx para o motor nativo: um arquivo ([path]) ou, com [fd] >= 0, um trecho de arquivo (o asset sem
 * compressão dentro do APK). [path] também identifica o modelo, para o motor reaproveitar a sessão aberta.
 */
class ModelFile(val path: String, val fd: Int = -1, val offset: Long = 0, val length: Long = 0)

/** Onde está o motor de IA em cada plataforma. */
interface SeparatorEngine {
    /** Biblioteca do ONNX Runtime (caminho no PC; "libonnxruntime.so" no Android). */
    val library: String

    /** Tentar a placa de vídeo (DirectML, só no Windows). */
    val useGpu: Boolean

    /** Abre o modelo pelo tempo de [block]. */
    fun <T> useModel(block: (ModelFile) -> T): T
}

/**
 * Separador do PC e do Android: o HT-Demucs no ONNX Runtime, pelo código C++ comum (app/src/main/cpp/separator).
 * [engine] devolve nulo quando o motor não está neste aparelho; os stems ficam em [stemsDir].
 */
class NativeStemSeparator(
    private val stemsDir: File,
    private val opener: AudioSourceOpener,
    private val uriOf: (File) -> String,
    engine: () -> SeparatorEngine?,
    private val log: (String) -> Unit = {},
) : StemSeparator {

    private val engine: SeparatorEngine? by lazy(engine)

    override val available: Boolean get() = engine != null

    override suspend fun separate(trackId: String, sourceUri: String, format: AudioFormat, onProgress: (Float) -> Boolean): StemSeparation =
        withContext(Dispatchers.IO) {
            val engine = engine ?: return@withContext StemSeparation.Failed("motor de IA não instalado")
            if (format != AudioFormat.WAV && format != AudioFormat.MP3) {
                return@withContext StemSeparation.Failed("só WAV ou MP3")
            }
            val source = opener.open(sourceUri) ?: return@withContext StemSeparation.Failed("não deu para abrir o arquivo")
            stemsDir.mkdirs()
            val outputs = Stem.entries.map { File(stemsDir, "$trackId-${it.name.lowercase()}.wav") }
            val paths = outputs.map { it.path }.toTypedArray()
            val listener = SeparationProgress { onProgress(it.toFloat()) }
            val reply = try {
                engine.useModel { model ->
                    fun run(mp3: Boolean, dataOffset: Long, dataBytes: Long, encoding: Int, channels: Int, sampleRate: Int) =
                        NativeSeparatorBridge.separate(
                            engine.library, model.path, model.fd, model.offset, model.length, engine.useGpu,
                            source.nativeFd, mp3, source.sizeBytes, dataOffset, dataBytes, encoding, channels, sampleRate,
                            paths, listener,
                        )
                    if (format == AudioFormat.MP3) {
                        run(true, 0, 0, 0, 0, 0)
                    } else {
                        when (val wav = WavParser.parse(source.reader, source.sizeBytes)) {
                            is WavParseResult.Failure -> "WAV inválido"
                            is WavParseResult.Success -> with(wav.info) {
                                run(false, dataOffset, dataBytes, encoding.nativeCode, channels, sampleRate)
                            }
                        }
                    }
                }
            } catch (e: UnsatisfiedLinkError) {
                "motor de IA: ${e.message}"
            } finally {
                source.close()
            }
            log("Separação de $sourceUri: $reply")
            when {
                reply.startsWith("OK:") -> StemSeparation.Done(outputs.map(uriOf), gpu = reply == "OK:gpu")
                reply == "CANCELLED" -> StemSeparation.Cancelled.also { outputs.forEach(File::delete) }
                else -> StemSeparation.Failed(reply).also { outputs.forEach(File::delete) }
            }
        }

    override fun owns(uri: String): Boolean =
        fileOf(uri)?.parentFile?.let { runCatching { it.canonicalPath == stemsDir.canonicalPath }.getOrDefault(false) } == true

    override fun delete(uri: String) {
        if (owns(uri)) fileOf(uri)?.delete()
    }

    private fun fileOf(uri: String): File? = runCatching { File(URI(uri)) }.getOrNull()
}

fun interface SeparationProgress {
    /** De 0 a 1; falso cancela. */
    fun progress(fraction: Double): Boolean
}

/** app/src/main/cpp/separator/separator_jni.cpp. */
object NativeSeparatorBridge {
    init {
        System.loadLibrary("trakvion")
    }

    /** "OK:gpu", "OK:cpu", "CANCELLED" ou o erro. */
    @JvmStatic
    external fun separate(
        library: String, modelPath: String, modelFd: Int, modelOffset: Long, modelLength: Long, useGpu: Boolean,
        fd: Int, mp3: Boolean, fileSize: Long, dataOffset: Long, dataBytes: Long, encoding: Int, channels: Int,
        sampleRate: Int, outPaths: Array<String>, listener: SeparationProgress,
    ): String
}
