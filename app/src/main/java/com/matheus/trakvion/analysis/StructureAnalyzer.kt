package com.matheus.trakvion.analysis

import com.matheus.trakvion.separation.ModelFile
import com.matheus.trakvion.separation.Stem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URI

/**
 * Análise de estrutura musical (BPM, batidas, tempos fortes e seções) a partir dos 4 stems da separação por IA.
 * Tudo no aparelho. O resultado é só sugestão: nada muda na música até a revisão ([StructureAnalysis]).
 */
interface StructureAnalyzer {
    /** O modelo e o motor estão neste aparelho. */
    val available: Boolean

    /** [stems]: URI de cada stem (WAV 44,1 kHz) da separação. */
    suspend fun analyze(stems: Map<Stem, String>): StructureResult
}

sealed interface StructureResult {
    data class Done(val analysis: StructureAnalysis, val gpu: Boolean) : StructureResult
    data class Failed(val reason: String) : StructureResult
}

object NoStructureAnalyzer : StructureAnalyzer {
    override val available = false
    override suspend fun analyze(stems: Map<Stem, String>) = StructureResult.Failed("indisponível")
}

/** Onde está o motor em cada plataforma (mesmo formato do separador: ONNX Runtime + modelo .onnx). */
interface StructureEngine {
    val library: String
    val useGpu: Boolean
    /** O modelo que está no aparelho e o que o pós-processamento precisa saber dele. */
    val info: StructureModelInfo

    /**
     * Os arquivos do modelo: um só, ou um por membro de um ensemble (a saída é a média dos membros). O All-In-One
     * vai em 8 arquivos: num grafo só, o ONNX Runtime levava ~9 min para abrir (ver desktop/analyzer/LEIA-ME.md).
     */
    fun <T> useModels(block: (List<ModelFile>) -> T): T
}

/**
 * Analisador comum (PC e, quando validado, Android): espectrograma e rede em C++ (cpp/analyzer), pós-processamento
 * em Kotlin ([StructurePostprocessor]). Qualquer modelo ONNX com a entrada "spec" [1, 4, T, bandas] e as saídas
 * "beat", "downbeat", "section", "function" ([StructureActivations]) serve.
 */
class NativeStructureAnalyzer(
    engine: () -> StructureEngine?,
    private val log: (String) -> Unit = {},
) : StructureAnalyzer {

    private val engine: StructureEngine? by lazy(engine)

    override val available: Boolean get() = engine != null

    override suspend fun analyze(stems: Map<Stem, String>): StructureResult = withContext(Dispatchers.IO) {
        val engine = engine ?: return@withContext StructureResult.Failed("motor de IA não instalado")
        // Ordem do All-In-One: baixo, bateria, outros, vocais.
        val paths = listOf(Stem.Bass, Stem.Drums, Stem.Other, Stem.Vocals).map { stem ->
            stems[stem]?.let(::fileOf)?.takeIf { it.isFile }?.path
                ?: return@withContext StructureResult.Failed("stem ${stem.name.lowercase()} não encontrado")
        }.toTypedArray()
        val info = arrayOfNulls<String>(1)
        val started = System.nanoTime()
        val packed = try {
            engine.useModels { models ->
                NativeStructureBridge.analyze(engine.library, models.map { it.path }.toTypedArray(),
                    models.map { it.fd }.toIntArray(), models.map { it.offset }.toLongArray(),
                    models.map { it.length }.toLongArray(), engine.useGpu, paths, info)
            }
        } catch (e: UnsatisfiedLinkError) {
            return@withContext StructureResult.Failed("motor de IA: ${e.message}")
        }
        if (packed == null) return@withContext StructureResult.Failed(info[0] ?: "erro").also { log("Análise falhou: ${it.reason}") }
        val activations = unpack(packed, engine.info.labels.size)
            ?: return@withContext StructureResult.Failed("saída do modelo com tamanho inesperado")
        val analysis = StructurePostprocessor.analyze(activations, engine.info)
        log("Análise (${info[0]}): ${activations.frames} quadros em %.1f s; BPM ${analysis.bpm}, ${analysis.sections.size} seções"
            .format((System.nanoTime() - started) / 1e9))
        StructureResult.Done(analysis, gpu = info[0] == "gpu")
    }

    private fun fileOf(uri: String): File? = runCatching { File(URI(uri)) }.getOrNull()

    companion object {
        /** [T, beat[T], downbeat[T], section[T], function[labels][T]] (analyzer_jni.cpp). */
        internal fun unpack(packed: FloatArray, labels: Int): StructureActivations? {
            val t = packed.firstOrNull()?.toInt() ?: return null
            if (t <= 0 || packed.size != 1 + (3 + labels) * t) return null
            fun row(i: Int) = packed.copyOfRange(1 + i * t, 1 + (i + 1) * t)
            return StructureActivations(row(0), row(1), row(2), Array(labels) { row(3 + it) })
        }
    }
}

/** app/src/main/cpp/analyzer/analyzer_jni.cpp. */
object NativeStructureBridge {
    init {
        System.loadLibrary("trakvion")
    }

    /**
     * Saídas da rede empacotadas (média dos membros do modelo, um item por membro em modelPaths/modelFds/
     * modelOffsets/modelLengths), ou nulo com o motivo em info[0] (senão "gpu"/"cpu" em info[0]).
     */
    @JvmStatic
    external fun analyze(
        library: String, modelPaths: Array<String>, modelFds: IntArray, modelOffsets: LongArray, modelLengths: LongArray,
        useGpu: Boolean, stemPaths: Array<String>, info: Array<String?>,
    ): FloatArray?
}
