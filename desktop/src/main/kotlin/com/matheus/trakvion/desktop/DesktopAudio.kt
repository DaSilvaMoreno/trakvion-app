package com.matheus.trakvion.desktop

import com.matheus.trakvion.audio.AudioFormat
import com.matheus.trakvion.audio.output.AudioOutputChange
import com.matheus.trakvion.audio.output.AudioOutputInfo
import com.matheus.trakvion.audio.output.AudioOutputKind
import com.matheus.trakvion.audio.wav.PcmEncoding
import com.matheus.trakvion.audio.wav.WavError
import com.matheus.trakvion.audio.wav.WavInfo
import com.matheus.trakvion.audio.wav.WavParseResult
import com.matheus.trakvion.audio.wav.WavParser
import com.matheus.trakvion.playback.AudioSourceOpener
import com.matheus.trakvion.playback.DirectDecode
import com.matheus.trakvion.playback.DirectTrackDecoder
import com.matheus.trakvion.playback.MemoryBudget
import com.matheus.trakvion.playback.Mp3AudioSource
import com.matheus.trakvion.playback.NativeBridge
import com.matheus.trakvion.playback.NativeStatus
import com.matheus.trakvion.waveform.PeakJob
import com.matheus.trakvion.waveform.PeakOpenResult
import com.matheus.trakvion.waveform.PeakSource
import com.matheus.trakvion.waveform.UnavailableReason
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/** Códigos de erro do lado nativo (e o zero); um ponteiro válido fica fora disso. */
private val StatusRange = -1000L..0L

/** MP3 tocado direto pelo motor (minimp3). Os outros formatos ainda não têm decodificador no PC. */
class DesktopDirectTrackDecoder(private val opener: AudioSourceOpener) : DirectTrackDecoder {
    override suspend fun decode(uri: String, format: AudioFormat, memoryBudget: MemoryBudget): DirectDecode {
        if (format != AudioFormat.MP3) return DirectDecode.Failed("${format.label} ainda não toca na versão Windows")
        val file = opener.open(uri) ?: return DirectDecode.Failed("não abriu o arquivo")
        val handle = try {
            NativeBridge.nativeMp3Open(file.nativeFd, file.sizeBytes)
        } finally {
            file.close()  // O motor ficou com uma cópia própria do descritor.
        }
        if (handle in StatusRange) return DirectDecode.Failed("MP3 inválido ou ilegível ($handle)")
        val info = LongArray(3).also { NativeBridge.nativeMp3Info(handle, it) }
        val rate = info[0].toInt()
        val channels = info[1].toInt()
        val frames = info[2]
        return DirectDecode.Ready(
            Mp3AudioSource(handle, frames * channels * 2),
            WavInfo(
                encoding = PcmEncoding.SIGNED_16,
                channels = channels,
                sampleRate = rate,
                blockAlign = channels * 2,
                dataOffset = 0,
                dataBytes = frames * channels * 2,
                frameCount = frames,
                truncated = false,
            ),
        )
    }
}

/** Picos das faixas (WAV e MP3) pelo mesmo extrator em C++ do Android. */
class DesktopPeakSource(private val opener: AudioSourceOpener) : PeakSource {
    override fun fingerprint(uri: String): String? {
        val file = fileOf(uri)?.takeIf { it.isFile } ?: return null
        return "${file.length()}:${file.lastModified()}"
    }

