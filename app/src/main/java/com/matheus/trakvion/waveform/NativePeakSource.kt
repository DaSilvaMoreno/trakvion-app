package com.matheus.trakvion.waveform

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.Log
import com.matheus.trakvion.audio.wav.WavError
import com.matheus.trakvion.audio.wav.WavParseResult
import com.matheus.trakvion.audio.wav.WavParser
import com.matheus.trakvion.playback.AudioSourceOpener
import com.matheus.trakvion.playback.NativeBridge
import com.matheus.trakvion.playback.NativeStatus

/** Lê o cabeçalho WAV em Kotlin e extrai os picos em C++ (PeakExtractor), fora do motor de reprodução. */
class NativePeakSource(context: Context, private val opener: AudioSourceOpener) : PeakSource {
    private val appContext = context.applicationContext
    private val contentResolver = appContext.contentResolver

    override fun fingerprint(uri: String): String? {
        val parsed = Uri.parse(uri)
        // Cópia convertida (Etapa 4.19): arquivo do próprio app, sem provedor de documentos.
        if (parsed.scheme == "file") {
            val file = java.io.File(parsed.path ?: return null)
            if (!file.isFile) Log.w(TAG, "Cópia não encontrada: ${file.path}")
            return if (file.isFile) "${file.length()}:${file.lastModified()}" else null
        }
        val size = query(parsed, OpenableColumns.SIZE) ?: return null
        // Nem todo provedor informa a data de modificação; sem ela vale só o tamanho.
        val modified = query(parsed, DocumentsContract.Document.COLUMN_LAST_MODIFIED) ?: "?"
        return "$size:$modified"
    }

    private fun query(uri: Uri, column: String): String? = try {
        contentResolver.query(uri, arrayOf(column), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
        }
    } catch (_: RuntimeException) {
        null  // Permissão revogada, documento apagado ou coluna desconhecida para o provedor.
    }

    override fun open(uri: String): PeakOpenResult {
        val source = opener.open(uri) ?: return PeakOpenResult.Unavailable(UnavailableReason.Unreadable)
            .also { Log.w(TAG, "Não abriu: $uri") }
        try {
            val wav = when (val parsed = WavParser.parse(source.reader, source.sizeBytes)) {
                is WavParseResult.Failure -> {
                    // Não é WAV: faixa tocada direto. MP3 pelo mesmo decodificador do motor (rápido);
                    // FLAC, OGG e M4A pelo decodificador do Android, aos poucos.
                    if (parsed.error == WavError.NotRiff || parsed.error == WavError.NotWave) {
                        val mp3 = NativeBridge.nativePeaksOpenMp3(source.nativeFd, source.sizeBytes)
                        if (mp3 !in StatusRange) return PeakOpenResult.Opened(NativePeakJob(mp3))
                        DecodedPeakJob.open(appContext, uri)?.let { return PeakOpenResult.Opened(it) }
                    }
                    return PeakOpenResult.Unavailable(UnavailableReason.InvalidWav)
                }
                is WavParseResult.Success -> parsed.info
            }
            val handle = NativeBridge.nativePeaksOpen(
                source.nativeFd, wav.dataOffset, wav.dataBytes, wav.encoding.nativeCode, wav.channels, wav.sampleRate,
            )
            return when {
                // Erro = 0 ou um código pequeno (NativeStatus, até −20). Um ponteiro válido pode vir
                // negativo: no arm64 o Android marca o byte mais alto (visto no celular, Etapa 4.19).
                handle !in StatusRange -> PeakOpenResult.Opened(NativePeakJob(handle))
                handle == NativeStatus.UNSUPPORTED.toLong() || handle == NativeStatus.INVALID.toLong() ->
                    PeakOpenResult.Unavailable(UnavailableReason.InvalidWav)
                else -> PeakOpenResult.Unavailable(UnavailableReason.Unreadable)
                    .also { Log.w(TAG, "Extrator de picos recusou ($handle): $uri") }
            }
        } finally {
            source.close()  // O lado nativo ficou com uma cópia própria do descritor.
        }
    }

    private companion object {
        const val TAG = "TrakvionWaveform"
        /** Códigos de erro do lado nativo (e o zero). */
        val StatusRange = -1000L..0L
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
