package com.matheus.trakvion.ui.performance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.Alignment
import androidx.compose.material3.RadioButton
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.matheus.trakvion.R
import com.matheus.trakvion.audio.output.AudioOutputInfo
import com.matheus.trakvion.audio.output.AudioOutputKind
import com.matheus.trakvion.audio.output.AudioOutputMath
import com.matheus.trakvion.audio.output.OutputProbe
import kotlinx.coroutines.launch

/**
 * Menu "Placa de áudio" (Etapa 4.16.1): as saídas do aparelho, com o que o Android informa de cada
 * uma e o teste que mostra quantas saídas ele abre de fato (o que decide se dá para mandar faixas
 * para saídas diferentes).
 */
@Composable
fun AudioOutputsDialog(
    outputs: List<AudioOutputInfo>,
    onProbe: suspend (AudioOutputInfo) -> OutputProbe,
    onDismiss: () -> Unit,
    /** Saída escolhida (nulo = automático), conectada ou não (Etapa 4.16.2). */
    chosenName: String? = null,
    onChoose: (AudioOutputInfo?) -> Unit = {},
    /** Modo dividido da saída escolhida (Etapa 4.16.3). */
    splitOn: Boolean = false,
    onSplitChange: (Boolean) -> Unit = {},
    /** Painel do driver ASIO (só na versão de PC). */
    onDriverPanel: ((AudioOutputInfo) -> Unit)? = null,
) {
    val results = remember { mutableStateMapOf<Int, OutputProbe?>() }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.outputs_title)) },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // Saída do som: automático ou uma fixa, lembrada pelo nome.
                MenuSectionTitle(stringResource(R.string.outputs_choose_title))
                ChoiceRow(stringResource(R.string.outputs_choose_auto), chosenName == null) { onChoose(null) }
                outputs.forEach { output ->
                    ChoiceRow("${output.name} · ${kindLabel(output.kind)}", chosenName == output.name) { onChoose(output) }
                }
                if (chosenName != null && outputs.none { it.name == chosenName }) {
                    ChoiceRow(stringResource(R.string.outputs_choose_missing, chosenName), true) {}
                    Text(
                        stringResource(R.string.outputs_choose_missing_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // Modo dividido: só com uma saída escolhida (fica guardado com ela).
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.outputs_split_title), style = MaterialTheme.typography.bodyLarge)
                        Text(
                            stringResource(if (chosenName == null) R.string.outputs_split_needs_output else R.string.outputs_split_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = splitOn && chosenName != null, onCheckedChange = onSplitChange, enabled = chosenName != null)
                }
                HorizontalDivider()
                MenuSectionTitle(stringResource(R.string.outputs_list_title))
                if (outputs.none { it.kind == AudioOutputKind.Usb || it.kind == AudioOutputKind.Asio }) {
                    Text(
                        stringResource(R.string.outputs_no_usb),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                outputs.forEachIndexed { index, output ->
                    if (index > 0) HorizontalDivider()
                    OutputItem(
                        output = output,
                        probing = results.containsKey(output.id) && results[output.id] == null,
                        result = results[output.id],
                        onProbe = {
                            results[output.id] = null
                            scope.launch { results[output.id] = onProbe(output) }
                        },
                        onDriverPanel = onDriverPanel?.takeIf { output.kind == AudioOutputKind.Asio }?.let { { it(output) } },
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) } },
    )
}

@Composable
private fun MenuSectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold))
}

@Composable
private fun ChoiceRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected = selected, onClick = onClick, role = Role.RadioButton),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(start = 8.dp))
    }
}

@Composable
private fun OutputItem(
    output: AudioOutputInfo,
    probing: Boolean,
    result: OutputProbe?,
    onProbe: () -> Unit,
    onDriverPanel: (() -> Unit)? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(output.name, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold))
        val muted = MaterialTheme.colorScheme.onSurfaceVariant
        Text(kindLabel(output.kind), style = MaterialTheme.typography.bodySmall, color = muted)
        Text(
            stringResource(
                R.string.outputs_channels,
                output.channelCounts.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: stringResource(R.string.outputs_not_reported),
            ),
            style = MaterialTheme.typography.bodySmall,
            color = muted,
        )
        Text(
            stringResource(
                R.string.outputs_rates,
                output.sampleRates.takeIf { it.isNotEmpty() }?.joinToString(" · ") { formatKhz(it) } ?: stringResource(R.string.outputs_not_reported),
            ),
            style = MaterialTheme.typography.bodySmall,
            color = muted,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onProbe, enabled = !probing) {
                Text(stringResource(if (probing) R.string.outputs_probing else R.string.outputs_probe))
            }
            if (onDriverPanel != null) {
                OutlinedButton(onClick = onDriverPanel) { Text(stringResource(R.string.outputs_driver_panel)) }
            }
        }
        result?.let { probe ->
            Text(
                text = when (probe) {
                    is OutputProbe.Opened ->
                        if (probe.channels >= 4) {
                            stringResource(
                                R.string.outputs_probe_multi,
                                probe.channels,
                                formatKhz(probe.sampleRate),
                                AudioOutputMath.stereoPairs(probe.channels).joinToString(", "),
                            )
                        } else {
                            stringResource(R.string.outputs_probe_stereo, probe.channels, formatKhz(probe.sampleRate))
                        }
                    is OutputProbe.Failed -> stringResource(R.string.outputs_probe_failed, probe.code)
                },
                style = MaterialTheme.typography.bodyMedium,
                color = if (probe is OutputProbe.Opened && probe.channels >= 4) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
fun kindLabel(kind: AudioOutputKind): String = stringResource(
    when (kind) {
        AudioOutputKind.Usb -> R.string.outputs_kind_usb
        AudioOutputKind.Wired -> R.string.outputs_kind_wired
        AudioOutputKind.Bluetooth -> R.string.outputs_kind_bluetooth
        AudioOutputKind.Speaker -> R.string.outputs_kind_speaker
        AudioOutputKind.Hdmi -> R.string.outputs_kind_hdmi
        AudioOutputKind.Other -> R.string.outputs_kind_other
        AudioOutputKind.Asio -> R.string.outputs_kind_asio
    },
)

private fun formatKhz(rate: Int): String {
    val khz = rate / 1000.0
    val text = if (rate % 1000 == 0) "%.0f".format(java.util.Locale.ROOT, khz) else "%.1f".format(java.util.Locale.ROOT, khz)
    return text.replace('.', ',') + " kHz"
}
