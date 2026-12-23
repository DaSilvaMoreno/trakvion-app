package com.matheus.trakvion.desktop

import android.util.Log
import com.matheus.trakvion.analysis.AnalysisEvaluation
import com.matheus.trakvion.analysis.AnalysisState
import com.matheus.trakvion.guide.GuideCueParser
import com.matheus.trakvion.guide.GuideCueTiming
import com.matheus.trakvion.guide.GuideResult
import com.matheus.trakvion.session.SectionKind
import com.matheus.trakvion.session.SectionSource
import com.matheus.trakvion.ui.session.formatClock
import com.matheus.trakvion.separation.SeparationState
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.abs

/**
 * Teste pela linha de comando (`Trakvion.exe --play musica.wav [--output nome]`): cria uma música com o arquivo,
 * toca e escreve no log o estado do transporte a cada segundo, por 10 s.
 */
object DesktopSelfTest {
    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    fun play(file: File) {
        val controller = DesktopApp.playback
        GlobalScope.launch(Dispatchers.Main) {
            output?.let { name ->
                Log.i(TAG, "saídas: ${DesktopApp.outputs.outputs.value.map { it.name }}")
                DesktopApp.outputs.outputs.value.firstOrNull { it.name == name }?.let(DesktopApp.outputRouting::choose)
            }
            Log.i(TAG, "Abrindo ${file.absolutePath}")
            controller.onNewSong(listOf(uriOf(file)))
            repeat(100) {
                if (controller.session.value.formatChoice != null) controller.answerFormatChoice(false)
                val ready = controller.setlist.value.current?.tracks?.isNotEmpty() == true && !controller.session.value.isImporting
                if (ready) return@repeat
                delay(100)
            }
            delay(500)
            controller.onPlay()
            repeat(10) { second ->
                delay(1_000)
                val status = controller.transport.status.value
                Log.i(TAG, "t=${second + 1}s estado=${status.state} posição=${status.positionFrames}/${status.totalFrames} @ ${status.sampleRate} Hz")
                if (second == 4) shot?.let(::captureWindow)
            }
        }
    }

    /**
     * `Trakvion.exe --separate musica.wav`: cria uma música com o arquivo, separa com IA pelo mesmo caminho do
     * botão do editor e escreve no log o progresso, o tempo e as faixas novas (com o mudo da original); depois fecha.
     * Usa os dados do app: rode com APPDATA apontando para uma pasta de teste.
     */
    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    fun separate(file: File) {
        val controller = DesktopApp.playback
        GlobalScope.launch(Dispatchers.Main) {
            Log.i(TAG, "Separador disponível: ${DesktopApp.separator.available}")
            controller.onNewSong(listOf(uriOf(file)))
            repeat(100) {
                if (controller.session.value.formatChoice != null) controller.answerFormatChoice(false)
                val ready = controller.setlist.value.current?.tracks?.isNotEmpty() == true && !controller.session.value.isImporting
                if (ready) return@repeat
                delay(100)
            }
            val song = controller.setlist.value.current ?: return@launch Unit.also { Log.e(TAG, "Música não criada") }
            val track = song.tracks.first()
            controller.editSong(song.id)
            val start = System.nanoTime()
            controller.separateTrack(track.id)
            var lastStep = -1
            while (true) {
                delay(250)
                val state = controller.separations.value[track.id]
                if (state is SeparationState.Running) {
                    val step = (state.progress * 10).toInt()
                    if (step != lastStep) {
                        lastStep = step
                        Log.i(TAG, "Separando: ${(state.progress * 100).toInt()}%")
                    }
                } else {
                    if (state != null) Log.e(TAG, "Falhou: $state")
                    break
                }
            }
            delay(1_000)  // Validação das faixas novas.
            Log.i(TAG, "Tempo: %.1f s".format((System.nanoTime() - start) / 1e9))
            controller.setlist.value.song(song.id)?.tracks?.forEach {
                Log.i(TAG, "Faixa: ${it.customName ?: it.displayName} | mudo=${it.mix.muted} | ${it.validation} | ${it.sourceUri}")
            }
            delay(500)
            kotlin.system.exitProcess(0)
        }
    }

