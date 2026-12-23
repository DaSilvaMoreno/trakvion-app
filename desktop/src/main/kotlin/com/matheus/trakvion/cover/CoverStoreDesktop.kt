package com.matheus.trakvion.cover

import com.matheus.trakvion.desktop.fileOf
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import javax.imageio.ImageIO
import kotlin.math.max

/**
 * Versão Windows das capas dos cards (mesma API do Android): a imagem escolhida é reduzida e
 * guardada como JPEG na pasta do app; a setlist guarda só o nome do arquivo.
 */
class CoverStore(val dir: File) {

    /** Lê e guarda a imagem do arquivo [uri]; devolve o nome do arquivo, ou nulo. Bloqueia (E/S). */
    fun import(uri: String): String? {
        val file = fileOf(uri) ?: return null
        val image = try {
            ImageIO.read(file)
        } catch (_: IOException) {
            null
        } ?: return null
        return save(image)
    }

    /** Guarda uma imagem já baixada (capa automática); devolve o nome do arquivo ou nulo. Bloqueia (E/S). */
    fun importBytes(bytes: ByteArray): String? {
        val image = try {
            ImageIO.read(ByteArrayInputStream(bytes))
        } catch (_: IOException) {
            null
        } ?: return null
        return save(image)
    }

    private fun save(source: BufferedImage): String? {
        if (!dir.isDirectory && !dir.mkdirs()) return null
        val scale = minOf(1.0, MAX_SIDE_PX.toDouble() / max(source.width, source.height))
        val width = (source.width * scale).toInt().coerceAtLeast(1)
        val height = (source.height * scale).toInt().coerceAtLeast(1)
        val scaled = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        scaled.createGraphics().apply {
            setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            drawImage(source, 0, 0, width, height, null)
            dispose()
        }
        val name = "${UUID.randomUUID()}.jpg"
        val file = File(dir, name)
        return try {
            if (!ImageIO.write(scaled, "jpg", file)) throw IOException("jpg")
            name
        } catch (_: IOException) {
            file.delete()
            null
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

    private fun isOwnName(name: String) = name.isNotEmpty() && '/' !in name && '\\' !in name && name != "." && name != ".."

    private companion object {
        const val MAX_SIDE_PX = 512
    }
}
