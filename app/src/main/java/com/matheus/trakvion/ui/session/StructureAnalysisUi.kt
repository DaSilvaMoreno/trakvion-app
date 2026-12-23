package com.matheus.trakvion.ui.session

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.matheus.trakvion.R
import com.matheus.trakvion.analysis.AnalysisReview
import com.matheus.trakvion.analysis.AnalysisState
import com.matheus.trakvion.analysis.SectionSuggestion
import com.matheus.trakvion.analysis.StructureAnalysis
import com.matheus.trakvion.session.Section
import com.matheus.trakvion.session.SectionKind
import com.matheus.trakvion.session.SectionSource
import com.matheus.trakvion.ui.performance.KindChooser
import com.matheus.trakvion.ui.performance.sectionColor
import com.matheus.trakvion.ui.performance.sectionDisplayName

/**
 * Análise de estrutura e leitura da voz guia no editor: estados por faixa e as ações. Nulo onde não há nenhum dos
 * dois; [start] nulo sem o analisador, [readGuide] nulo sem a leitura da voz guia.
 */
class AnalysisActions(
    val states: Map<String, AnalysisState>,
    val start: ((trackId: String) -> Unit)?,
    val apply: (trackId: String, chosen: List<SectionSuggestion>, applyTempo: Boolean) -> Unit,
    val dismiss: (trackId: String) -> Unit,
    val readGuide: ((trackId: String) -> Unit)? = null,
)

/** Linha de status da análise na faixa; toque em "pronta" abre a revisão, em "falhou" fecha o aviso. */
@Composable
internal fun AnalysisStatus(state: AnalysisState, onReview: () -> Unit, onDismiss: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        when (state) {
            is AnalysisState.Running -> {
                if (state.step == AnalysisState.Step.Separating && !state.waiting) {
                    CircularProgressIndicator(progress = { state.progress }, modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                } else {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                }
                val text = when {
                    state.waiting -> stringResource(R.string.status_analysis_waiting)
                    state.step == AnalysisState.Step.ReadingGuide -> stringResource(R.string.status_guide_running)
                    state.step == AnalysisState.Step.Separating ->
                        stringResource(R.string.status_analysis_separating, (state.progress * 100).toInt())
                    else -> stringResource(R.string.status_analysis_running)
                }
                StatusText(text, MaterialTheme.colorScheme.primary)
            }
            is AnalysisState.Ready -> Row(Modifier.clickable(onClick = onReview), verticalAlignment = Alignment.CenterVertically) {
                StatusIcon(Icons.Filled.CheckCircle, MaterialTheme.colorScheme.primary)
                val ready = if (state.source == SectionSource.Guide) R.string.status_guide_ready else R.string.status_analysis_ready
                StatusText(stringResource(ready), MaterialTheme.colorScheme.primary)
            }
            is AnalysisState.Failed -> Row(Modifier.clickable(onClick = onDismiss), verticalAlignment = Alignment.CenterVertically) {
                StatusIcon(Icons.Filled.Warning, MaterialTheme.colorScheme.error)
                StatusText(stringResource(R.string.status_analysis_failed, state.reason), MaterialTheme.colorScheme.error)
            }
        }
    }
}

/**
 * Revisão das sugestões antes de mudar a música: cada seção com tipo, início-fim e confiança, marcada para entrar
 * (as que batem com um marcador manual vêm desmarcadas e não entram de qualquer jeito); toque no nome corrige
 * tipo, nome, início e fim ([AnalysisReview]); BPM e compasso à parte.
 */
