package com.matheus.trakvion.ui.performance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.matheus.trakvion.R
import com.matheus.trakvion.midi.MidiAction
import com.matheus.trakvion.midi.MidiState
import com.matheus.trakvion.midi.MidiTrigger

/**
 * Menu MIDI (Etapa 4.15.2): o pedal conectado, o último botão pisado e, para cada ação, o botão
 * aprendido com "Aprender" e "Limpar". Aprender: tocar e pisar no botão do pedal.
 */
@Composable
fun MidiDialog(
    state: MidiState,
    onLearn: (MidiAction) -> Unit,
    onCancelLearning: () -> Unit,
    onClear: (MidiAction) -> Unit,
    onDismiss: () -> Unit,
    /** Pedal Bluetooth (Etapa 4.15.3): abrir o pareamento (todos os aparelhos ou só MIDI) e esquecer. */
    onPairBluetooth: (showAll: Boolean) -> Unit = {},
    onForgetBluetooth: () -> Unit = {},
) {
    AlertDialog(
        onDismissRequest = {
            onCancelLearning()
            onDismiss()
        },
        title = { Text(stringResource(R.string.midi_title)) },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val muted = MaterialTheme.colorScheme.onSurfaceVariant
                Text(
                    text = when {
                        !state.available -> stringResource(R.string.midi_unavailable)
                        state.connectedName != null -> stringResource(R.string.midi_connected, state.connectedName)
                        else -> stringResource(R.string.midi_no_device)
                    },
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (state.connectedName != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    stringResource(R.string.midi_last_signal, state.lastPress?.let { triggerLabel(it) } ?: "—"),
                    style = MaterialTheme.typography.bodySmall,
                    color = muted,
                )
                // Pedal Bluetooth.
                Text(stringResource(R.string.midi_bt_title), style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold))
                state.bluetoothName?.let { name ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = stringResource(
                                when {
                                    state.connectedName == name -> R.string.midi_bt_connected
                                    state.bluetoothConnecting -> R.string.midi_bt_connecting
                                    else -> R.string.midi_bt_saved
                                },
                                name,
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = onForgetBluetooth) { Text(stringResource(R.string.midi_bt_forget)) }
                    }
                }
                Text(stringResource(R.string.midi_bt_hint), style = MaterialTheme.typography.bodySmall, color = muted)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = { onPairBluetooth(false) }) { Text(stringResource(R.string.midi_bt_pair)) }
                    TextButton(onClick = { onPairBluetooth(true) }) { Text(stringResource(R.string.midi_bt_pair_all)) }
                }
                HorizontalDivider()
                MidiAction.entries.forEach { action ->
                    ActionRow(
                        label = actionLabel(action),
                        trigger = state.mapping.triggerFor(action),
                        learning = state.learning == action,
                        onLearn = { onLearn(action) },
                        onCancel = onCancelLearning,
                        onClear = { onClear(action) },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onCancelLearning()
                onDismiss()
            }) { Text(stringResource(R.string.action_close)) }
        },
    )
}

@Composable
private fun ActionRow(
    label: String,
    trigger: MidiTrigger?,
    learning: Boolean,
    onLearn: () -> Unit,
    onCancel: () -> Unit,
    onClear: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold))
            Text(
                text = when {
                    learning -> stringResource(R.string.midi_press_now)
                    trigger != null -> triggerLabel(trigger)
                    else -> stringResource(R.string.midi_not_assigned)
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (learning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (learning) {
            OutlinedButton(onClick = onCancel) { Text(stringResource(R.string.action_cancel)) }
        } else {
            OutlinedButton(onClick = onLearn) { Text(stringResource(R.string.midi_learn)) }
            if (trigger != null) TextButton(onClick = onClear) { Text(stringResource(R.string.midi_clear)) }
        }
    }
}

@Composable
fun triggerLabel(trigger: MidiTrigger): String = when (trigger.kind) {
    MidiTrigger.Kind.MachineControl -> stringResource(R.string.midi_trigger_mmc, mmcName(trigger.number))
    else -> stringResource(
        when (trigger.kind) {
            MidiTrigger.Kind.Note -> R.string.midi_trigger_note
            MidiTrigger.Kind.Control -> R.string.midi_trigger_cc
            else -> R.string.midi_trigger_pc
        },
        trigger.number,
        trigger.channel,
    )
}

/** Nome do comando MMC (botões de transporte do teclado). */
private fun mmcName(command: Int): String = when (command) {
    0x01 -> "Stop"
    0x02, 0x03 -> "Play"
    0x04 -> "Avançar"
    0x05 -> "Voltar"
    0x06, 0x07 -> "Rec"
    0x09 -> "Pause"
    else -> "comando $command"
}

@Composable
private fun actionLabel(action: MidiAction): String = action.sectionNumber?.let { stringResource(R.string.midi_action_section_n, it) }
    ?: stringResource(
        when (action) {
            MidiAction.PlayPause -> R.string.midi_action_play_pause
            MidiAction.Stop -> R.string.midi_action_stop
            MidiAction.NextSong -> R.string.midi_action_next_song
            MidiAction.PreviousSong -> R.string.midi_action_previous_song
            MidiAction.FadeOut -> R.string.midi_action_fade
            MidiAction.VolumeFade -> R.string.midi_action_volume_fade
            MidiAction.Loop -> R.string.midi_action_loop
            MidiAction.NextSection -> R.string.midi_action_next_section
            MidiAction.PreviousSection -> R.string.midi_action_previous_section
            MidiAction.Metronome -> R.string.midi_action_metronome
            MidiAction.TransposeUp -> R.string.midi_action_transpose_up
            MidiAction.TransposeDown -> R.string.midi_action_transpose_down
            else -> R.string.midi_action_play_pause
        },
    )
