package com.matheus.trakvion.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.matheus.trakvion.desktop.BluetoothCandidate
import com.matheus.trakvion.desktop.BluetoothScan

private val MIDI_KEYWORDS = listOf("MIDI", "WIDI", "BLE", "PEDAL", "SMK", "KORG", "YAMAHA", "ROLAND", "CME", "XKEY", "M-AUDIO")

/**
 * Pareamento do pedal Bluetooth no PC (no lugar da janela do Android): busca por 12 s e lista os
 * aparelhos; tocar num deles conecta e salva. [showAll] falso: só os que anunciam o serviço MIDI
 * ou têm nome de pedal/teclado; verdadeiro: todos com nome (alguns pedais não anunciam o serviço).
 */
@Composable
fun BluetoothPickerDialog(
    scan: BluetoothScan,
    showAll: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onChoose: (BluetoothCandidate) -> Unit,
    onDismiss: () -> Unit,
) {
    DisposableEffect(Unit) {
        onStart()
        onDispose { onStop() }
    }
    val devices = scan.devices.filter { device ->
        val upper = device.name.uppercase()
        device.midiService || (device.name.isNotBlank() && (showAll || MIDI_KEYWORDS.any { upper.contains(it) }))
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (showAll) "Aparelhos Bluetooth" else "Pedais MIDI Bluetooth") },
        text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (scan.scanning) {
                    Text("Procurando... deixe o pedal ligado e perto do computador.", style = MaterialTheme.typography.bodyMedium)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                scan.problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (!scan.scanning && scan.problem == null && devices.isEmpty()) {
                    Text(
                        if (showAll) "Nenhum aparelho encontrado." else "Nenhum pedal encontrado. Se o seu pedal não aparece, " +
                            "procure em \"Mostrar todos\".",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(devices, key = { it.id }) { device ->
                        Column(
                            Modifier.fillMaxWidth().clickable { onChoose(device) }.padding(vertical = 10.dp, horizontal = 4.dp),
                        ) {
                            Text(device.name.ifBlank { device.id }, style = MaterialTheme.typography.bodyLarge)
                            val detail = listOfNotNull(
                                "MIDI".takeIf { device.midiService },
                                "pareado".takeIf { device.paired },
                            ).joinToString(" · ")
                            if (detail.isNotEmpty()) {
                                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Fechar") } },
        dismissButton = {
            if (!scan.scanning) TextButton(onClick = onStart) { Text("Procurar de novo") }
        },
    )
}
