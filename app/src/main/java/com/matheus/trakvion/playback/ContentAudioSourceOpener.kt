package com.matheus.trakvion.playback

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.Process
import com.matheus.trakvion.audio.wav.ByteReader
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer

class ContentAudioSourceOpener(context: Context) : AudioSourceOpener {
    private val contentResolver = context.applicationContext.contentResolver

    override fun open(uri: String): OpenedAudioSource? {
        val parsed = Uri.parse(uri)
        val descriptor = try {
            // Cópia convertida (Etapa 4.19): arquivo do próprio app, aberto direto.
            if (parsed.scheme == "file") ParcelFileDescriptor.open(java.io.File(parsed.path ?: return null), ParcelFileDescriptor.MODE_READ_ONLY)
            else contentResolver.openFileDescriptor(parsed, "r")
        } catch (_: FileNotFoundException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } ?: return null
        return DescriptorSource(descriptor)
    }

    private class DescriptorSource(private val descriptor: ParcelFileDescriptor) : OpenedAudioSource {
        private val stream = FileInputStream(descriptor.fileDescriptor)
        private val channel = stream.channel

        override val sizeBytes: Long =
            descriptor.statSize.takeIf { it >= 0 } ?: runCatching { channel.size() }.getOrDefault(0L)

        override val nativeFd: Int get() = descriptor.fd

        override val reader = ByteReader { offset, length ->
            try {
                val buffer = ByteBuffer.allocate(length)
                while (buffer.hasRemaining()) {
                    // Leitura posicional: não altera a posição do descritor usado pelo motor nativo.
                    if (channel.read(buffer, offset + buffer.position()) < 0) break
                }
                buffer.array().copyOf(buffer.position())
            } catch (_: IOException) {
                null
            }
        }

        override fun close() {
            runCatching { stream.close() }
            runCatching { descriptor.close() }
        }
    }
}

/**
 * Usa no máximo 60% da memória livre informada pelo sistema. Em processos de 32 bits o espaço
 * de endereçamento também limita blocos grandes, então o teto é menor.
 */
class SystemMemoryBudget(context: Context) : MemoryBudget {
    private val activityManager = context.getSystemService(ActivityManager::class.java)

    override fun availableBytes(): Long {
        val info = ActivityManager.MemoryInfo().also { activityManager.getMemoryInfo(it) }
        val free = (info.availMem - info.threshold).coerceAtLeast(0)
        val cap = if (Process.is64Bit()) 3L shl 30 else 1L shl 30
        return minOf(free * 6 / 10, cap)
    }
}