    override fun open(uri: String): PeakOpenResult {
        val source = opener.open(uri) ?: return PeakOpenResult.Unavailable(UnavailableReason.Unreadable)
        try {
            val wav = when (val parsed = WavParser.parse(source.reader, source.sizeBytes)) {
                is WavParseResult.Failure -> {
                    if (parsed.error == WavError.NotRiff || parsed.error == WavError.NotWave) {
                        val mp3 = NativeBridge.nativePeaksOpenMp3(source.nativeFd, source.sizeBytes)
                        if (mp3 !in StatusRange) return PeakOpenResult.Opened(NativePeakJob(mp3))
                    }
                    return PeakOpenResult.Unavailable(UnavailableReason.InvalidWav)
                }
                is WavParseResult.Success -> parsed.info
            }
            val handle = NativeBridge.nativePeaksOpen(
                source.nativeFd, wav.dataOffset, wav.dataBytes, wav.encoding.nativeCode, wav.channels, wav.sampleRate,
            )
            return when {
                handle !in StatusRange -> PeakOpenResult.Opened(NativePeakJob(handle))
                handle == NativeStatus.UNSUPPORTED.toLong() || handle == NativeStatus.INVALID.toLong() ->
                    PeakOpenResult.Unavailable(UnavailableReason.InvalidWav)
                else -> PeakOpenResult.Unavailable(UnavailableReason.Unreadable)
            }
        } finally {
            source.close()
        }
    }

    private class NativePeakJob(private var handle: Long) : PeakJob {
        override val totalBuckets: Long get() = NativeBridge.nativePeaksTotal(handle)
        override val doneBuckets: Long get() = NativeBridge.nativePeaksDone(handle)
        override fun step(maxBuckets: Int) = NativeBridge.nativePeaksStep(handle, maxBuckets)
        override fun result(): ByteArray = NativeBridge.nativePeaksResult(handle)
        override fun close() {
            if (handle != 0L) {
                NativeBridge.nativePeaksClose(handle)
                handle = 0L
            }
        }
    }
}

/**
 * Saídas de áudio do Windows (id = 1 + posição na lista do WASAPI) e, depois delas, os drivers
 * ASIO instalados (id = 1000 + posição, como ASIO4ALL ou o da placa). A lista é relida ao abrir o
 * menu de saídas ([refresh]); placas plugadas ou tiradas aparecem como aviso.
 */
class DesktopOutputDirectory {
    private val _outputs = MutableStateFlow(read())
    val outputs: StateFlow<List<AudioOutputInfo>> = _outputs.asStateFlow()

    private val _changes = MutableSharedFlow<AudioOutputChange>(extraBufferCapacity = 8)
    val changes: SharedFlow<AudioOutputChange> = _changes.asSharedFlow()

    fun refresh() {
        val before = _outputs.value
        val now = read()
        _outputs.value = now
        now.filter { output -> before.none { it.name == output.name } }.forEach { _changes.tryEmit(AudioOutputChange.Connected(it)) }
        before.filter { output -> now.none { it.name == output.name } }.forEach { _changes.tryEmit(AudioOutputChange.Disconnected(it)) }
    }

    private fun read(): List<AudioOutputInfo> = system() +
        (DesktopNative.nativeAsioDriverNames() ?: emptyArray()).mapIndexed { index, name ->
            AudioOutputInfo(
                id = DesktopNative.ASIO_FIRST_ID + index,
                name = "ASIO · $name",
                kind = AudioOutputKind.Asio,
                channelCounts = emptyList(),
                sampleRates = emptyList(),
            )
        }

    private fun system(): List<AudioOutputInfo> =
        (DesktopNative.nativeOutputNames() ?: emptyArray()).mapIndexed { index, name ->
            val lower = name.lowercase()
            val kind = when {
                "usb" in lower -> AudioOutputKind.Usb
                "hdmi" in lower || "display" in lower -> AudioOutputKind.Hdmi
                "bluetooth" in lower || "hands-free" in lower -> AudioOutputKind.Bluetooth
                "fone" in lower || "headphone" in lower || "headset" in lower -> AudioOutputKind.Wired
                "alto-falante" in lower || "speaker" in lower -> AudioOutputKind.Speaker
                else -> AudioOutputKind.Other
            }
            AudioOutputInfo(id = index + 1, name = name, kind = kind, channelCounts = emptyList(), sampleRates = emptyList())
        }
}
