package com.matheus.trakvion.ui.performance

import com.matheus.trakvion.ui.LocalLayoutSize

import androidx.compose.ui.semantics.contentDescription
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.material3.TextButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material.icons.filled.Close
import androidx.compose.foundation.clickable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.matheus.trakvion.ui.theme.StageColors
import com.matheus.trakvion.ui.theme.StageShapes
import com.matheus.trakvion.R
import com.matheus.trakvion.session.EndAction
import com.matheus.trakvion.session.MultitrackSession
import com.matheus.trakvion.session.TrackValidation
import com.matheus.trakvion.setlist.Setlist
import com.matheus.trakvion.ui.CoverImage
import com.matheus.trakvion.ui.session.CrossfadeIcon
import com.matheus.trakvion.ui.session.StopIcon

/** Quanto a seta de "próxima" sai do card. */
private val BadgeOverhang = 8.dp

/** Cores dos cards sem capa: escolhidas pelo id, então cada música mantém a sua. */
private val CardColors = StageColors.CardTiles

/**
 * Área B: setlist em cards horizontais. Tocar segue a regra da 3.5 (parado/pausado: vira a atual;
 * tocando: marca como próxima). Toque longo abre o editor. O último card cria uma música nova.
 */
@Composable
fun SetlistStrip(
    setlist: Setlist,
    newSongEnabled: Boolean,
    onSelect: (songId: String) -> Unit,
    onEdit: (songId: String) -> Unit,
    onNewSong: () -> Unit,
    modifier: Modifier = Modifier,
    /** Crossfade global (Etapa 4.4); > 0 muda o ícone de transição de quem segue sozinho. */
    crossfadeMs: Int = 0,
    /** (x) no card: remove a música da setlist depois de confirmar. */
    onRemove: (songId: String) -> Unit = {},
    /** Música que não pode sair agora (a atual, tocando): o (x) só explica o motivo. */
    removeBlockedId: String? = null,
    /**
     * Celular deitado (Etapa 4.18): só os nomes, numa fileira fina. Remover a música fica para o
     * tablet (o (x) não cabe); o toque longo continua abrindo o editor.
     */
    slim: Boolean = false,
) {
    val listState = rememberLazyListState()
    var removingId by rememberSaveable { mutableStateOf<String?>(null) }
    val currentIndex = setlist.songs.indexOfFirst { it.id == setlist.currentId }
    // Mantém a música atual visível quando ela muda (por exemplo, ao tocar a próxima).
    LaunchedEffect(currentIndex) {
        if (currentIndex >= 0) listState.animateScrollToItem(maxOf(0, currentIndex - 1))
    }
    LazyRow(
        state = listState,
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(if (slim) 6.dp else 10.dp),
        contentPadding = PaddingValues(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        itemsIndexed(setlist.songs, key = { _, song -> song.id }) { _, song ->
            if (slim) {
                SlimSongChip(
                    name = song.name ?: stringResource(R.string.session_unnamed),
                    isCurrent = song.id == setlist.currentId,
                    isNext = song.id == setlist.nextId,
                    onClick = { onSelect(song.id) },
                    onLongClick = { onEdit(song.id) },
                )
                return@itemsIndexed
            }
            SongCard(
                song = song,
                isCurrent = song.id == setlist.currentId,
                isNext = song.id == setlist.nextId,
                crossfadeOn = crossfadeMs > 0,
                onRemove = { removingId = song.id },
                onClick = { onSelect(song.id) },
                onLongClick = { onEdit(song.id) },
            )
        }
        item(key = "new") {
            if (slim) SlimNewSongChip(enabled = newSongEnabled, onClick = onNewSong)
            else NewSongCard(enabled = newSongEnabled, onClick = onNewSong)
        }
        if (setlist.songs.isEmpty()) {
            item(key = "hint") {
                Text(
                    text = stringResource(R.string.setlist_strip_empty),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
        }
    }
    removingId?.let { id ->
        val song = setlist.song(id)
        if (song == null) {
            removingId = null
        } else {
            RemoveSongDialog(
                name = song.name ?: stringResource(R.string.session_unnamed),
                blocked = id == removeBlockedId,
                onConfirm = { onRemove(id); removingId = null },
                onDismiss = { removingId = null },
            )
        }
    }
}

/** Música na setlist fina: o nome; a atual com borda verde, a próxima com seta. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SlimSongChip(name: String, isCurrent: Boolean, isNext: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier
            .height(SlimChipHeight)
            .widthIn(max = 200.dp)
            .semantics { selected = isCurrent }
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        shape = StageShapes.Control,
        color = colors.surfaceContainerHigh,
        border = BorderStroke(if (isCurrent) 2.dp else 1.dp, if (isCurrent) colors.primary else colors.outlineVariant),
    ) {
        Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (isNext) {
                Text("→ ", style = MaterialTheme.typography.labelLarge, color = colors.primary)
            }
            Text(
                text = name,
                style = MaterialTheme.typography.labelLarge,
                color = if (isCurrent) colors.primary else colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SlimNewSongChip(enabled: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.height(SlimChipHeight),
        shape = StageShapes.Control,
        color = colors.surfaceContainerHigh,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Box(Modifier.padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
            Text("+ " + stringResource(R.string.action_new_song), style = MaterialTheme.typography.labelLarge, color = colors.primary)
        }
    }
}

private val SlimChipHeight = 36.dp

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SongCard(
    song: MultitrackSession,
    isCurrent: Boolean,
    isNext: Boolean,
    crossfadeOn: Boolean,
    onRemove: () -> Unit,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val name = song.name ?: stringResource(R.string.session_unnamed)
    Column(
        Modifier
            .width(LocalLayoutSize.current.setlistCardWidth)
            .semantics { selected = isCurrent }
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
    ) {
        // A seta de "próxima" fica no canto superior direito, saindo um pouco do card (referência).
        Box {
            Box(
                Modifier
                    .padding(top = BadgeOverhang, end = BadgeOverhang)
                    .fillMaxWidth()
                    .height(LocalLayoutSize.current.setlistTileHeight)
                    .clip(StageShapes.Small)
                    .background(CardColors[songColorIndex(song.id, CardColors.size)]),
            ) {
                // Capa escolhida pelo usuário (Etapa 4.10); sem capa (ou enquanto carrega), as iniciais.
                val coverShown = song.cover?.let {
                    CoverImage(it, stringResource(R.string.song_cover_description, name), Modifier.fillMaxSize())
                } ?: false
                if (!coverShown) {
                    Text(
                        text = songInitials(song.name),
                        style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                        color = StageColors.CardInitials,
                        modifier = Modifier.align(Alignment.Center),
                    )
                }
                TransitionBadge(song.endAction, crossfadeOn, Modifier.align(Alignment.BottomStart).padding(6.dp))
                RemoveBadge(onRemove, Modifier.align(Alignment.TopStart))
                if (isCurrent) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        shape = StageShapes.Small,
                        color = Color.Transparent,
                        border = BorderStroke(2.dp, colors.primary),
                    ) {}
                }
                if (song.tracks.any { it.validation == TrackValidation.Unreadable }) {
                    Icon(
                        Icons.Filled.Warning,
                        contentDescription = stringResource(R.string.song_unavailable_files),
                        tint = colors.error,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(6.dp)
                            .size(18.dp),
                    )
                }
            }
            if (isNext) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .size(24.dp)
                        .background(colors.secondary, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowForward,
                        contentDescription = stringResource(R.string.song_next_badge),
                        tint = colors.onSecondary,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(end = BadgeOverhang)) {
            if (isCurrent) {
                Icon(Icons.Filled.PlayArrow, contentDescription = stringResource(R.string.song_current), tint = colors.primary, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(2.dp))
            }
            Text(
                text = name,
                style = MaterialTheme.typography.labelLarge,
                color = if (isCurrent) colors.primary else colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            song.details.key?.let {
                Text(
                    text = " ($it)",
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

/** (x) no canto do card: abre a confirmação para tirar a música da setlist. */
@Composable
private fun RemoveBadge(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val description = stringResource(R.string.action_remove_song)
    Box(
        modifier
            .size(36.dp)  // Área de toque maior que o desenho.
            .semantics { contentDescription = description }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(22.dp).background(Color.Black.copy(alpha = 0.6f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Filled.Close, contentDescription = null, tint = Color.White.copy(alpha = 0.85f), modifier = Modifier.size(14.dp))
        }
    }
}

@Composable
private fun RemoveSongDialog(name: String, blocked: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.remove_song_dialog_title)) },
        text = {
            Text(
                if (blocked) stringResource(R.string.remove_song_blocked)
                else stringResource(R.string.remove_song_dialog_body, name),
            )
        },
        confirmButton = {
            if (blocked) {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_ok)) }
            } else {
                TextButton(onClick = onConfirm) { Text(stringResource(R.string.action_remove), color = MaterialTheme.colorScheme.error) }
            }
        },
        dismissButton = {
            if (!blocked) TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

/**
 * Ícone de transição do card (Etapa 4.10, como a referência): o que a música faz ao terminar sozinha
 * sem próxima marcada. Quadrado: para; seta: segue para a seguinte; rampas cruzadas: segue com
 * crossfade. Com uma próxima marcada, ela toca de qualquer jeito (seta laranja no canto).
 */
@Composable
private fun TransitionBadge(endAction: EndAction, crossfadeOn: Boolean, modifier: Modifier = Modifier) {
    val (icon, description) = when {
        endAction == EndAction.Stop -> StopIcon to stringResource(R.string.card_end_stop)
        crossfadeOn -> CrossfadeIcon to stringResource(R.string.card_end_crossfade)
        else -> Icons.AutoMirrored.Filled.ArrowForward to stringResource(R.string.card_end_continue)
    }
    Box(
        modifier.size(22.dp).background(Color.Black.copy(alpha = 0.55f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = description,
            tint = if (endAction == EndAction.Stop) Color.White.copy(alpha = 0.75f) else MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(14.dp),
        )
    }
}

@Composable
private fun NewSongCard(enabled: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(width = 96.dp, height = LocalLayoutSize.current.setlistTileHeight),
        shape = StageShapes.Control,
        color = colors.surfaceContainerHigh,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Icon(Icons.Filled.Add, contentDescription = null, tint = colors.primary, modifier = Modifier.size(28.dp))
            Text(stringResource(R.string.action_new_song), style = MaterialTheme.typography.labelMedium, color = colors.primary)
        }
    }
}

/**
 * Iniciais das duas primeiras palavras ("Grande é o Senhor" → "GS", "Longo A" → "LA"). Palavras de
 * uma letra minúscula ("é", "o") são ignoradas; letra maiúscula ou número sozinho conta. Sem nome,
 * uma nota.
 */
internal fun songInitials(name: String?): String {
    val words = name.orEmpty()
        .split(' ', '-', '_')
        .map { word -> word.filter { it.isLetterOrDigit() } }
        .filter { it.length > 1 || (it.isNotEmpty() && (it[0].isDigit() || it[0].isUpperCase())) }
    return when {
        words.isEmpty() -> name?.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "♪"
        words.size == 1 -> words[0].take(2).uppercase()
        else -> "${words[0][0]}${words[1][0]}".uppercase()
    }
}

/** Índice de cor estável para o id da música. */
internal fun songColorIndex(id: String, count: Int): Int = Math.floorMod(id.hashCode(), count)
