package com.matheus.trakvion.ui.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.matheus.trakvion.ui.theme.StageShapes
import com.matheus.trakvion.R
import com.matheus.trakvion.audio.wav.WavError
import com.matheus.trakvion.playback.ExcludedTrack
import com.matheus.trakvion.playback.ExclusionReason
import com.matheus.trakvion.playback.InterruptionReason
import com.matheus.trakvion.playback.PlaybackInterruption
import com.matheus.trakvion.playback.TransportError
import com.matheus.trakvion.playback.TransportState
import com.matheus.trakvion.playback.TransportStatus
import com.matheus.trakvion.ui.library.PanelShape
import java.text.NumberFormat

/** Peças de transporte usadas pela barra da tela principal (o editor não tem mais player, Etapa 4.17.2). */
@Composable
internal fun PlayButton(enabled: Boolean, onClick: () -> Unit) {
    FilledIconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(64.dp),
        shape = StageShapes.Control,
    ) {
        Icon(Icons.Filled.PlayArrow, contentDescription = stringResource(R.string.transport_play), modifier = Modifier.size(36.dp))
    }
}

@Composable
internal fun stateLabel(state: TransportState): String = stringResource(
    when (state) {
        TransportState.Idle -> R.string.transport_state_idle
        TransportState.Loading -> R.string.transport_state_loading
        TransportState.Ready -> R.string.transport_state_ready
        TransportState.Playing -> R.string.transport_state_playing
        TransportState.Paused -> R.string.transport_state_paused
        TransportState.Stopped -> R.string.transport_state_stopped
        TransportState.Finished -> R.string.transport_state_switching
        TransportState.Error -> R.string.transport_state_error
    }
)

@Composable
internal fun TransportErrorText(error: TransportError) {
    val text = when (error) {
        TransportError.NoPlayableTracks -> stringResource(R.string.transport_error_no_playable)
        is TransportError.InsufficientMemory -> stringResource(
            R.string.transport_error_memory,
            error.requiredBytes / (1024 * 1024),
            error.availableBytes / (1024 * 1024),
        )
        is TransportError.TooManyTracks -> stringResource(R.string.transport_error_too_many_tracks, error.maxTracks)
        is TransportError.LoadFailed -> stringResource(R.string.transport_error_load, error.code)
        is TransportError.ReadFailed -> stringResource(
            R.string.transport_error_read_failed,
            error.trackName ?: stringResource(R.string.unknown_file_name),
        )
        is TransportError.OutputUnavailable -> stringResource(R.string.transport_error_output, error.code)
        TransportError.OutputDisconnected -> stringResource(R.string.transport_error_disconnected)
    }
    NoticeRow(Icons.Filled.Warning, text, MaterialTheme.colorScheme.error)
}

