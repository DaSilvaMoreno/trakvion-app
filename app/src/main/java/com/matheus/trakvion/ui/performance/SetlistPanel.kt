package com.matheus.trakvion.ui.performance

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.matheus.trakvion.ui.theme.StageShapes
import com.matheus.trakvion.R
import com.matheus.trakvion.session.MultitrackSession
import com.matheus.trakvion.session.TrackValidation
import com.matheus.trakvion.setlist.Setlist
import com.matheus.trakvion.ui.library.EmptyLibrary
import com.matheus.trakvion.ui.library.PanelShape
import com.matheus.trakvion.ui.library.trackCountText
import com.matheus.trakvion.ui.session.formatDuration

/**
 * Área B: músicas em ordem. Tocar em uma música a torna a atual (transporte parado ou pausado) ou a
 * marca como próxima (durante a reprodução). A atual não pode ser removida enquanto toca.
 */
@Composable
fun SetlistPanel(
    setlist: Setlist,
    transportBusy: Boolean,
    newSongEnabled: Boolean,
    onSelect: (songId: String) -> Unit,
    onEdit: (songId: String) -> Unit,
    onRemove: (songId: String) -> Unit,
    onNewSong: () -> Unit,
    modifier: Modifier = Modifier,
    showHeader: Boolean = true,
) {
    var pendingRemoval by rememberSaveable { mutableStateOf<String?>(null) }

    Column(modifier) {
        Row(
            modifier = Modifier.padding(start = 4.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showHeader) {
                Text(
                    text = stringResource(R.string.setlist_title).uppercase(),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = setlist.songs.size.toString(),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.weight(1f))
            Button(
                onClick = onNewSong,
                enabled = newSongEnabled,
                modifier = Modifier.heightIn(min = 48.dp),
                shape = StageShapes.Control,
                contentPadding = PaddingValues(horizontal = 16.dp),
            ) {
                Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.action_new_song))
            }
        }

        if (setlist.songs.isEmpty()) {
            EmptyLibrary(Modifier.fillMaxWidth())
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                itemsIndexed(setlist.songs, key = { _, song -> song.id }) { index, song ->
                    val isCurrent = song.id == setlist.currentId
                    SongRow(
                        position = index + 1,
                        song = song,
                        isCurrent = isCurrent,
                        isNext = song.id == setlist.nextId,
                        removable = !(isCurrent && transportBusy),
                        onClick = { onSelect(song.id) },
                        onEdit = { onEdit(song.id) },
                        onRemove = { pendingRemoval = song.id },
                    )
                }
            }
        }
    }

    pendingRemoval?.let { id ->
        val song = setlist.song(id)
        if (song == null) {
            pendingRemoval = null
        } else {
            RemoveSongDialog(
                name = song.name ?: stringResource(R.string.session_unnamed),
                onConfirm = {
                    onRemove(id)
                    pendingRemoval = null
                },
                onDismiss = { pendingRemoval = null },
            )
        }
    }
}

@Composable
private fun SongRow(
    position: Int,
    song: MultitrackSession,
    isCurrent: Boolean,
    isNext: Boolean,
    removable: Boolean,
    onClick: () -> Unit,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { selected = isCurrent }
            .clickable(onClick = onClick),
        shape = StageShapes.Control,
        color = if (isCurrent) colors.primaryContainer else colors.surfaceContainer,
        border = BorderStroke(
            if (isCurrent || isNext) 2.dp else 1.dp,
            when {
                isCurrent -> colors.primary
                isNext -> colors.secondary
                else -> colors.outlineVariant
            },
        ),
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = 64.dp)
                .padding(start = 8.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                if (isCurrent) {
                    Icon(Icons.Filled.PlayArrow, contentDescription = stringResource(R.string.song_current), tint = colors.primary)
                } else {
                    Text(position.toString(), style = MaterialTheme.typography.titleMedium, color = colors.onSurfaceVariant)
                }
            }
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = song.name ?: stringResource(R.string.session_unnamed),
                    style = MaterialTheme.typography.titleMedium,
                    color = if (isCurrent) colors.onPrimaryContainer else colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (isNext) {
                        Text(
                            text = stringResource(R.string.song_next_badge).uppercase(),
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.secondary,
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    val duration = song.tracks.mapNotNull { it.metadata.durationMs }.maxOrNull()
                    Text(
                        text = listOfNotNull(trackCountText(song.trackCount), duration?.let(::formatDuration)).joinToString(" · "),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                    )
                }
                if (song.tracks.any { it.validation == TrackValidation.Unreadable }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Warning, contentDescription = null, tint = colors.error, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.song_unavailable_files), style = MaterialTheme.typography.bodySmall, color = colors.error)
                    }
                }
            }
            IconButton(onClick = onEdit, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Filled.Edit, contentDescription = stringResource(R.string.action_edit_song))
            }
            IconButton(onClick = onRemove, enabled = removable, modifier = Modifier.size(48.dp)) {
                Icon(
                    Icons.Filled.Delete,
                    contentDescription = stringResource(if (removable) R.string.action_remove_song else R.string.remove_song_blocked),
                    tint = if (removable) colors.error else colors.onSurface.copy(alpha = 0.38f),
                )
            }
        }
    }
}

@Composable
private fun RemoveSongDialog(name: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.remove_song_dialog_title)) },
        text = { Text(stringResource(R.string.remove_song_dialog_body, name)) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.action_remove), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}
