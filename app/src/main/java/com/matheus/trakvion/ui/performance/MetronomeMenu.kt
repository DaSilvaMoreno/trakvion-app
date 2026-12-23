package com.matheus.trakvion.ui.performance

import java.util.Locale
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.matheus.trakvion.R
import com.matheus.trakvion.metronome.CountLanguage
import com.matheus.trakvion.metronome.MetronomeMath
import com.matheus.trakvion.metronome.MetronomeMode
import com.matheus.trakvion.metronome.MetronomeSettings
import com.matheus.trakvion.metronome.MetronomeVoiceStatus
import com.matheus.trakvion.session.SongDetails
import kotlin.math.roundToInt

/** Tempo inicial ao definir o BPM de uma música que ainda não tem. */
private const val DEFAULT_BPM = 120

/**
 * Menu do metrônomo (Etapa 4.12), aberto pelo toque longo no MET ou pela engrenagem. Tudo vale na
 * hora (dá para ouvir enquanto ajusta): ligar/desligar, tempo e compasso (gravados na música atual,
 * os mesmos do Tom/BPM), modo Click ou Contagem, som do click, idioma da contagem e volume.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MetronomeMenu(
    enabled: Boolean,
    onToggle: () -> Unit,
    songName: String?,
    details: SongDetails?,
    /** 1º tempo (início da 1ª seção); nulo quando a música não tem seções. */
    firstSectionMs: Long?,
    settings: MetronomeSettings,
    voiceStatus: MetronomeVoiceStatus,
    onTempo: (bpm: Int?, timeSignature: String?) -> Unit,
    onSettings: (MetronomeSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    val hasSong = songName != null
    val bpm = details?.bpm
    val signature = details?.timeSignature
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.metronome_title), modifier = Modifier.weight(1f))
                Switch(checked = enabled, onCheckedChange = { onToggle() }, enabled = bpm != null || enabled)
            }
        },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // Tempo e compasso da música atual.
                MenuLabel(
                    if (songName != null) stringResource(R.string.metronome_tempo_for, songName)
                    else stringResource(R.string.metronome_no_song),
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = bpm?.let { stringResource(R.string.metronome_bpm_value, it) } ?: "— BPM",
                        style = MaterialTheme.typography.headlineSmall.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier.width(132.dp),
                    )
                    listOf(-5, -1, 1, 5).forEach { delta ->
                        OutlinedButton(
                            // Sem BPM ainda: começa em 120.
                            onClick = { onTempo(bpm?.plus(delta) ?: DEFAULT_BPM, signature ?: "4/4") },
                            enabled = hasSong,
                        ) { Text(if (delta > 0) "+$delta" else "$delta") }
                    }
                }
                if (bpm == null && hasSong) {
                    Text(
                        stringResource(R.string.metronome_needs_bpm),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val options = (MetronomeMath.TimeSignatures + listOfNotNull(signature)).distinct()
                    options.forEach { option ->
                        FilterChip(
                            selected = bpm != null && option == (signature ?: "4/4"),
                            onClick = { onTempo(bpm ?: DEFAULT_BPM, option) },
                            enabled = hasSong,
                            label = { Text(option) },
                        )
                    }
                }
                if (bpm != null && MetronomeMath.isCompound(signature)) {
                    Text(
                        stringResource(R.string.metronome_compound_hint, signature ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = firstSectionMs?.let { stringResource(R.string.metronome_first_beat_section, formatRulerLabel(it)) }
                        ?: stringResource(R.string.metronome_first_beat_start),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // Tempo medido no áudio para este BPM: o click segue o valor exato e a batida.
                val grid = details?.beatGrid?.takeIf { bpm != null && it.forBpm == bpm }
                Text(
                    text = if (grid != null) stringResource(R.string.metronome_detected, String.format(Locale("pt", "BR"), "%.2f", grid.bpm))
                    else stringResource(R.string.metronome_not_detected),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (grid != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )

                HorizontalDivider()
                MenuLabel(stringResource(R.string.metronome_mode))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = settings.mode == MetronomeMode.Click,
                        onClick = { onSettings(settings.copy(mode = MetronomeMode.Click)) },
                        label = { Text(stringResource(R.string.metronome_mode_click)) },
                    )
                    FilterChip(
                        selected = settings.mode == MetronomeMode.Count,
                        onClick = { onSettings(settings.copy(mode = MetronomeMode.Count)) },
                        label = { Text(stringResource(R.string.metronome_mode_count)) },
                    )
                }
                if (settings.mode == MetronomeMode.Click) {
                    MenuLabel(stringResource(R.string.metronome_click_sound))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetronomeSettings.ClickKitNames.forEachIndexed { index, name ->
                            FilterChip(
                                selected = settings.clickKit == index,
                                onClick = { onSettings(settings.copy(clickKit = index)) },
                                label = { Text(name) },
                            )
                        }
                    }
                } else {
                    MenuLabel(stringResource(R.string.metronome_count_language))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CountLanguage.entries.forEach { language ->
                            FilterChip(
                                selected = settings.language == language,
                                onClick = { onSettings(settings.copy(language = language)) },
                                label = { Text(if (language == CountLanguage.Portuguese) "Português" else "English") },
                            )
                        }
                    }
                    if (!MetronomeMath.hasCount(signature)) {
                        Text(
                            stringResource(R.string.metronome_count_signatures, signature ?: ""),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    voiceStatusText(voiceStatus)?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }

                HorizontalDivider()
                MenuLabel(stringResource(R.string.metronome_volume, (settings.volume * 100).roundToInt()))
                Slider(
                    value = settings.volume,
                    onValueChange = { onSettings(settings.copy(volume = it)) },
                    valueRange = 0f..MetronomeSettings.MAX_VOLUME,
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) } },
    )
}

@Composable
private fun MenuLabel(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold))
}

@Composable
private fun voiceStatusText(status: MetronomeVoiceStatus): String? = when (status) {
    MetronomeVoiceStatus.Loading, MetronomeVoiceStatus.NotLoaded -> stringResource(R.string.metronome_voices_loading)
    MetronomeVoiceStatus.Unavailable -> stringResource(R.string.metronome_voices_unavailable)
    MetronomeVoiceStatus.Failed -> stringResource(R.string.metronome_voices_failed)
    MetronomeVoiceStatus.Ready -> null
}
