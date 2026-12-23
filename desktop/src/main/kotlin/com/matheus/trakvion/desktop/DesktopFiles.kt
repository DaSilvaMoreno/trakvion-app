package com.matheus.trakvion.desktop

import com.matheus.trakvion.audio.AudioFormat
import com.matheus.trakvion.audio.AudioSourceReader
import com.matheus.trakvion.audio.ProbeResult
import com.matheus.trakvion.audio.SourceInspection
import com.matheus.trakvion.audio.wav.ByteReader
import com.matheus.trakvion.audio.wav.WavParseResult
import com.matheus.trakvion.audio.wav.WavParser
import com.matheus.trakvion.playback.AudioSourceOpener
import com.matheus.trakvion.playback.MemoryBudget
import com.matheus.trakvion.playback.OpenedAudioSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URI
import java.nio.ByteBuffer
import java.nio.file.Files

/** Sistema em que a versão de PC está rodando. */
object DesktopPlatform {
    val isMac: Boolean = System.getProperty("os.name").orEmpty().startsWith("Mac", ignoreCase = true)
    val name: String = if (isMac) "Mac" else "Windows"
}

/** Funções JNI só da versão de PC (desktop/native/desktop_jni.cpp: trakvion.dll ou libtrakvion.dylib). */
internal object DesktopNative {
    init {
        System.loadLibrary("trakvion")
    }

    @JvmStatic external fun nativeOpenFile(path: String): Int
    @JvmStatic external fun nativeCloseFile(fd: Int)
    @JvmStatic external fun nativeOutputNames(): Array<String>?
    /** Drivers ASIO instalados (Windows; vazio no Mac). Id da saída = [ASIO_FIRST_ID] + índice. */
    @JvmStatic external fun nativeAsioDriverNames(): Array<String>?
    /** Painel do driver ASIO (no ASIO4ALL: placa usada e buffer). */
    @JvmStatic external fun nativeAsioControlPanel(driverIndex: Int)
    /** Para e solta o driver ASIO (o app vai fechar). */
    @JvmStatic external fun nativeAsioShutdown()
    /** Mesmo valor de asiohost::kFirstId (desktop/native/asio/asio_host.h). */
    const val ASIO_FIRST_ID = 1000
}

/** No PC as faixas são guardadas como URI de arquivo ("file:/C:/..."), como as cópias do Android. */
fun fileOf(uri: String): File? = runCatching { File(URI(uri)) }.getOrNull()

fun uriOf(file: File): String = file.toURI().toString()

/** Arquivos escolhidos no PC: não há permissão a manter, só o caminho. */
class DesktopAudioSourceReader : AudioSourceReader {
    override suspend fun inspect(uri: String): SourceInspection = withContext(Dispatchers.IO) {
        val file = fileOf(uri)?.takeIf { it.isFile && it.canRead() } ?: return@withContext SourceInspection.Inaccessible
        val mime = runCatching { Files.probeContentType(file.toPath()) }.getOrNull()
        SourceInspection.Found(displayName = file.name, sizeBytes = file.length(), mimeType = mime)
    }

    override suspend fun probe(uri: String): ProbeResult = withContext(Dispatchers.IO) {
        val file = fileOf(uri)?.takeIf { it.isFile } ?: return@withContext ProbeResult.Unreadable
        when (AudioFormat.detect(file.name, null)) {
            AudioFormat.WAV -> {
                val parsed = RandomAccessFile(file, "r").use { raf -> WavParser.parse(raf.byteReader(), raf.length()) }
                when (parsed) {
                    is WavParseResult.Success -> ProbeResult.Decodable(
                        codecMime = "audio/raw",
                        durationMs = parsed.info.frameCount * 1000 / parsed.info.sampleRate.coerceAtLeast(1),
                        sampleRateHz = parsed.info.sampleRate,
                        channelCount = parsed.info.channels,
                    )
                    is WavParseResult.Failure -> ProbeResult.NoDecoder("audio/wav")
                }
            }
            // O MP3 é lido pelo motor (minimp3), tocado direto.
            AudioFormat.MP3 -> ProbeResult.Decodable("audio/mpeg", null, null, null)
            // FLAC, OGG, M4A e AAC ainda não têm decodificador na versão Windows.
            else -> ProbeResult.NoDecoder(null)
        }
    }

    override fun persistReadAccess(uri: String): Boolean = true
    override fun releaseReadAccess(uri: String) = Unit
    override fun releaseReadAccessExcept(keep: Set<String>) = Unit
}

private fun RandomAccessFile.byteReader() = ByteReader { offset, length ->
    try {
        val buffer = ByteBuffer.allocate(length)
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, offset + buffer.position()) < 0) break
        }
        buffer.array().copyOf(buffer.position())
    } catch (_: IOException) {
        null
    }
}

/** Abre o arquivo duas vezes: o Kotlin lê o cabeçalho e o motor recebe um descritor próprio. */
class FileAudioSourceOpener : AudioSourceOpener {
    override fun open(uri: String): OpenedAudioSource? {
        val file = fileOf(uri)?.takeIf { it.isFile } ?: return null
        val raf = try {
            RandomAccessFile(file, "r")
        } catch (_: IOException) {
            return null
        }
        val fd = DesktopNative.nativeOpenFile(file.absolutePath)
        if (fd < 0) {
            raf.close()
            return null
        }
        return object : OpenedAudioSource {
            override val sizeBytes: Long = raf.length()
            override val nativeFd: Int = fd
            override val reader = raf.byteReader()
            override fun close() {
                runCatching { raf.close() }
                DesktopNative.nativeCloseFile(fd)
            }
        }
    }
}

/** No PC a memória é bem maior que no tablet: usa até metade do que a JVM vê livre no sistema, até 3 GB. */
class DesktopMemoryBudget : MemoryBudget {
    override fun availableBytes(): Long {
        val os = java.lang.management.ManagementFactory.getOperatingSystemMXBean()
        val free = (os as? com.sun.management.OperatingSystemMXBean)?.freeMemorySize ?: (1L shl 30)
        return minOf(free / 2, 3L shl 30)
    }
}
