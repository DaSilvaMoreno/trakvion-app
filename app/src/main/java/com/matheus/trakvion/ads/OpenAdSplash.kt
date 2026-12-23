package com.matheus.trakvion.ads

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Tela de abertura (Etapa 5.1): cobre o app enquanto o anúncio de abertura carrega, no máximo
 * [OpenAdPolicy.LOAD_TIMEOUT_MS]. O Surface ocupa a tela toda e recebe os toques, então nada do app
 * por trás é acionado sem querer. "Pular" e o voltar do Android encerram a espera.
 */
@Composable
fun OpenAdSplash(onSkip: () -> Unit) {
    BackHandler(onBack = onSkip)
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    text = "Trakvion",
                    fontSize = 40.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                CircularProgressIndicator(modifier = Modifier.size(32.dp))
                Text(
                    text = "Carregando…",
                    color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.7f),
                )
            }
            TextButton(
                onClick = onSkip,
                modifier = Modifier.align(Alignment.BottomEnd).padding(24.dp),
            ) {
                Text("Pular")
            }
        }
    }
}