    /**
     * `Trakvion.exe --analyze musica.wav`: cria uma música com o arquivo, analisa a estrutura pelo mesmo caminho do
     * botão (separação temporária + modelo), escreve no log os tempos de cada etapa, BPM, compasso e as seções
     * sugeridas, aplica tudo como na revisão e confere que as seções entraram; depois fecha. Use APPDATA de teste.
     */
    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    fun analyze(file: File) {
        val controller = DesktopApp.playback
        GlobalScope.launch(Dispatchers.Main) {
            Log.i(TAG, "Analisador disponível: ${controller.analyzerAvailable}")
            controller.onNewSong(listOf(uriOf(file)))
            repeat(100) {
                if (controller.session.value.formatChoice != null) controller.answerFormatChoice(false)
                val ready = controller.setlist.value.current?.tracks?.isNotEmpty() == true && !controller.session.value.isImporting
                if (ready) return@repeat
                delay(100)
            }
            val song = controller.setlist.value.current ?: return@launch Unit.also { Log.e(TAG, "Música não criada") }
            val track = song.tracks.first()
            controller.editSong(song.id)
            val start = System.nanoTime()
            var analyzingSince = 0L
            controller.analyzeTrack(track.id)
            var last: AnalysisState? = null
            while (true) {
                delay(250)
                val state = controller.analyses.value[track.id]
                if (state is AnalysisState.Running) {
                    if (state.step != (last as? AnalysisState.Running)?.step) {
                        if (state.step == AnalysisState.Step.Analyzing) analyzingSince = System.nanoTime()
                        Log.i(TAG, "Etapa: ${state.step} (%.1f s)".format((System.nanoTime() - start) / 1e9))
                    }
                    last = state
                    continue
                }
                val now = System.nanoTime()
                Log.i(TAG, "Total %.1f s; separação %.1f s; modelo + pós-análise %.1f s".format(
                    (now - start) / 1e9, ((if (analyzingSince > 0) analyzingSince else now) - start) / 1e9,
                    (if (analyzingSince > 0) now - analyzingSince else 0L) / 1e9))
                when (state) {
                    is AnalysisState.Ready -> {
                        val a = state.analysis
                        Log.i(TAG, "BPM ${a.bpm} (exato %.2f), compasso ${a.beatsPerBar}/4, ${a.beatsMs.size} batidas, ${a.downbeatsMs.size} tempos fortes"
                            .format(a.exactBpm ?: 0.0))
                        a.modelSegments.forEach { Log.i(TAG, "Modelo: ${it.label} %.2f-%.2f (%.2f)".format(it.start, it.end, it.probability)) }
                        a.sections.forEach {
                            Log.i(TAG, "Sugestão: ${it.kind}${it.number ?: ""} ${it.startMs}-${it.endMs} ms, confiança %.2f${if (it.heuristic) " (regra)" else ""}"
                                .format(it.confidence))
                        }
                        controller.applyAnalysis(track.id, a.sections, applyTempo = true)
                        val applied = controller.setlist.value.song(song.id)!!
                        Log.i(TAG, "Aplicado: ${applied.sections.size} seções (${applied.sections.map { it.shortLabel }}), " +
                            "BPM ${applied.details.bpm}, compasso ${applied.details.timeSignature}")
                    }
                    is AnalysisState.Failed -> Log.e(TAG, "Falhou: ${state.reason}")
                    else -> Log.e(TAG, "Sem resultado")
                }
                break
            }
            delay(500)
            kotlin.system.exitProcess(0)
        }
    }

