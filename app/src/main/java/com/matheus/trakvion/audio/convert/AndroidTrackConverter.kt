package com.matheus.trakvion.audio.convert

import android.content.Context
import android.net.Uri
import java.io.File

/** Cópias em `files/converted/<faixa>.wav`, convertidas por [AudioConverter]. */
class AndroidTrackConverter(context: Context) : TrackConverter {
    private val converter = AudioConverter(context)
    private val dir = File(context.filesDir, "converted")

    override suspend fun convert(trackId: String, sourceUri: String, onProgress: (Float) -> Unit): TrackConversion =
        when (val result = converter.convert(sourceUri, File(dir, "$trackId.wav"), onProgress)) {
            is ConversionResult.Done -> TrackConversion.Done(Uri.fromFile(result.file).toString())
            is ConversionResult.NoSpace -> TrackConversion.NoSpace(result.neededBytes)
            is ConversionResult.Failed -> TrackConversion.Failed(result.reason)
        }

    override fun exists(convertedUri: String): Boolean = fileOf(convertedUri)?.isFile == true

    override fun delete(convertedUri: String) {
        fileOf(convertedUri)?.delete()
    }

    override fun sizeOf(convertedUri: String): Long? = fileOf(convertedUri)?.takeIf { it.isFile }?.length()

    override fun retainOnly(keep: Set<String>) {
        dir.listFiles()?.forEach { file ->
            if (Uri.fromFile(file).toString() !in keep) file.delete()
        }
    }

    /** Só arquivos da pasta de cópias (nunca apaga outra coisa). */
    private fun fileOf(convertedUri: String): File? {
        val path = Uri.parse(convertedUri).path ?: return null
        val file = File(path)
        return file.takeIf { it.parentFile?.canonicalPath == dir.canonicalPath }
    }
}
