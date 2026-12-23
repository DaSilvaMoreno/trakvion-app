package com.matheus.trakvion.audio

import android.content.Context
import android.content.Intent
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Leitura de documentos escolhidos pelo Storage Access Framework.
 *
 * Nenhum arquivo é copiado: o app guarda o URI e, quando o provedor permite, uma permissão de
 * leitura persistente. A verificação de decodificação usa [MediaExtractor] para encontrar o fluxo
 * de áudio e [MediaCodecList] para confirmar que existe um decodificador para ele — sem
 * decodificar nem reproduzir o áudio.
 */
class AndroidAudioSourceReader(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : AudioSourceReader {

    private val appContext = context.applicationContext
    private val contentResolver = appContext.contentResolver
    private val codecList by lazy { MediaCodecList(MediaCodecList.REGULAR_CODECS) }

    override suspend fun inspect(uri: String): SourceInspection = withContext(ioDispatcher) {
        try {
            val parsed = Uri.parse(uri)
            val mimeType = contentResolver.getType(parsed)
            var name: String? = null
            var size: Long? = null
            contentResolver.query(
                parsed,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0 && !cursor.isNull(nameIndex)) name = cursor.getString(nameIndex)
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
                }
            }
            SourceInspection.Found(displayName = name, sizeBytes = size, mimeType = mimeType)
        } catch (_: SecurityException) {
            SourceInspection.Inaccessible
        } catch (_: IllegalArgumentException) {
            SourceInspection.Inaccessible
        } catch (_: IllegalStateException) {
            SourceInspection.Inaccessible
        }
    }

    override suspend fun probe(uri: String): ProbeResult = withContext(ioDispatcher) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(appContext, Uri.parse(uri), null)
            val audioFormat = (0 until extractor.trackCount)
                .map { extractor.getTrackFormat(it) }
                .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                ?: return@withContext ProbeResult.NoDecoder(codecMime = null)

            val codecMime = audioFormat.getString(MediaFormat.KEY_MIME)!!
            if (codecList.findDecoderForFormat(audioFormat) == null) {
                return@withContext ProbeResult.NoDecoder(codecMime)
            }
            ProbeResult.Decodable(
                codecMime = codecMime,
                durationMs = audioFormat.longOrNull(MediaFormat.KEY_DURATION)?.takeIf { it > 0 }?.div(1000),
                sampleRateHz = audioFormat.intOrNull(MediaFormat.KEY_SAMPLE_RATE),
                channelCount = audioFormat.intOrNull(MediaFormat.KEY_CHANNEL_COUNT),
            )
        } catch (_: IOException) {
            ProbeResult.Unreadable
        } catch (_: SecurityException) {
            ProbeResult.Unreadable
        } catch (_: IllegalArgumentException) {
            ProbeResult.Unreadable
        } catch (_: IllegalStateException) {
            ProbeResult.Unreadable
        } finally {
            extractor.release()
        }
    }

    override fun persistReadAccess(uri: String): Boolean = try {
        contentResolver.takePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        true
    } catch (_: SecurityException) {
        false
    }

    override fun releaseReadAccess(uri: String) {
        try {
            contentResolver.releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            // A permissão já não existia.
        }
    }

    override fun releaseReadAccessExcept(keep: Set<String>) {
        contentResolver.persistedUriPermissions
            .filter { it.isReadPermission && it.uri.toString() !in keep }
            .forEach { releaseReadAccess(it.uri.toString()) }
    }
}

private fun MediaFormat.intOrNull(key: String): Int? = if (containsKey(key)) getInteger(key) else null

private fun MediaFormat.longOrNull(key: String): Long? = if (containsKey(key)) getLong(key) else null