    /**
     * `Trakvion.exe --evaluate <pasta>`: para cada música com pelo menos 2 marcações manuais, analisa a primeira faixa
     * que não é stem de separação (deve ser a música inteira) pelo mesmo caminho do botão, compara as sugestões, do
     * jeito que vieram, com as marcações ([AnalysisEvaluation]) e grava `relatorio.md` e `secoes.csv` na pasta. Não
     * aplica nada. Rode numa cópia dos dados (desktop/analyzer/avaliar-analise.ps1 faz a cópia).
     */
    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    fun evaluate(outDir: File) {
        val controller = DesktopApp.playback
        // Um erro no meio fecha o app (sem isso ele ficaria aberto, sem janela).
        val failed = CoroutineExceptionHandler { _, e ->
            Log.e(TAG, "Avaliação falhou", e)
            kotlin.system.exitProcess(1)
        }
        GlobalScope.launch(Dispatchers.Main + failed) {
            outDir.mkdirs()
            delay(1_000)  // Setlist carregada.
            val songs = controller.setlist.value.songs.filter { song ->
                song.sections.count { it.source == SectionSource.Manual } >= 2 && song.tracks.any { it.playable }
            }
            Log.i(TAG, "Avaliação: ${songs.size} músicas com marcação manual; analisador disponível: ${controller.analyzerAvailable}")
            val csv = StringBuilder("musica;secao_manual;inicio_manual;tipo_ia;inicio_ia_mais_perto;erro_inicio_s;tipo_certo\n")
            val rows = mutableListOf<String>()
            val confusion = mutableMapOf<Pair<SectionKind, SectionKind?>, Int>()
            var hits05 = 0
            var hits3 = 0
            var manualBoundaries = 0
            var suggestedBoundaries = 0
            var kindChecked = 0
            var kindRight = 0
            val startErrors = mutableListOf<Long>()
            for (song in songs) {
                val name: String = song.name ?: song.tracks.first().displayName ?: song.id
                // Stems de separação ficam numa pasta "stems" (a da cópia de dados ou a original).
                val track = song.tracks.firstOrNull {
                    it.playable && !DesktopApp.separator.owns(it.sourceUri) && "/Trakvion/stems/" !in it.sourceUri
                }
                if (track == null) {
                    rows += "| $name | sem faixa da música inteira | | | | |"
                    continue
                }
                controller.editSong(song.id)
                val start = System.nanoTime()
                controller.analyzeTrack(track.id)
                var state: AnalysisState?
                do {
                    delay(500)
                    state = controller.analyses.value[track.id]
                } while (state is AnalysisState.Running)
                controller.dismissAnalysis(track.id)
                val seconds = (System.nanoTime() - start) / 1e9
                if (state !is AnalysisState.Ready) {
                    Log.e(TAG, "Avaliação: $name falhou: $state")
                    rows += "| $name | falhou: ${(state as? AnalysisState.Failed)?.reason ?: "sem resultado"} | | | | |"
                    continue
                }
                val analysis = state.analysis
                val manual = song.sections.filter { it.source == SectionSource.Manual }
                val r = AnalysisEvaluation.evaluate(manual, analysis.sections, analysis.sections.maxOfOrNull { it.endMs } ?: 0L)
                hits05 += r.hits05
                hits3 += r.hits3
                manualBoundaries += r.manualBoundaries
                suggestedBoundaries += r.suggestedBoundaries
                r.sections.forEach { c ->
                    if (c.kindCorrect != null) {
                        kindChecked++
                        if (c.kindCorrect) kindRight++
                        confusion.merge(c.manual.kind to c.predictedKind, 1, Int::plus)
                    }
                    if (c.manual.startMs >= AnalysisEvaluation.IGNORE_START_MS) c.startErrorMs?.let { startErrors += abs(it) }
                    csv.append(
                        listOf(
                            name, c.manual.shortLabel, formatClock(c.manual.startMs), c.predictedKind?.name ?: "",
                            c.nearest?.let { formatClock(it.startMs) } ?: "",
                            c.startErrorMs?.let { decimal(it / 1000.0) } ?: "",
                            when (c.kindCorrect) {
                                true -> "sim"
                                false -> "não"
                                null -> "nome livre"
                            },
                        ).joinToString(";") { it.replace(";", ",") },
                    ).append('\n')
                }
                val bpm = "${song.details.bpm ?: "—"} / ${analysis.bpm ?: "?"}"
                rows += "| $name | ${r.manualCount} / ${r.suggestedCount} | ${pct(r.recall(r.hits05))} · ${pct(r.recall(r.hits3))} | " +
                    "${pct(r.kindAccuracyByTime)} | $bpm | ${Math.round(seconds)} s |"
                Log.i(TAG, "Avaliação: $name em %.0f s".format(seconds))
            }
            val report = StringBuilder("# Análise de estrutura x marcações manuais\n\n")
            report.append("Gerado em ${java.time.LocalDateTime.now().withNano(0)}. Sugestões comparadas como vieram da IA, ")
            report.append("antes de qualquer correção.\n\n## Resumo\n\n")
            report.append("- Suas fronteiras que a IA achou: ${pct(ratio(hits05, manualBoundaries))} a ±0,5 s, ")
            report.append("${pct(ratio(hits3, manualBoundaries))} a ±3 s (de $manualBoundaries)\n")
            report.append("- Fronteiras da IA que batem com as suas: ${pct(ratio(hits3, suggestedBoundaries))} a ±3 s (de $suggestedBoundaries)\n")
            report.append("- Tipo certo: $kindRight de $kindChecked seções (${pct(ratio(kindRight, kindChecked))}); nome livre não entra\n")
            if (startErrors.isNotEmpty()) {
                val sorted = startErrors.sorted()
                val median = decimal(sorted[sorted.size / 2] / 1000.0)
                val p90 = decimal(sorted[(sorted.size * 9 / 10).coerceAtMost(sorted.size - 1)] / 1000.0)
                report.append("- Distância até o início sugerido mais perto: mediana $median s; 90% ficam até $p90 s\n")
            }
            report.append("\n## Por música\n\n")
            report.append("| Música | Seções (suas / IA) | Fronteiras ±0,5 s · ±3 s | Tipo certo (tempo) | BPM (seu / IA) | Tempo |\n")
            report.append("| --- | --- | --- | --- | --- | --- |\n")
            rows.forEach { report.append(it).append('\n') }
            report.append("\n## Erros de tipo (sua marcação → o que a IA disse)\n\n| Sua | IA | Vezes |\n| --- | --- | --- |\n")
            confusion.filter { (k, _) -> k.first != k.second }.entries.sortedByDescending { it.value }.forEach { (k, n) ->
                report.append("| ${k.first.name} | ${k.second?.name ?: "nada"} | $n |\n")
            }
            report.append("\nCada seção: `secoes.csv` (abre no Excel; separador ponto e vírgula).\n")
            File(outDir, "relatorio.md").writeText(report.toString())
            File(outDir, "secoes.csv").writeText("\uFEFF" + csv)  // BOM: o Excel lê os acentos
            Log.i(TAG, "Avaliação pronta em ${outDir.absolutePath}")
            delay(500)
            kotlin.system.exitProcess(0)
        }
    }

