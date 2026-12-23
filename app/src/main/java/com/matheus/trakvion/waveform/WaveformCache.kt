package com.matheus.trakvion.waveform

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * Picos já calculados, um arquivo por fonte em `files/waveforms`. O nome vem do URI; dentro fica a
 * impressão digital do arquivo (tamanho + data de modificação): se o arquivo mudou, o cache não vale
 * e a forma de onda é refeita. Arquivo ilegível ou de outra versão é apagado.
 */
class WaveformCache(private val directory: File) {

    fun read(uri: String, fingerprint: String): ByteArray? {
        val file = fileFor(uri)
        if (!file.exists()) return null
        return try {
            DataInputStream(file.inputStream().buffered()).use { input ->
                require(input.readInt() == MAGIC)
                require(input.readInt() == VERSION)
                require(input.readInt() == WAVEFORM_BUCKET_MS)
                if (input.readUTF() != fingerprint) return null  // Arquivo de áudio mudou: refazer.
                val size = input.readInt()
                require(size in 0..MAX_PEAKS)
                ByteArray(size).also { input.readFully(it) }
            }
        } catch (e: IOException) {
            file.delete()
            null
        } catch (e: IllegalArgumentException) {
            file.delete()
            null
        }
    }

    /** Grava de forma atômica (temporário + troca). Falha de disco só faz a forma de onda ser refeita depois. */
    fun write(uri: String, fingerprint: String, peaks: ByteArray) {
        if (!directory.exists() && !directory.mkdirs()) throw IOException("não foi possível criar $directory")
        val bytes = ByteArrayOutputStream(peaks.size + 128).also { buffer ->
            DataOutputStream(buffer).use { out ->
                out.writeInt(MAGIC)
                out.writeInt(VERSION)
                out.writeInt(WAVEFORM_BUCKET_MS)
                out.writeUTF(fingerprint)
                out.writeInt(peaks.size)
                out.write(peaks)
            }
        }.toByteArray()
        val target = fileFor(uri)
        val temp = File(directory, target.name + ".tmp")
        FileOutputStream(temp).use { it.write(bytes) }
        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /** Apaga o cache de arquivos que nenhuma música usa mais. */
    fun retain(uris: Set<String>) {
        val keep = uris.mapTo(mutableSetOf()) { fileFor(it).name }
        directory.listFiles()?.forEach { if (it.name !in keep) it.delete() }
    }

    internal fun fileFor(uri: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(uri.toByteArray(Charsets.UTF_8))
        return File(directory, digest.take(16).joinToString("") { "%02x".format(it) } + ".wf")
    }

    private companion object {
        const val MAGIC = 0x544B5746  // "TKWF"
        const val VERSION = 1
        const val MAX_PEAKS = 4_000_000
    }
}
