package com.matheus.trakvion.ui.performance

import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.matheus.trakvion.R
import com.matheus.trakvion.session.Section
import com.matheus.trakvion.session.SectionKind
import com.matheus.trakvion.ui.session.formatClock

/** Ações de seção da música atual, repassadas da tela ao controlador. */
class SectionActions(
    /** Posição que se ouve agora, ou nula se a música atual não está carregada. */
    val capturePosition: () -> Long?,
    val add: (startMs: Long, kind: SectionKind, number: Int?, customName: String?) -> Unit,
    val update: (sectionId: String, kind: SectionKind, number: Int?, customName: String?) -> Unit,
    val moveHere: (sectionId: String) -> Unit,
    val nudge: (sectionId: String, deltaMs: Long) -> Unit,
    val remove: (sectionId: String) -> Unit,
    val jump: (sectionId: String) -> Unit,
) {
    companion object {
        val None = SectionActions({ null }, { _, _, _, _ -> }, { _, _, _, _ -> }, {}, { _, _ -> }, {}, {})
    }
}

/** Tipos oferecidos nos botões, na ordem mais comum de uma música. */
private val QuickKinds = listOf(
    SectionKind.Intro, SectionKind.Verse, SectionKind.PreChorus, SectionKind.Chorus,
    SectionKind.Bridge, SectionKind.Instrumental, SectionKind.Interlude, SectionKind.Solo, SectionKind.Break,
    SectionKind.Outro,
)

/**
 * Escolha rápida do tipo da seção. A posição já foi capturada no toque em "+ Seção"; a música
 * continua tocando enquanto o músico escolhe.
 */
@Composable
fun SectionPickerDialog(
    positionMs: Long,
    nextVerseNumber: Int,
    onPick: (kind: SectionKind, number: Int?, customName: String?) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.section_add_title, formatClock(positionMs))) },
        text = {
            // Rola em telas baixas (celular deitado, Etapa 4.18).
            Column(Modifier.verticalScroll(rememberScrollState())) {
                KindChooser(
                    selected = null,
                    verseNumber = nextVerseNumber,
                    initialName = "",
                    onKind = { kind -> onPick(kind, if (kind == SectionKind.Verse) nextVerseNumber else null, null) },
                    onCustom = { name -> onPick(SectionKind.Custom, null, name) },
                )
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

/** Edição de uma seção: tipo ou nome, mover para a posição atual, ajuste fino e apagar. */
@Composable
fun SectionEditDialog(
    section: Section,
    canMoveHere: Boolean,
    onChange: (kind: SectionKind, number: Int?, customName: String?) -> Unit,
    onMoveHere: () -> Unit,
    onNudge: (deltaMs: Long) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            // Em milissegundos: o ajuste fino (±10 ms) precisa aparecer (Etapa 4.6, pontos de loop).
            Text(stringResource(R.string.section_edit_title, sectionDisplayName(section), formatPreciseTime(section.startMs)))
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                KindChooser(
                    selected = section.kind,
                    verseNumber = section.number ?: 1,
                    initialName = section.customName.orEmpty(),
                    onKind = { kind -> onChange(kind, if (kind == SectionKind.Verse) section.number else null, null) },
                    onCustom = { name -> onChange(SectionKind.Custom, null, name) },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = { onNudge(-NUDGE_MS) }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.action_nudge_back))
                    }
                    OutlinedButton(onClick = { onNudge(NUDGE_MS) }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.action_nudge_forward))
                    }
                    OutlinedButton(onClick = onMoveHere, enabled = canMoveHere, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.action_section_move_here))
                    }
                }
                // Ajuste fino, para o ponto de loop cair no tempo certo.
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = { onNudge(-FINE_NUDGE_MS) }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.action_nudge_fine_back))
                    }
                    OutlinedButton(onClick = { onNudge(FINE_NUDGE_MS) }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.action_nudge_fine_forward))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_done)) }
        },
        dismissButton = {
            TextButton(onClick = onDelete) {
                Text(stringResource(R.string.action_delete_section), color = MaterialTheme.colorScheme.error)
            }
        },
    )
}

private const val NUDGE_MS = 500L
private const val FINE_NUDGE_MS = 10L

/** "1:23,456": minutos, segundos e milissegundos. */
internal fun formatPreciseTime(ms: Long): String {
    val clamped = ms.coerceAtLeast(0)
    val totalSeconds = clamped / 1000
    return "%d:%02d,%03d".format(totalSeconds / 60, totalSeconds % 60, clamped % 1000)
}

/** Botões dos tipos e o nome livre (também na revisão da análise). */
@Composable
internal fun KindChooser(
    selected: SectionKind?,
    verseNumber: Int,
    initialName: String,
    onKind: (SectionKind) -> Unit,
    onCustom: (String) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(initialName) }
    val validName = Section.validCustomName(name)
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            QuickKinds.forEach { kind ->
                val label = when (kind) {
                    SectionKind.Verse -> stringResource(R.string.section_verse_number, verseNumber)
                    else -> sectionDisplayName(Section("", kind, 0))
                }
                FilledTonalButton(
                    onClick = { onKind(kind) },
                    modifier = Modifier.heightIn(min = 56.dp),
                    colors = if (kind == selected) {
                        ButtonDefaults.filledTonalButtonColors(containerColor = sectionColor(kind))
                    } else {
                        ButtonDefaults.filledTonalButtonColors()
                    },
                ) {
                    Text(label)
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.section_custom_label)) },
                placeholder = { Text(stringResource(R.string.section_custom_placeholder)) },
                isError = name.isNotBlank() && validName == null,
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            FilledTonalButton(
                onClick = { validName?.let(onCustom) },
                enabled = validName != null,
                modifier = Modifier.heightIn(min = 56.dp),
            ) {
                Text(stringResource(R.string.action_use_name))
            }
        }
    }
}
