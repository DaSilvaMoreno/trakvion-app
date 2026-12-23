package com.matheus.trakvion.ui.performance

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.combinedClickable
import com.matheus.trakvion.ui.session.FadeRampIcon
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.matheus.trakvion.ui.theme.StageColors
import com.matheus.trakvion.ui.theme.StageShapes
import com.matheus.trakvion.R
import com.matheus.trakvion.audio.AudioFormat
import com.matheus.trakvion.playback.MeterLevels
import com.matheus.trakvion.session.Bus
import com.matheus.trakvion.session.FaderCurve
import com.matheus.trakvion.session.MixMath
import com.matheus.trakvion.session.MultitrackSession
import com.matheus.trakvion.session.SessionTrack
import com.matheus.trakvion.session.TrackValidation
import com.matheus.trakvion.ui.session.LoopIcon
import com.matheus.trakvion.ui.session.busColor
import androidx.compose.ui.res.pluralStringResource

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically

/** Ações do mixer da música atual, repassadas da tela ao controlador. */
class MixerActions(
    val previewTrack: (trackId: String, position: Float) -> Unit,
    val commitTrack: (trackId: String, position: Float) -> Unit,
    val previewPan: (trackId: String, pan: Float) -> Unit = { _, _ -> },
    val commitPan: (trackId: String, pan: Float) -> Unit = { _, _ -> },
    val toggleMute: (trackId: String) -> Unit,
    val toggleSolo: (trackId: String) -> Unit,
    val previewMaster: (position: Float) -> Unit,
    val commitMaster: (position: Float) -> Unit,
    /** Buses (Etapa 4.11.3): fader, mudo e solo de cada bus da música. */
    val previewBus: (busId: String, position: Float) -> Unit = { _, _ -> },
    val commitBus: (busId: String, position: Float) -> Unit = { _, _ -> },
    val toggleBusMute: (busId: String) -> Unit = {},
    val toggleBusSolo: (busId: String) -> Unit = {},
    /** Botão TOM (Etapa 4.17.1): liga/desliga o "Não transpor" da faixa. */
    val toggleTransposeFixed: (trackId: String) -> Unit = {},
) {
    companion object {
        val None = MixerActions({ _, _ -> }, { _, _ -> }, { _, _ -> }, { _, _ -> }, {}, {}, {}, {})
    }
}

/**
 * Botões do painel do Master (Etapa 4.7, referência): Loop liga/desliga o loop da seção que está
 * tocando; ∞ liga/desliga o "seguir na ordem" da música atual. BUSES e MIDI entram nas etapas deles.
 */
class MasterControls(
    val loopActive: Boolean,
    val loopAvailable: Boolean,
    val onLoop: () -> Unit,
    val metronomeActive: Boolean = false,
    val metronomeAvailable: Boolean = true,
    val onToggleMetronome: () -> Unit = {},
    /** Toque longo no MET: menu do metrônomo. */
    val onMetronomeMenu: () -> Unit = {},
    /** Faixa do metrônomo, mostrada junto das faixas da música com o MET ligado. */
    val metronomeStrip: MetronomeStrip? = null,
    val continueActive: Boolean,
    val continueAvailable: Boolean,
    val onContinue: () -> Unit,
    val rlActive: Boolean = false,
    val onToggleRl: () -> Unit = {},
    /** BUSES: o mixer mostra os buses da música em vez das faixas (só quando há buses). */
    val busesActive: Boolean = false,
    val busesAvailable: Boolean = false,
    val onToggleBuses: () -> Unit = {},
    /** Fade de volume: abaixa tudo sem parar a música; tocar de novo volta. */
    val volumeFadeActive: Boolean = false,
    val volumeFadeAvailable: Boolean = false,
    val onVolumeFade: () -> Unit = {},
) {
    companion object {
        val None = MasterControls(
            loopActive = false,
            loopAvailable = false,
            onLoop = {},
            metronomeActive = false,
            metronomeAvailable = false,
            onToggleMetronome = {},
            continueActive = false,
            continueAvailable = false,
            onContinue = {},
        )
    }
}

