package com.matheus.trakvion.analysis

/**
 * Contrato do modelo de estrutura musical: qualquer modelo que entregue estas saídas pode substituir o atual
 * (hoje o All-In-One, ensemble "harmonix-all", em ONNX). O pós-processamento ([StructurePostprocessor]) só
 * depende deste contrato.
 *
 * Saídas por quadro de 1 / [StructureModelInfo.fps] s, em logits (antes da sigmoide/softmax):
 * - [beat], [downbeat], [section]: chance de batida, tempo forte e começo de seção;
 * - [function]: uma linha por rótulo de [StructureModelInfo.labels] (softmax entre as linhas).
 */
class StructureActivations(
    val beat: FloatArray,
    val downbeat: FloatArray,
    val section: FloatArray,
    val function: Array<FloatArray>,
) {
    val frames: Int get() = beat.size

    init {
        require(downbeat.size == frames && section.size == frames && function.all { it.size == frames })
    }
}

/** O que o pós-processamento precisa saber do modelo. */
data class StructureModelInfo(
    val fps: Int,
    /** Nome de cada linha de [StructureActivations.function], no vocabulário do modelo. */
    val labels: List<String>,
    /** Limiar de tempo forte usado antes do DBN (calibrado no treino do modelo). */
    val downbeatThreshold: Float,
    /** Quadros por batida no andamento máximo (filtro de máximos locais das fronteiras = 4 × isso + 1). */
    val minHopsPerBeat: Int,
) {
    companion object {
        /**
         * All-In-One (Kim & Oh, 2023) "harmonix-all": média dos limiares dos 8 modelos (0,24), 100 quadros/s,
         * 24 quadros por batida a 250 BPM. Rótulos do Harmonix Set.
         */
        val AllInOneHarmonix = StructureModelInfo(
            fps = 100,
            labels = listOf("start", "end", "intro", "outro", "break", "bridge", "inst", "solo", "verse", "chorus"),
            downbeatThreshold = 0.24f,
            minHopsPerBeat = 24,
        )
    }
}
