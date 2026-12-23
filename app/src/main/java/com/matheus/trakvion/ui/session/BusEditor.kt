package com.matheus.trakvion.ui.session

import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.matheus.trakvion.R
import com.matheus.trakvion.session.Bus
import com.matheus.trakvion.ui.theme.StageColors
import com.matheus.trakvion.ui.theme.StageShapes

/** Cor do bus pela posição na música (a mesma no editor e no mixer). */
fun busColor(index: Int): Color = BusColors[Math.floorMod(index, BusColors.size)]

private val BusColors = listOf(
    StageColors.SectionChorus,
    StageColors.SectionVerse,
    StageColors.SectionInstrumental,
    StageColors.SectionPreChorus,
    StageColors.SectionIntro,
    StageColors.SectionBridge,
    StageColors.SectionCustom,
    StageColors.SectionOutro,
)

/**
 * Buses da música no editor (Etapa 4.11): cada bus com a cor e quantas faixas tem; tocar abre
 * Renomear / Apagar; "+ Bus" cria (nome sugerido ou digitado). O bus de cada faixa é escolhido na
 * própria linha da faixa ([BusSelector]).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BusesCard(
    buses: List<Bus>,
    trackCounts: Map<String, Int>,
    onAdd: (name: String) -> Unit,
    onRename: (busId: String, name: String) -> Unit,
    onRemove: (busId: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var creating by rememberSaveable { mutableStateOf(false) }
    var renamingId by rememberSaveable { mutableStateOf<String?>(null) }
    var removingId by rememberSaveable { mutableStateOf<String?>(null) }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = StageShapes.Control,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.buses_title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.buses_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                buses.forEachIndexed { index, bus ->
                    BusChip(
                        bus = bus,
                        color = busColor(index),
                        trackCount = trackCounts[bus.id] ?: 0,
                        onRename = { renamingId = bus.id },
                        onRemove = { removingId = bus.id },
                    )
                }
                OutlinedButton(onClick = { creating = true }, enabled = buses.size < Bus.MAX_PER_SONG) {
                    Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.action_add_bus))
                }
            }
        }
    }

    if (creating) {
        val used = buses.mapTo(mutableSetOf()) { it.name.lowercase() }
        BusNameDialog(
            title = stringResource(R.string.bus_new_title),
            initial = "",
            suggestions = Bus.SuggestedNames.filterNot { it.lowercase() in used },
            onConfirm = { onAdd(it); creating = false },
            onDismiss = { creating = false },
        )
    }
    renamingId?.let { id ->
        val bus = buses.firstOrNull { it.id == id }
        if (bus == null) {
            renamingId = null
        } else {
            BusNameDialog(
                title = stringResource(R.string.bus_rename_title),
                initial = bus.name,
                suggestions = emptyList(),
                onConfirm = { onRename(id, it); renamingId = null },
                onDismiss = { renamingId = null },
            )
        }
    }
    removingId?.let { id ->
        val bus = buses.firstOrNull { it.id == id }
        if (bus == null) {
            removingId = null
        } else {
            AlertDialog(
                onDismissRequest = { removingId = null },
                title = { Text(stringResource(R.string.bus_remove_title, bus.name)) },
                text = { Text(stringResource(R.string.bus_remove_body)) },
                confirmButton = {
                    TextButton(onClick = { onRemove(id); removingId = null }) {
                        Text(stringResource(R.string.action_remove_bus), color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = { TextButton(onClick = { removingId = null }) { Text(stringResource(R.string.action_cancel)) } },
            )
        }
    }
}

@Composable
private fun BusChip(bus: Bus, color: Color, trackCount: Int, onRename: () -> Unit, onRemove: () -> Unit) {
    var menuOpen by remember { mutableStateOf(false) }
    Box {
        AssistChip(
            onClick = { menuOpen = true },
            label = { Text(stringResource(R.string.bus_chip, bus.name, trackCount), maxLines = 1) },
            leadingIcon = { Box(Modifier.size(12.dp).background(color, CircleShape)) },
        )
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.action_rename_bus)) }, onClick = { menuOpen = false; onRename() })
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_remove_bus), color = MaterialTheme.colorScheme.error) },
                onClick = { menuOpen = false; onRemove() },
            )
        }
    }
}

/** Nome do bus: sugestões (ao criar) e campo livre, até [Bus.MAX_NAME_LENGTH] letras. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BusNameDialog(
    title: String,
    initial: String,
    suggestions: List<String>,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by rememberSaveable { mutableStateOf(initial) }
    val valid = Bus.validName(text)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (suggestions.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        suggestions.forEach { name ->
                            AssistChip(onClick = { onConfirm(name) }, label = { Text(name) })
                        }
                    }
                }
                OutlinedTextField(
                    value = text,
                    onValueChange = { if (it.length <= Bus.MAX_NAME_LENGTH) text = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.bus_name_label)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { valid?.let(onConfirm) }, enabled = valid != null) { Text(stringResource(R.string.action_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/** Bus da faixa, na linha dela no editor: "Bus: Bateria ▾" com "Sem bus" e os buses da música. */
@Composable
fun BusSelector(buses: List<Bus>, selectedId: String?, onSelect: (busId: String?) -> Unit, modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    val index = buses.indexOfFirst { it.id == selectedId }
    val selected = buses.getOrNull(index)
    Box(modifier) {
        TextButton(onClick = { open = true }) {
            if (selected != null) {
                Box(Modifier.size(10.dp).background(busColor(index), CircleShape))
                Spacer(Modifier.width(6.dp))
            }
            Text(
                text = stringResource(R.string.track_bus_label, selected?.name ?: stringResource(R.string.track_no_bus)),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(Icons.Filled.ArrowDropDown, contentDescription = null)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.track_no_bus)) }, onClick = { open = false; onSelect(null) })
            buses.forEachIndexed { i, bus ->
                DropdownMenuItem(
                    text = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(10.dp).background(busColor(i), CircleShape))
                            Spacer(Modifier.width(8.dp))
                            Text(bus.name)
                        }
                    },
                    onClick = { open = false; onSelect(bus.id) },
                )
            }
        }
    }
}
