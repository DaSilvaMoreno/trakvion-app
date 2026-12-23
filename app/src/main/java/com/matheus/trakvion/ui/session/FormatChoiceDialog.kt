package com.matheus.trakvion.ui.session

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.matheus.trakvion.R
import com.matheus.trakvion.session.FormatChoice

/**
 * Pergunta feita ao adicionar MP3 e outros formatos: converter para WAV (recomendado no palco) ou
 * tocar direto do arquivo, com os riscos de não converter. Só fecha com uma das duas respostas.
 */
@Composable
fun FormatChoiceDialog(choice: FormatChoice, onAnswer: (convert: Boolean) -> Unit) {
    AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        title = { Text(pluralStringResource(R.plurals.format_choice_title, choice.names.size, choice.names.size)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    choice.names.joinToString("\n") { "• $it" },
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                )
                Spacer(Modifier.height(12.dp))
                Text(stringResource(R.string.format_choice_body), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(12.dp))
                Text(
                    stringResource(R.string.format_choice_risks_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.error,
                )
                Text(stringResource(R.string.format_choice_risks), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            Button(onClick = { onAnswer(true) }) { Text(stringResource(R.string.format_choice_convert)) }
        },
        dismissButton = {
            TextButton(onClick = { onAnswer(false) }) { Text(stringResource(R.string.format_choice_direct)) }
        },
    )
}