    /**
     * Uma casa, com vírgula: o relatório e o CSV são lidos em português (Excel em pt-BR). Um Locale pt-BR não serve:
     * o Java que vai junto com o app não traz os dados de idioma.
     */
    private fun decimal(v: Double) = "%.1f".format(v).replace('.', ',')

    private fun ratio(a: Int, b: Int) = if (b == 0) null else a.toDouble() / b
    private fun pct(v: Double?) = v?.let { "%.0f%%".format(it * 100) } ?: "—"

    /**
     * `Trakvion.exe --guide-song <pasta da multitrack>`: o caminho do botão "Ler voz guia" no app. Cria uma música com
     * os arquivos de áudio da pasta, espera a medição de BPM do app, lê a faixa guia (nome com "guide"/"guia") pelo
     * controlador, escreve as sugestões, aplica todas como na revisão e confere as seções; depois fecha.
     * Usa os dados do app: rode com APPDATA apontando para uma pasta de teste.
     */
    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    fun guideSong(folder: File) {
        val controller = DesktopApp.playback
        val failed = CoroutineExceptionHandler { _, e ->
            Log.e(TAG, "Voz guia (música) falhou", e)
            kotlin.system.exitProcess(1)
        }
        GlobalScope.launch(Dispatchers.Main + failed) {
            Log.i(TAG, "Voz guia disponível: ${controller.guideAvailable}")
            val files = folder.listFiles { f -> f.extension.lowercase() in setOf("mp3", "wav") }.orEmpty().sortedBy { it.name }
            controller.onNewSong(files.map(::uriOf))
            repeat(300) {
                if (controller.session.value.formatChoice != null) controller.answerFormatChoice(false)
                val ready = controller.setlist.value.current?.tracks?.size == files.size && !controller.session.value.isImporting
                if (ready) return@repeat
                delay(100)
            }
            val song = controller.setlist.value.current ?: return@launch Unit.also { Log.e(TAG, "Música não criada") }
            controller.editSong(song.id)
            // A medição de BPM do app roda quando as formas de onda ficam prontas.
            repeat(120) {
                if (controller.setlist.value.song(song.id)?.details?.beatGrid != null) return@repeat
                delay(500)
            }
            val details = controller.setlist.value.song(song.id)!!.details
            Log.i(TAG, "Música: ${files.size} faixas; BPM ${details.bpm}; grade ${details.beatGrid?.let { "%.2f BPM, batida em %.0f ms".format(it.bpm, it.phaseMs) } ?: "nenhuma"}")
            val guide = song.tracks.firstOrNull { t -> listOf("guide", "guia").any { (t.displayName ?: "").lowercase().contains(it) } }
                ?: return@launch Unit.also { Log.e(TAG, "Sem faixa guia na pasta") }
            val start = System.nanoTime()
            controller.readGuide(guide.id)
            var state: AnalysisState?
            do {
                delay(250)
                state = controller.analyses.value[guide.id]
            } while (state is AnalysisState.Running)
            Log.i(TAG, "Voz guia lida em %.1f s".format((System.nanoTime() - start) / 1e9))
            when (state) {
                is AnalysisState.Ready -> {
                    state.analysis.sections.forEach {
                        Log.i(TAG, "Sugestão: ${it.kind}${it.number ?: ""}${it.customName?.let { n -> " ($n)" } ?: ""} " +
                            "${formatClock(it.startMs)}-${formatClock(it.endMs)}${if (it.heuristic) " (início estimado)" else ""} " +
                            "\"${it.modelLabel}\"")
                    }
                    controller.applyAnalysis(guide.id, state.analysis.sections, applyTempo = false)
                    val applied = controller.setlist.value.song(song.id)!!.sections
                    Log.i(TAG, "Aplicado: ${applied.size} seções (${applied.map { it.shortLabel }}), origens ${applied.map { it.source }.toSet()}")
                }
                is AnalysisState.Failed -> Log.e(TAG, "Falhou: ${state.reason}")
                else -> Log.e(TAG, "Sem resultado")
            }
            delay(500)
            kotlin.system.exitProcess(0)
        }
    }