/** Volume (ganho, 0 a +6 dB) e mudo do metrônomo, para a faixa dele no mixer. */
class MetronomeStrip(
    val volume: Float,
    val muted: Boolean,
    val onPreview: (Float) -> Unit,
    val onCommit: (Float) -> Unit,
    val onToggleMute: () -> Unit,
    /** Panorama (R/L): -1 esquerda, 0 centro, 1 direita. */
    val pan: Float = 0f,
    val onPanPreview: (Float) -> Unit = {},
    val onPanCommit: (Float) -> Unit = {},
)


private val MuteColor = StageColors.Mute
private val SoloColor = StageColors.Solo
private val StripWidth = 96.dp
private val ToggleHeight = 36.dp
private val TransposeHeight = 24.dp
/** Cor do "SEM TOM": a mesma laranja do voltar ao início. */
private val TransposeOffColor = StageColors.TransportReturn

/**
 * Área D (Etapa 3.10): uma coluna por faixa da música atual com fader, mudo (M) e solo (S), e o
 * Master à direita. Faixas que o motor não toca (não WAV ou ilegíveis) aparecem desativadas.
 */
@Composable
fun TracksPanel(
    song: MultitrackSession?,
    masterFader: Float,
    actions: MixerActions,
    modifier: Modifier = Modifier,
    masterControls: MasterControls = MasterControls.None,
    meters: MeterLevels = MeterLevels.Silent,
) {
    Row(modifier.padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (song == null || song.tracks.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.CenterStart) {
                Text(
                    text = stringResource(if (song == null) R.string.performance_no_song else R.string.tracks_panel_empty),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(8.dp),
                )
            }
        } else {
            // Caladas pela regra de mudo e solo (com buses, o do bus também conta).
            val audible = MixMath.audibleTracks(song.tracks, song.buses)
            val showBuses = masterControls.busesActive && song.buses.isNotEmpty()
            LazyRow(
                modifier = Modifier.weight(1f).fillMaxHeight(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(end = 8.dp),
            ) {
                val metronome = masterControls.metronomeStrip
                if (masterControls.metronomeActive && metronome != null) {
                    item(key = "metronome") { MetronomeTrackStrip(metronome, masterControls.rlActive) }
                }
                if (showBuses) {
                    // Visão BUSES: um canal por bus, com o maior sinal das faixas dele.
                    val anySolo = song.tracks.any { it.mix.solo } || song.buses.any { it.mix.solo }
                    itemsIndexed(song.buses, key = { _, bus -> "bus-" + bus.id }) { index, bus ->
                        val members = song.tracks.filter { it.busId == bus.id }
                        val silenced = bus.mix.muted || (anySolo && !bus.mix.solo && members.none { it.mix.solo })
                        BusStrip(
                            bus = bus,
                            color = busColor(index),
                            trackCount = members.size,
                            silenced = silenced,
                            actions = actions,
                            peak = members.maxOfOrNull { meters.tracks[it.id] ?: 0f } ?: 0f,
                        )
                    }
                } else {
                    itemsIndexed(song.tracks, key = { _, track -> track.id }) { _, track ->
                        val busIndex = song.buses.indexOfFirst { it.id == track.busId }
                        TrackStrip(
                            track, track.id !in audible, actions, meters.tracks[track.id] ?: 0f, masterControls.rlActive,
                            bus = song.buses.getOrNull(busIndex), busColor = if (busIndex >= 0) busColor(busIndex) else null,
                        )
                    }
                }
            }
        }
        // Divisória entre as faixas e o painel do Master, como na referência.
        Box(Modifier.width(1.dp).fillMaxHeight().background(MaterialTheme.colorScheme.outlineVariant))
        MasterButtons(masterControls)
        MasterStrip(masterFader, actions, meters.master)
    }
}