@Composable
internal fun InterruptionText(interruption: PlaybackInterruption) {
    val reason = stringResource(
        when (interruption.reason) {
            InterruptionReason.FocusLossTransient -> R.string.interruption_focus_transient
            InterruptionReason.FocusLoss -> R.string.interruption_focus_loss
            InterruptionReason.FocusDenied -> R.string.interruption_focus_denied
            InterruptionReason.HeadphonesDisconnected -> R.string.interruption_headphones
            InterruptionReason.OutputLost -> R.string.interruption_output_lost
            InterruptionReason.SetlistEnded -> R.string.interruption_setlist_ended
            InterruptionReason.NextUnplayable -> R.string.interruption_next_unplayable
        }
    )
    // Fim do avanço automático (Etapa 4.2): informação, não falha; não há posição a retomar.
    if (interruption.reason == InterruptionReason.SetlistEnded || interruption.reason == InterruptionReason.NextUnplayable) {
        NoticeRow(Icons.Outlined.Info, reason, MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    val hint = stringResource(
        if (interruption.outputAvailable) R.string.interruption_output_available else R.string.interruption_tap_play
    )
    NoticeRow(Icons.Filled.Warning, "$reason $hint", MaterialTheme.colorScheme.error)
}

@Composable
internal fun ExcludedTracksText(excluded: List<ExcludedTrack>) {
    val unknown = stringResource(R.string.unknown_file_name)
    val lines = excluded.map { "• ${it.displayName ?: unknown}: ${exclusionReason(it.reason)}" }
    NoticeRow(
        Icons.Filled.Warning,
        stringResource(R.string.transport_excluded_title) + "\n" + lines.joinToString("\n"),
        MaterialTheme.colorScheme.error,
    )
}

@Composable
private fun exclusionReason(reason: ExclusionReason): String = when (reason) {
    is ExclusionReason.NotWav -> stringResource(R.string.exclusion_not_wav, reason.formatLabel)
    is ExclusionReason.UnsupportedChannels -> stringResource(R.string.exclusion_channels, reason.channels)
    ExclusionReason.Unreadable -> stringResource(R.string.exclusion_unreadable)
    is ExclusionReason.DecodeFailed -> stringResource(R.string.exclusion_decode_failed, reason.code)
    ExclusionReason.TooLarge -> stringResource(R.string.exclusion_too_large)
    ExclusionReason.NotSeekable -> stringResource(R.string.exclusion_not_seekable)
    is ExclusionReason.DirectFailed -> stringResource(R.string.exclusion_direct_failed, reason.reason)
    is ExclusionReason.DirectNoMemory -> stringResource(R.string.exclusion_direct_memory, reason.neededBytes / (1024 * 1024))
    is ExclusionReason.InvalidWav -> when (val error = reason.error) {
        WavError.NotRiff, WavError.NotWave -> stringResource(R.string.wav_error_not_wav)
        WavError.Rf64NotSupported -> stringResource(R.string.wav_error_rf64)
        WavError.EmptyData -> stringResource(R.string.wav_error_empty)
        WavError.Unreadable -> stringResource(R.string.exclusion_unreadable)
        is WavError.UnsupportedFormatTag -> stringResource(R.string.wav_error_compressed, error.tag)
        is WavError.UnsupportedBitDepth -> stringResource(
            if (error.floatingPoint) R.string.wav_error_bits_float else R.string.wav_error_bits,
            error.bits,
        )
        WavError.MissingFormatChunk, WavError.MissingDataChunk, is WavError.InvalidHeader ->
            stringResource(R.string.wav_error_header)
    }
}

@Composable
internal fun SessionAudioInfo(status: TransportStatus) {
    if (!status.isLoaded) return
    val khz = NumberFormat.getNumberInstance().apply { maximumFractionDigits = 1 }.format(status.sampleRate / 1000.0)
    val parts = buildList {
        add(stringResource(R.string.transport_session_rate, khz))
        if (status.resampledCount > 0) {
            add(pluralStringResource(R.plurals.transport_resampled, status.resampledCount, status.resampledCount, khz))
        }
        if (status.truncatedCount > 0) {
            add(pluralStringResource(R.plurals.transport_truncated, status.truncatedCount, status.truncatedCount))
        }
        if (status.underruns > 0) {
            add(pluralStringResource(R.plurals.transport_underruns, status.underruns, status.underruns))
        }
    }
    NoticeRow(Icons.Outlined.Info, parts.joinToString(" · "), MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun NoticeRow(icon: ImageVector, text: String, color: Color) {
    Row {
        Icon(
            icon,
            contentDescription = null,
            tint = color,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(18.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = color)
    }
}

/** Relógio do transporte com décimos de segundo, ex.: "1:05,3". */
internal fun formatClock(ms: Long): String {
    val tenths = (ms / 100) % 10
    val totalSeconds = ms / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        "%d:%02d:%02d,%d".format(hours, minutes, seconds, tenths)
    } else {
        "%d:%02d,%d".format(minutes, seconds, tenths)
    }
}
