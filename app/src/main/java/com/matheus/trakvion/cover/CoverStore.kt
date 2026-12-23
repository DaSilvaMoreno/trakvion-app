package com.matheus.trakvion.cover

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.math.max

/**
 * Capas dos cards (Etapa 4.10). A foto escolhida no seletor do sistema é lida uma vez, reduzida e
 * guardada como JPEG na pasta privada do app: nada de permissão de armazenamento, e a capa continua
 * valendo mesmo que a foto original seja apagada ou movida. A setlist guarda só o nome do arquivo.
 * Cada importação gera um nome novo, então a tela nunca mostra uma versão antiga em cache.
 */
class CoverStore(val dir: File, private val resolver: ContentResolver) {

    /** Lê e guarda a imagem; devolve o nome do arquivo, ou nulo se não deu para ler. Bloqueia (E/S). */
    fun import(uri: String): String? {
        val bitmap = try {
            decode(Uri.parse(uri))
        } catch (e: IOException) {
            null
        } catch (e: RuntimeException) {
            null  // Formato que o decodificador recusa, URI sem permissão, imagem corrompida.
        } ?: return null
        return save(bitmap)
    }

    /** Guarda uma imagem já baixada (capa automática); devolve o nome do arquivo ou nulo. Bloqueia (E/S). */
    fun importBytes(bytes: ByteArray): String? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SIDE_PX) sample *= 2
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return null
        return save(bitmap)
    }

    private fun save(bitmap: Bitmap): String? {
        if (!dir.isDirectory && !dir.mkdirs()) return null
        val name = "${UUID.randomUUID()}.jpg"
        val file = File(dir, name)
        return try {
            file.outputStream().use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) throw IOException("compress")
            }
            name
        } catch (e: IOException) {
            file.delete()
            null
        } finally {
            bitmap.recycle()
        }
    }

    fun file(name: String): File = File(dir, name)

    fun delete(name: String?) {
        if (name != null && isOwnName(name)) File(dir, name).delete()
    }

    /** Apaga as capas que nenhuma música usa mais (música removida, capa trocada). */
    fun deleteAllExcept(inUse: Set<String>) {
        dir.listFiles()?.forEach { if (it.name !in inUse) it.delete() }
    }

    private fun decode(uri: Uri): Bitmap? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // ImageDecoder já aplica a rotação da câmera (EXIF) e reduz na leitura.
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
                val size = info.size
                val scale = MAX_SIDE_PX.toFloat() / max(size.width, size.height)
                if (scale < 1f) decoder.setTargetSize((size.width * scale).toInt().coerceAtLeast(1), (size.height * scale).toInt().coerceAtLeast(1))
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SIDE_PX) sample *= 2
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
        }

    /** Só nomes gerados aqui (nada de caminhos vindos de fora). */
    private fun isOwnName(name: String) = name.isNotEmpty() && '/' !in name && '\\' !in name && name != "." && name != ".."

    private companion object {
        /** Maior lado guardado: sobra para o card (≈ 184 dp) em telas densas, sem pesar na memória. */
        const val MAX_SIDE_PX = 512
        const val JPEG_QUALITY = 85
    }
}