@Composable
private fun MasterButtons(controls: MasterControls) {
    Column(
        // Seis botões: rola se a altura não couber.
        Modifier.fillMaxHeight().verticalScroll(rememberScrollState()).padding(vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        MasterButton(
            active = controls.loopActive,
            enabled = controls.loopAvailable || controls.loopActive,
            description = stringResource(R.string.master_loop_description),
            onClick = controls.onLoop,
        ) { tint -> Icon(LoopIcon, contentDescription = null, tint = tint, modifier = Modifier.size(28.dp)) }
        MasterButton(
            active = controls.volumeFadeActive,
            enabled = controls.volumeFadeAvailable || controls.volumeFadeActive,
            description = stringResource(R.string.master_volume_fade_description),
            onClick = controls.onVolumeFade,
            activeColor = StageColors.FadeYellow,
        ) { tint -> Icon(FadeRampIcon, contentDescription = null, tint = tint, modifier = Modifier.size(26.dp)) }
        MasterButton(
            active = controls.metronomeActive,
            enabled = controls.metronomeAvailable,
            description = stringResource(R.string.metronome_button_description),
            onClick = controls.onToggleMetronome,
            onLongClick = controls.onMetronomeMenu,
        ) { tint -> Text("MET", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = tint) }
        MasterButton(
            active = controls.busesActive,
            enabled = controls.busesAvailable,
            description = stringResource(R.string.master_buses_description),
            onClick = controls.onToggleBuses,
        ) { tint -> Text("BUS", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = tint) }
        MasterButton(
            active = controls.rlActive,
            enabled = true,
            description = "Controles L/R do Mixer",
            onClick = controls.onToggleRl,
        ) { tint -> Text("R/L", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = tint) }
        MasterButton(
            active = controls.continueActive,
            enabled = controls.continueAvailable,
            description = stringResource(R.string.master_continue_description),
            onClick = controls.onContinue,
        ) { tint -> Text("∞", style = MaterialTheme.typography.headlineSmall, color = tint) }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MasterButton(
    active: Boolean,
    enabled: Boolean,
    description: String,
    onClick: () -> Unit,
    activeColor: Color = MaterialTheme.colorScheme.primary,
    onLongClick: (() -> Unit)? = null,
    content: @Composable (tint: Color) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val tint = when {
        active -> activeColor
        enabled -> colors.onSurfaceVariant
        else -> colors.onSurfaceVariant.copy(alpha = 0.35f)
    }
    Surface(
        // 50 dp: os seis botões cabem na altura do mixer no tablet deitado, sem rolar.
        modifier = Modifier.size(50.dp).semantics { contentDescription = description },
        shape = StageShapes.Control,
        color = if (active) activeColor.copy(alpha = 0.15f) else colors.surfaceContainerHigh,
        border = BorderStroke(1.dp, if (active) activeColor else colors.outlineVariant),
    ) {
        // Toque (e, quando houver, toque longo) na área toda do botão.
        Box(
            Modifier.fillMaxSize().combinedClickable(enabled = enabled, onClick = onClick, onLongClick = onLongClick),
            contentAlignment = Alignment.Center,
        ) { content(tint) }
    }
}

@Composable
private fun TrackStrip(
    track: SessionTrack,
    /** Calada por mudo ou solo (o fader continua mostrando o volume salvo). */
    silenced: Boolean,
    actions: MixerActions,
    peak: Float,
    showPanControls: Boolean = false,
    /** Bus da faixa (etiqueta na cor dele, embaixo do nome); nulo sem bus. */
    bus: Bus? = null,
    busColor: Color? = null,
) {
    val playable = track.playable && track.validation != TrackValidation.Unreadable
    val name = track.title ?: stringResource(R.string.unknown_file_name)
    // Ordem da referência: S e M em cima, nível, fader longo e o nome embaixo.
    StripSurface {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ToggleButton("S", track.mix.solo, SoloColor, stringResource(R.string.mixer_solo, name), playable) {
                actions.toggleSolo(track.id)
            }
            ToggleButton("M", track.mix.muted, MuteColor, stringResource(R.string.mixer_mute, name), playable) {
                actions.toggleMute(track.id)
            }
        }
        TransposeToggle(track.transposeFixed, name, playable) { actions.toggleTransposeFixed(track.id) }
        AnimatedVisibility(
            visible = showPanControls,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("L", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        text = panLabel(track.mix.pan),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold),
                        color = if (silenced) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
                    )
                    Text("R", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                HorizontalPanSlider(
                    pan = track.mix.pan,
                    accent = if (silenced) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.primary,
                    description = "Panorama de $name: ${panLabel(track.mix.pan)}",
                    onPreview = { actions.previewPan(track.id, it) },
                    onCommit = { actions.commitPan(track.id, it) },
                    onReset = { actions.commitPan(track.id, 0f) },
                    enabled = playable,
                )
            }
        }
        Text(
            text = faderLabel(track.mix.fader),
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
            color = if (silenced) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
        )
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (playable) {
                VerticalFader(
                    position = track.mix.fader,
                    accent = if (silenced) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.primary,
                    description = stringResource(R.string.mixer_fader_description, name, faderLabel(track.mix.fader)),
                    onPreview = { actions.previewTrack(track.id, it) },
                    onCommit = { actions.commitTrack(track.id, it) },
                    onReset = { actions.commitTrack(track.id, FaderCurve.UNITY) },
                )
                // Sinal que chega da faixa, ao lado do fader (Etapa 4.8).
                SignalMeter(peak, stringResource(R.string.meter_description, name))
            } else {
                Icon(
                    Icons.Filled.Warning,
                    contentDescription = stringResource(R.string.mixer_track_unavailable),
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(24.dp),
                )
            }
        }
        Text(
            text = name,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = if (bus != null) 1 else 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        if (bus != null && busColor != null) {
            // Etiqueta do bus: a mesma cor do canal do bus na visão BUSES e no editor.
            Text(
                text = bus.name,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                color = busColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(busColor.copy(alpha = 0.15f), StageShapes.Small)
                    .padding(vertical = 1.dp),
            )
        }
    }
}

/** Canal de um bus (visão BUSES, Etapa 4.11.3): solo, mudo, fader e o maior sinal das faixas dele. */
@Composable
private fun BusStrip(
    bus: Bus,
    color: Color,
    trackCount: Int,
    silenced: Boolean,
    actions: MixerActions,
    peak: Float,
) {
    val accent = if (silenced) MaterialTheme.colorScheme.outline else color
    StripSurface {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ToggleButton("S", bus.mix.solo, SoloColor, stringResource(R.string.mixer_solo, bus.name), true) {
                actions.toggleBusSolo(bus.id)
            }
            ToggleButton("M", bus.mix.muted, MuteColor, stringResource(R.string.mixer_mute, bus.name), true) {
                actions.toggleBusMute(bus.id)
            }
        }
        // Lugar do botão TOM das faixas, para os faders ficarem alinhados.
        Box(Modifier.height(TransposeHeight))
        Text(
            text = faderLabel(bus.mix.fader),
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
            color = accent,
        )
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            VerticalFader(
                position = bus.mix.fader,
                accent = accent,
                description = stringResource(R.string.mixer_fader_description, bus.name, faderLabel(bus.mix.fader)),
                onPreview = { actions.previewBus(bus.id, it) },
                onCommit = { actions.commitBus(bus.id, it) },
                onReset = { actions.commitBus(bus.id, FaderCurve.UNITY) },
            )
            SignalMeter(peak, stringResource(R.string.meter_description, bus.name))
        }
        Text(
            text = bus.name,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            text = pluralStringResource(R.plurals.bus_track_count, trackCount, trackCount),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Faixa do metrônomo (só com o MET ligado): fader de volume e mudo, como uma faixa da música. */
@Composable
private fun MetronomeTrackStrip(strip: MetronomeStrip, showPanControls: Boolean = false) {
    val name = stringResource(R.string.metronome_title)
    val position = FaderCurve.fromGain(strip.volume)
    val accent = if (strip.muted) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.tertiary
    StripSurface(highlight = true) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ToggleButton("M", strip.muted, MuteColor, stringResource(R.string.mixer_mute, name), true, strip.onToggleMute)
        }
        // O metrônomo nunca é transposto: só o lugar do botão TOM.
        Box(Modifier.height(TransposeHeight))
        // R/L como nas faixas (Master → R/L).
        AnimatedVisibility(
            visible = showPanControls,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("L", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        text = panLabel(strip.pan),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold),
                        color = accent,
                    )
                    Text("R", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                HorizontalPanSlider(
                    pan = strip.pan,
                    accent = accent,
                    description = "Panorama de $name: ${panLabel(strip.pan)}",
                    onPreview = strip.onPanPreview,
                    onCommit = strip.onPanCommit,
                    onReset = { strip.onPanCommit(0f) },
                )
            }
        }
        Text(
            text = faderLabel(position),
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
            color = accent,
        )
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            VerticalFader(
                position = position,
                accent = accent,
                description = stringResource(R.string.mixer_fader_description, name, faderLabel(position)),
                onPreview = { strip.onPreview(FaderCurve.toGain(it)) },
                onCommit = { strip.onCommit(FaderCurve.toGain(it)) },
                onReset = { strip.onCommit(1f) },
            )
        }
        Text(
            text = name,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.tertiary,
            maxLines = 2,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun MasterStrip(masterFader: Float, actions: MixerActions, peak: Float) {
    val label = stringResource(R.string.mixer_master)
    StripSurface(highlight = true) {
        // Mesma altura do bloco S/M + TOM das faixas (4 dp entre eles), para os faders ficarem alinhados.
        Box(Modifier.height(ToggleHeight + 4.dp + TransposeHeight))
        Text(
            text = faderLabel(masterFader),
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
            color = MaterialTheme.colorScheme.primary,
        )
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            VerticalFader(
                position = masterFader,
                accent = MaterialTheme.colorScheme.primary,
                description = stringResource(R.string.mixer_fader_description, label, faderLabel(masterFader)),
                onPreview = actions.previewMaster,
                onCommit = actions.commitMaster,
                onReset = { actions.commitMaster(FaderCurve.UNITY) },
            )
            SignalMeter(peak, stringResource(R.string.meter_description, label))
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun StripSurface(highlight: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    // Colunas abertas, sem caixa, como na referência (Etapa 4.7); só o Master tem fundo.
    Surface(
        modifier = Modifier.width(StripWidth).fillMaxHeight(),
        shape = StageShapes.Control,
        color = if (highlight) MaterialTheme.colorScheme.surfaceContainer else Color.Transparent,
    ) {
        Column(
            Modifier.padding(horizontal = 6.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) { content() }
    }
}

/** TOM (segue o tom da música) ou SEM TOM (laranja: a faixa não é transposta). */
@Composable
private fun TransposeToggle(fixed: Boolean, name: String, enabled: Boolean, onClick: () -> Unit) {
    val description = stringResource(
        if (fixed) R.string.mixer_transpose_off_description else R.string.mixer_transpose_on_description,
        name,
    )
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .size(width = 78.dp, height = TransposeHeight)
            .semantics { contentDescription = description },
        shape = StageShapes.Small,
        color = if (fixed) TransposeOffColor else MaterialTheme.colorScheme.surfaceContainerHighest,
        contentColor = if (fixed) StageColors.OnColored else MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = stringResource(if (fixed) R.string.mixer_transpose_off else R.string.mixer_transpose),
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
            )
        }
    }
}

@Composable
private fun ToggleButton(label: String, on: Boolean, color: Color, description: String, enabled: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .size(width = 36.dp, height = ToggleHeight)
            .semantics { contentDescription = description },
        shape = StageShapes.Small,
        color = if (on) color else MaterialTheme.colorScheme.surfaceContainerHighest,
        contentColor = if (on) StageColors.OnColored else MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(text = label, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold))
        }
    }
}
