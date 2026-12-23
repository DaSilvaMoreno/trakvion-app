package com.matheus.trakvion.ui.session

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.matheus.trakvion.R
import com.matheus.trakvion.analysis.AnalysisState
import com.matheus.trakvion.separation.SeparationState
import com.matheus.trakvion.session.SessionTrack

/** Ações da música no cabeçalho do editor: cada uma escolhe as faixas e as processa em fila. */
enum class SongTask { Separate, Analyze, Guide }

/** Uma faixa (ou um grupo de stems, na análise) que a ação pode processar. [trackId]: onde o resultado aparece. */
internal data class SongTaskCandidate(val trackId: String, val label: String, val preselected: Boolean)

/**
 * Faixas que cada ação pode processar:
 *  - separar: as faixas que não são stems de uma separação (marcada só quando é a única: numa multitrack, separar
 *    cada instrumento não faz sentido, então o usuário escolhe);
 *  - analisar estrutura: as faixas que não são stems, mais uma entrada por grupo de 4 stems (a análise usa os 4);
 *  - ler voz guia: todas (qualquer faixa pode ter anúncios falados).
 * [originalOf]: a faixa de origem de um stem da separação, ou nulo.
 */
internal fun songTaskCandidates(
    task: SongTask,
    tracks: List<SessionTrack>,
    originalOf: (String) -> String?,
    stemsLabel: (String) -> String,
): List<SongTaskCandidate> {
    val playable = tracks.filter { it.playable }
    fun title(t: SessionTrack) = t.title ?: t.displayName ?: t.id
    return when (task) {
        SongTask.Separate -> {
            val plain = playable.filter { originalOf(it.sourceUri) == null }
            plain.map { SongTaskCandidate(it.id, title(it), plain.size == 1) }
        }
        SongTask.Analyze -> {
            val seenGroups = mutableSetOf<String>()
            playable.mapNotNull { t ->
                val group = originalOf(t.sourceUri)
                when {
                    group == null -> SongTaskCandidate(t.id, title(t), true)
                    seenGroups.add(group) -> {
                        val names = playable.filter { originalOf(it.sourceUri) == group }.joinToString(", ") { title(it) }
                        SongTaskCandidate(t.id, stemsLabel(names), true)
                    }
                    else -> null
                }
            }
        }
        SongTask.Guide -> playable.map { SongTaskCandidate(it.id, title(it), true) }
    }
}

/** Botões das ações da música (só as disponíveis neste aparelho). */
@Composable
internal fun SongTaskButtons(tasks: Set<SongTask>, enabled: Boolean, onTask: (SongTask) -> Unit) {
    SongTask.entries.filter { it in tasks }.forEach { task ->
        OutlinedButton(onClick = { onTask(task) }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(stringResource(task.label))
        }
    }
}

private val SongTask.label: Int
    get() = when (this) {
        SongTask.Separate -> R.string.track_separate
        SongTask.Analyze -> R.string.track_analyze
        SongTask.Guide -> R.string.track_read_guide
    }

/** Escolha das faixas da ação: as marcadas entram na fila, uma de cada vez. */
@Composable
internal fun SongTaskDialog(
    task: SongTask,
    candidates: List<SongTaskCandidate>,
    onStart: (trackIds: List<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    val checked = remember(task, candidates) { mutableStateListOf(*candidates.map { it.preselected }.toTypedArray()) }
    val (title, body, action) = when (task) {
        SongTask.Separate -> Triple(R.string.song_separate_title, R.string.separate_dialog_body, R.string.action_separate)
        SongTask.Analyze -> Triple(R.string.song_analyze_title, R.string.analyze_dialog_body, R.string.action_analyze)
        SongTask.Guide -> Triple(R.string.song_guide_title, R.string.guide_dialog_body, R.string.action_read_guide)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
                Text(stringResource(body), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (candidates.isEmpty()) {
                    Text(stringResource(R.string.song_task_no_tracks), modifier = Modifier.padding(top = 12.dp))
                }
                candidates.forEachIndexed { i, c ->
                    Row(
                        Modifier.fillMaxWidth().clickable { checked[i] = !checked[i] }.padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = checked[i], onCheckedChange = { checked[i] = it })
                        Text(c.label, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onStart(candidates.filterIndexed { i, _ -> checked[i] }.map { it.trackId }) },
                enabled = checked.any { it },
            ) { Text(stringResource(action)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/**
 * Progresso das ações da música (abaixo do cabeçalho): quantas faixas estão na fila ou em andamento, prontas para
 * revisar ou com falha. O detalhe de cada uma continua na linha da própria faixa.
 */
@Composable
internal fun SongTasksProgress(
    tracks: List<SessionTrack>,
    separations: Map<String, SeparationState>,
    analyses: Map<String, AnalysisState>,
) {
    val ids = tracks.map { it.id }.toSet()
    val separating = separations.filterKeys { it in ids }.values
    val analyzing = analyses.filterKeys { it in ids }.values
    val lines = listOfNotNull(
        progressLine(
            R.string.song_progress_separation,
            separating.count { it is SeparationState.Running }, 0, separating.count { it is SeparationState.Failed },
        ),
        progressLine(
            R.string.song_progress_analysis,
            analyzing.count { it is AnalysisState.Running }, analyzing.count { it is AnalysisState.Ready },
            analyzing.count { it is AnalysisState.Failed },
        ),
    )
    if (lines.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        lines.forEach { Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary) }
    }
}

@Composable
private fun progressLine(title: Int, running: Int, ready: Int, failed: Int): String? {
    if (running + ready + failed == 0) return null
    val parts = listOfNotNull(
        stringResource(R.string.song_progress_running, running).takeIf { running > 0 },
        stringResource(R.string.song_progress_ready, ready).takeIf { ready > 0 },
        stringResource(R.string.song_progress_failed, failed).takeIf { failed > 0 },
    )
    return stringResource(title) + ": " + parts.joinToString(" · ")
}