    /**
     * `Trakvion.exe --read-guide guia.mp3 [--language pt|en|auto]`: lê a voz guia (whisper.cpp) e escreve no log as
     * palavras ouvidas, os anúncios de parte e as seções sugeridas (sem referência de tempo: início no fim da fala).
     * Não cria música nem muda dados; depois fecha.
     */
    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    fun readGuide(file: File, language: String) {
        val failed = CoroutineExceptionHandler { _, e ->
            Log.e(TAG, "Voz guia falhou", e)
            kotlin.system.exitProcess(1)
        }
        GlobalScope.launch(Dispatchers.Main + failed) {
            val reader = desktopGuideReader(language)
            Log.i(TAG, "Voz guia disponível: ${reader.available}; idioma: $language")
            val start = System.nanoTime()
            when (val result = reader.read(file.toURI().toString())) {
                is GuideResult.Failed -> Log.e(TAG, "Voz guia: ${result.reason}")
                is GuideResult.Done -> {
                    Log.i(TAG, "Voz guia: ${result.info}; total %.1f s; áudio ${formatClock(result.durationMs)}"
                        .format((System.nanoTime() - start) / 1e9))
                    result.words.forEach {
                        Log.i(TAG, "Palavra: ${formatClock(it.startMs)}-${formatClock(it.endMs)} %.2f \"${it.text}\"".format(it.probability))
                    }
                    val cues = GuideCueParser.parse(result.words)
                    cues.forEach {
                        Log.i(TAG, "Anúncio: ${it.kind}${it.number ?: ""}${it.customName?.let { n -> " ($n)" } ?: ""} " +
                            "${formatClock(it.startMs)}-${formatClock(it.endMs)} %.2f \"${it.text}\"".format(it.probability))
                    }
                    GuideCueTiming.suggestions(cues, result.durationMs, GuideCueTiming.Reference.None).forEach {
                        Log.i(TAG, "Sugestão: ${it.kind}${it.number ?: ""} ${formatClock(it.startMs)}-${formatClock(it.endMs)}")
                    }
                }
            }
            delay(500)
            kotlin.system.exitProcess(0)
        }
    }

    /** Arquivo PNG para a imagem da janela (opção `--shot`), tirada no meio do teste. */
    var shot: File? = null

    /** Saída escolhida antes de tocar, pelo nome (opção `--output "ASIO · ASIO4ALL v2"`). */
    var output: String? = null

    private fun captureWindow(target: File) {
        val window = java.awt.Window.getWindows().firstOrNull { it.isShowing } ?: return
        val image = java.awt.Robot().createScreenCapture(window.bounds)
        javax.imageio.ImageIO.write(image, "png", target)
        Log.i(TAG, "Imagem da janela: ${target.absolutePath}")
    }

    private const val TAG = "TrakvionSelfTest"
}