@Composable
internal fun AnalysisReviewDialog(
    analysis: StructureAnalysis,
    currentSections: List<Section>,
    /** Voz guia: título e dica próprios, o texto ouvido em cada seção e o início estimado no lugar de "regra". */
    source: SectionSource = SectionSource.Analysis,
    onApply: (chosen: List<SectionSuggestion>, applyTempo: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val guide = source == SectionSource.Guide
    var review by remember(analysis) { mutableStateOf(AnalysisReview.of(analysis, currentSections)) }
    val conflicts = review.conflicts(currentSections)
    val durationMs = remember(analysis) { analysis.sections.maxOfOrNull { it.endMs } ?: 0L }
    var editing by remember(analysis) { mutableStateOf<Int?>(null) }
    val tempoAvailable = analysis.bpm != null && analysis.exactBpm != null && analysis.beatsMs.isNotEmpty()
    val applyTempo = remember(analysis) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(stringResource(if (guide) R.string.analysis_review_title_guide else R.string.analysis_review_title))
        },
        text = {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
                Text(
                    stringResource(if (guide) R.string.analysis_review_hint_guide else R.string.analysis_review_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (tempoAvailable) {
                    CheckRow(applyTempo.value, { applyTempo.value = it }) {
                        Text(
                            stringResource(
                                R.string.analysis_review_tempo, analysis.bpm!!,
                                analysis.beatsPerBar?.let { "$it/4" } ?: "?", analysis.beatsMs.size,
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                review.items.forEachIndexed { i, s ->
                    val conflict = i in conflicts
                    CheckRow(review.selected[i] && !conflict, { if (!conflict) review = review.select(i, it) }) {
                        Spacer(Modifier.size(10.dp).background(sectionColor(s.kind), CircleShape))
                        Spacer(Modifier.width(8.dp))
                        // Toque no nome: corrigir (o resto da linha marca e desmarca).
                        Column(Modifier.fillMaxWidth().clickable { editing = i }.padding(vertical = 4.dp)) {
                            Text(
                                suggestionName(s),
                                style = MaterialTheme.typography.bodyMedium,
                                textDecoration = TextDecoration.Underline,
                            )
                            val details = listOfNotNull(
                                "${formatClock(s.startMs)}–${formatClock(s.endMs)}",
                                if (s.edited) {
                                    stringResource(R.string.analysis_review_edited)
                                } else {
                                    stringResource(R.string.analysis_review_confidence, Math.round(s.confidence * 100))
                                },
                                when {
                                    s.edited || !s.heuristic -> null
                                    guide -> stringResource(R.string.analysis_review_estimated)
                                    else -> stringResource(R.string.analysis_review_rule)
                                },
                                stringResource(R.string.analysis_review_heard, s.modelLabel.trim()).takeIf { guide && !s.edited },
                                stringResource(R.string.analysis_review_conflict).takeIf { conflict },
                            ).joinToString(" · ")
                            Text(
                                details,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (conflict) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                Text(
                    stringResource(R.string.analysis_review_count, review.chosen(currentSections).size, review.items.size),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onApply(review.chosen(currentSections), applyTempo.value) }) {
                Text(stringResource(R.string.action_apply_analysis))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_discard_analysis)) } },
    )
    editing?.let { index ->
        SuggestionEditDialog(
            review = review,
            index = index,
            durationMs = durationMs,
            onDone = { review = it; editing = null },
            onDismiss = { editing = null },
        )
    }
}

@Composable
private fun suggestionName(s: SectionSuggestion): String =
    sectionDisplayName(Section("", s.kind, s.startMs, s.number, s.customName))

/**
 * Correção de uma sugestão: tipo ou nome (os mesmos botões do marcador manual), início e fim. Trabalha numa cópia;
 * "Pronto" devolve a revisão corrigida, "Cancelar" descarta.
 */
@Composable
private fun SuggestionEditDialog(
    review: AnalysisReview,
    index: Int,
    durationMs: Long,
    onDone: (AnalysisReview) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember(review, index) { mutableStateOf(review) }
    val item = draft.items[index]
    var startText by remember(review, index) { mutableStateOf(formatClock(item.startMs)) }
    var endText by remember(review, index) { mutableStateOf(formatClock(item.endMs)) }
    val typedStart = AnalysisReview.parseClock(startText)
    val typedEnd = AnalysisReview.parseClock(endText)

    // O que foi digitado vale ao tocar em ± ou em "Pronto" (limitado pelas vizinhas). O texto exato do relógio
    // (décimos) não muda o tempo: só uma edição de verdade marca a seção como corrigida.
    fun withTyped(): AnalysisReview {
        var r = draft
        if (typedStart != null && startText != formatClock(item.startMs)) r = r.setStart(index, typedStart)
        if (typedEnd != null && endText != formatClock(item.endMs)) r = r.setEnd(index, typedEnd, durationMs)
        return r
    }

    fun show(r: AnalysisReview) {
        draft = r
        startText = formatClock(r.items[index].startMs)
        endText = formatClock(r.items[index].endMs)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.analysis_edit_title) + ": " + suggestionName(item)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                KindChooser(
                    selected = item.kind,
                    verseNumber = item.number ?: draft.nextVerseNumber(),
                    initialName = item.customName.orEmpty(),
                    onKind = { kind -> draft = draft.rename(index, kind) },
                    onCustom = { name -> draft = draft.rename(index, SectionKind.Custom, customName = name) },
                )
                TimeField(
                    label = stringResource(R.string.analysis_edit_start),
                    text = startText,
                    valid = typedStart != null,
                    onText = { startText = it },
                    onNudge = { delta -> withTyped().let { show(it.setStart(index, it.items[index].startMs + delta)) } },
                )
                TimeField(
                    label = stringResource(R.string.analysis_edit_end),
                    text = endText,
                    valid = typedEnd != null,
                    onText = { endText = it },
                    onNudge = { delta -> withTyped().let { show(it.setEnd(index, it.items[index].endMs + delta, durationMs)) } },
                )
                Text(
                    stringResource(R.string.analysis_edit_time_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onDone(withTyped()) }, enabled = typedStart != null && typedEnd != null) {
                Text(stringResource(R.string.action_done))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
private fun TimeField(label: String, text: String, valid: Boolean, onText: (String) -> Unit, onNudge: (Long) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = text,
            onValueChange = onText,
            label = { Text(label) },
            isError = !valid,
            supportingText = if (valid) null else { { Text(stringResource(R.string.analysis_edit_invalid)) } },
            singleLine = true,
            // Não o numérico: o de alguns celulares (ex.: Xiaomi) não tem ":".
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
            modifier = Modifier.weight(1f),
        )
        OutlinedButton(onClick = { onNudge(-NUDGE_MS) }, enabled = valid, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(stringResource(R.string.action_nudge_back))
        }
        OutlinedButton(onClick = { onNudge(NUDGE_MS) }, enabled = valid, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(stringResource(R.string.action_nudge_forward))
        }
    }
}

private const val NUDGE_MS = 500L

@Composable
private fun CheckRow(checked: Boolean, onChange: (Boolean) -> Unit, content: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Start,
    ) {
        Checkbox(checked = checked, onCheckedChange = onChange)
        content()
    }
}
