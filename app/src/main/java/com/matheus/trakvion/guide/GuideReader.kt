package com.matheus.trakvion.guide

import com.matheus.trakvion.separation.ModelFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Leitura da voz guia: reconhece a fala de uma faixa guia, no aparelho, e devolve as palavras com tempo. O que é
 * anúncio de parte decide o [GuideCueParser]; onde a parte começa, o [GuideCueTiming]. Módulo à parte da análise de
 * estrutura e da separação (desktop/guide/LEIA-ME.md).
 */
interface GuideReader {
    /** A biblioteca e os modelos estão neste aparelho. */
    val available: Boolean

    /** [audioUri]: a faixa guia (WAV ou MP3). */
    suspend fun read(audioUri: String): GuideResult
}

sealed interface GuideResult {
    /** [info]: idioma e tempos, para o log. */
    data class Done(val words: List<GuideWord>, val durationMs: Long, val info: String) : GuideResult
    data class Failed(val reason: String) : GuideResult
}

object NoGuideReader : GuideReader {
    override val available = false
    override suspend fun read(audioUri: String) = GuideResult.Failed("indisponível")
}

/** O arquivo de áudio para a ponte nativa: um caminho, ou um fd com o trecho (Android). */
class GuideAudioInput(val path: String, val fd: Int = -1, val offset: Long = 0, val length: Long = 0) : AutoCloseable {
    var onClose: () -> Unit = {}
    override fun close() = onClose()
}

/** Onde estão a ponte, o whisper.cpp e os modelos em cada plataforma. */
interface GuideEngine {
    /** Pasta com a biblioteca do whisper.cpp e os módulos do ggml (PC); vazia no Android (vai junto da ponte). */
    val libraryDir: String

    /** O modelo do Whisper e o do VAD: arquivos (PC) ou trechos de descritor dentro do APK (Android). */
    fun <T> useModels(block: (model: ModelFile, vad: ModelFile) -> T): T

    /** Carrega a ponte (trakvion_guide) uma vez. */
    fun loadBridge()

    /** O arquivo da faixa, ou nulo se não der para abrir. */
    fun open(audioUri: String): GuideAudioInput?
}

/**
 * Leitor comum (PC e, depois, Android): áudio e reconhecimento em C++ (cpp/guide, whisper.cpp 1.9.5 carregado na
 * hora), o resto em Kotlin.
 */
class NativeGuideReader(
    engine: () -> GuideEngine?,
    private val language: String = "auto",
    private val log: (String) -> Unit = {},
) : GuideReader {

    private val engine: GuideEngine? by lazy(engine)

    override val available: Boolean get() = engine != null

    override suspend fun read(audioUri: String): GuideResult = withContext(Dispatchers.IO) {
        val engine = engine ?: return@withContext GuideResult.Failed("leitura da voz guia não instalada")
        val started = System.nanoTime()
        val packed: FloatArray?
        val texts = arrayOfNulls<Array<String>>(1)
        val info = arrayOfNulls<String>(1)
        try {
            engine.loadBridge()
            val input = engine.open(audioUri) ?: return@withContext GuideResult.Failed("não deu para abrir o arquivo")
            packed = input.use { audio ->
                engine.useModels { model, vad ->
                    NativeGuideBridge.read(
                        engine.libraryDir, model.path, model.fd, model.offset, model.length,
                        vad.path, vad.fd, vad.offset, vad.length,
                        audio.path, audio.fd, audio.offset, audio.length, language, PROMPT, 0, texts, info,
                    )
                }
            }
        } catch (e: UnsatisfiedLinkError) {
            return@withContext GuideResult.Failed("leitura da voz guia: ${e.message}")
        }
        if (packed == null) return@withContext GuideResult.Failed(info[0] ?: "erro").also { log("Voz guia falhou: ${it.reason}") }
        val words = unpack(packed, texts[0]) ?: return@withContext GuideResult.Failed("resultado com tamanho inesperado")
        val seconds = (System.nanoTime() - started) / 1e9
        log("Voz guia (${info[0]}): ${words.size} palavras em %.1f s".format(seconds))
        GuideResult.Done(words, packed.last().toLong(), info[0].orEmpty())
    }

    companion object {
        /**
         * Vocabulário esperado, para orientar o reconhecimento (prompt inicial do Whisper): as partes em português e
         * em inglês, como as guias de multitracks anunciam.
         */
        const val PROMPT = "Intro. Verso 1. Verso 2. Pré-refrão. Refrão. Ponte. Solo. Instrumental. Interlúdio. " +
            "Final. Tag. Verse. Pre-chorus. Chorus. Bridge. Outro."

        /** [n, (início, fim, probabilidade) × n, duração] e os textos (guide_jni.cpp). */
        internal fun unpack(packed: FloatArray, texts: Array<String>?): List<GuideWord>? {
            val n = packed.firstOrNull()?.toInt() ?: return null
            if (n < 0 || packed.size != 2 + 3 * n || texts == null || texts.size != n) return null
            return List(n) { i ->
                GuideWord(texts[i], packed[1 + 3 * i].toLong(), packed[2 + 3 * i].toLong(), packed[3 + 3 * i])
            }
        }
    }
}

/** app/src/main/cpp/guide/guide_jni.cpp. A biblioteca é carregada pelo [GuideEngine.loadBridge]. */
object NativeGuideBridge {
    @JvmStatic
    external fun read(
        libraryDir: String, modelPath: String, modelFd: Int, modelOffset: Long, modelLength: Long,
        vadPath: String, vadFd: Int, vadOffset: Long, vadLength: Long,
        audioPath: String, audioFd: Int, audioOffset: Long, audioLength: Long,
        language: String, prompt: String, threads: Int, texts: Array<Array<String>?>, info: Array<String?>,
    ): FloatArray?
}
