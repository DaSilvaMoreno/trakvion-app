package com.matheus.trakvion.audio.convert

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.ByteOrder

/** Resultado de [AudioConverter.convert]. */
sealed interface ConversionResult {
    data class Done(val file: File, val frames: Long, val sampleRate: Int, val channels: Int, val bitsPerSample: Int) : ConversionResult

    /** Não há espaço para a cópia ([neededBytes] estimados). Nada foi gravado. */
    data class NoSpace(val neededBytes: Long) : ConversionResult

    /** O arquivo não pôde ser lido ou decodificado. Nada foi gravado. */
    data class Failed(val reason: String) : ConversionResult
}

/** O que o arquivo declara antes de decodificar. [durationUs] é 0 quando ele não informa. */
data class SourceAudioInfo(val mime: String, val durationUs: Long, val sampleRate: Int, val channels: Int) {
    val lossless: Boolean get() = mime == MediaFormat.MIMETYPE_AUDIO_FLAC
}

/** Resultado de [AudioConverter.decode]. */
sealed interface DecodeResult<out S : PcmSink> {
    /** [sink] já terminado ([PcmSink.finish]); [frames] quadros depois dos cortes. */
    class Done<S : PcmSink>(val sink: S, val frames: Long) : DecodeResult<S>

    /** Parado antes ou durante a decodificação; o destino (se houve) já foi fechado. */
    class Stopped(val result: ConversionResult) : DecodeResult<Nothing>
}

/**
 * Converte uma faixa que não é WAV (MP3, FLAC, OGG/Opus, M4A, AAC) numa cópia WAV para o motor
 * tocar (Etapa 4.19, recomendação A): decodifica com o decodificador do próprio Android
 * ([MediaExtractor] + [MediaCodec]) e grava com [WavWriter]. O arquivo original não é alterado.
 *
 * - Formatos com perda viram 16 bits; sem perda (FLAC), 24 bits (recomendação E).
 * - O atraso e o enchimento do codificador ("encoder-delay"/"encoder-padding", quando o arquivo
 *   informa: MP3 com cabeçalho LAME, M4A) são cortados para a faixa ficar alinhada (recomendação F).
 * - Grava num arquivo temporário e só troca pelo [target] no fim; cancelado ou com erro, apaga.
 *
 * [decode] é o mesmo caminho com outro destino: a faixa tocada direto, sem cópia, decodifica para a
 * memória do motor.
 */
class AudioConverter(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val appContext = context.applicationContext
    private val codecList by lazy { MediaCodecList(MediaCodecList.REGULAR_CODECS) }

    /** [onProgress]: de 0 a 1, chamado na thread de conversão. */
    suspend fun convert(uri: String, target: File, onProgress: (Float) -> Unit = {}): ConversionResult {
        val temp = File(target.parentFile, target.name + ".part")
        var bits = 16
        try {
            val decoded = decode(
                uri,
                onProgress,
                check = { info ->
                    bits = if (info.lossless) 24 else 16
                    val needed = WavWriter.estimatedBytes(info.durationUs / 1000, info.sampleRate, info.channels, bits)
                    target.parentFile?.mkdirs()
                    if (target.parentFile!!.usableSpace < needed + SpaceMargin) ConversionResult.NoSpace(needed) else null
                },
                openSink = { rate, channels, skipStart -> WavWriter(temp, rate, channels, bits, skipStart) },
            )
            val done = when (decoded) {
                is DecodeResult.Stopped -> return decoded.result
                is DecodeResult.Done -> decoded
            }
            if (!temp.renameTo(target)) {
                target.delete()
                if (!temp.renameTo(target)) return ConversionResult.Failed("não deu para salvar a cópia")
            }
            onProgress(1f)
            Log.i(TAG, "Convertido → WAV ${done.sink.sampleRate} Hz ${done.sink.channels} canais $bits bits, ${done.frames} quadros")
            return ConversionResult.Done(target, done.frames, done.sink.sampleRate, done.sink.channels, bits)
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    /**
     * Decodifica [uri] inteiro para o destino aberto por [openSink] (taxa, canais e quadros a cortar
     * do começo) assim que o formato de saída é conhecido. [check] vê o que o arquivo declara antes
     * de decodificar e pode recusar (devolvendo o motivo). O destino é sempre fechado.
     */
    suspend fun <S : PcmSink> decode(
        uri: String,
        onProgress: (Float) -> Unit,
        check: (SourceAudioInfo) -> ConversionResult? = { null },
        openSink: (sampleRate: Int, channels: Int, skipStartFrames: Long) -> S,
    ): DecodeResult<S> = withContext(ioDispatcher) {
        fun stop(result: ConversionResult) = DecodeResult.Stopped(result)
        fun failed(reason: String) = stop(ConversionResult.Failed(reason))
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var sink: S? = null
        var finished = false
        try {
            extractor.setDataSource(appContext, Uri.parse(uri), null)
            val trackIndex = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return@withContext failed("sem áudio")
            extractor.selectTrack(trackIndex)
            val format = extractor.getTrackFormat(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val durationUs = format.longOr(MediaFormat.KEY_DURATION, 0L)
            val skipStart = format.intOr(KEY_ENCODER_DELAY, 0).toLong()
            val dropEnd = format.intOr(KEY_ENCODER_PADDING, 0).toLong()
            val info = SourceAudioInfo(
                mime,
                durationUs,
                format.intOr(MediaFormat.KEY_SAMPLE_RATE, 48_000),
                format.intOr(MediaFormat.KEY_CHANNEL_COUNT, 2),
            )
            check(info)?.let { return@withContext stop(it) }

            val codecName = codecList.findDecoderForFormat(format) ?: return@withContext failed("sem decodificador para $mime")
            // Pede amostras em float (mais precisas para o FLAC de 24 bits); quem não aceita entrega 16 bits.
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT)
            val codec = MediaCodec.createByCodecName(codecName)
            decoder = codec
            try {
                codec.configure(format, null, null, 0)
            } catch (e: IllegalArgumentException) {
                format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                codec.configure(format, null, null, 0)
            }
            codec.start()

            var floatOut = false
            var floats = FloatArray(0)
            var shorts = ShortArray(0)
            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                ensureActive()
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(TimeoutUs)
                    if (inIndex >= 0) {
                        val input = codec.getInputBuffer(inIndex)!!
                        val size = extractor.readSampleData(input, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                when (val outIndex = codec.dequeueOutputBuffer(bufferInfo, TimeoutUs)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val out = codec.outputFormat
                        floatOut = out.intOr(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT) == AudioFormat.ENCODING_PCM_FLOAT
                        val rate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        val channels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        val current = sink
                        if (current == null) {
                            sink = openSink(rate, channels, skipStart)
                        } else if (current.sampleRate != rate || current.channels != channels) {
                            // O que já foi decodificado ficaria com o formato errado.
                            return@withContext failed("o formato do áudio mudou no meio do arquivo")
                        }
                    }
                    in 0..Int.MAX_VALUE -> {
                        val output = codec.getOutputBuffer(outIndex)!!
                        output.position(bufferInfo.offset)
                        output.limit(bufferInfo.offset + bufferInfo.size)
                        val s = sink ?: openSink(
                            codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                            codec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
                            skipStart,
                        ).also { sink = it }
                        if (floatOut) {
                            val n = bufferInfo.size / 4
                            if (floats.size < n) floats = FloatArray(n)
                            output.order(ByteOrder.nativeOrder()).asFloatBuffer().get(floats, 0, n)
                            s.writeFloat(floats, n)
                        } else {
                            val n = bufferInfo.size / 2
                            if (shorts.size < n) shorts = ShortArray(n)
                            output.order(ByteOrder.nativeOrder()).asShortBuffer().get(shorts, 0, n)
                            s.writePcm16(shorts, n)
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if (durationUs > 0) onProgress((bufferInfo.presentationTimeUs.toFloat() / durationUs).coerceIn(0f, 1f))
                        if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
            val s = sink ?: return@withContext failed("nenhum áudio decodificado")
            val frames = s.finish(dropEnd)
            if (frames <= 0) return@withContext failed("áudio vazio")
            finished = true
            Log.i(TAG, "Decodificado: $mime, ${s.sampleRate} Hz ${s.channels} canais, $frames quadros (cortes $skipStart/$dropEnd)")
            DecodeResult.Done(s, frames)
        } catch (e: IOException) {
            failed(e.message ?: "erro de leitura")
        } catch (e: SecurityException) {
            failed("sem permissão para ler o arquivo")
        } catch (e: IllegalStateException) {
            failed(e.message ?: "erro do decodificador")
        } catch (e: IllegalArgumentException) {
            failed(e.message ?: "formato inválido")
        } finally {
            if (!finished) sink?.close()
            try { decoder?.stop() } catch (_: IllegalStateException) {}
            decoder?.release()
            extractor.release()
        }
    }

    private companion object {
        const val TAG = "TrakvionConvert"
        const val TimeoutUs = 10_000L
        /** Folga além do tamanho estimado, para o aparelho não ficar sem espaço. */
        const val SpaceMargin = 100L * 1024 * 1024
        // Chaves do MediaFormat (constantes públicas só a partir do Android 11).
        const val KEY_ENCODER_DELAY = "encoder-delay"
        const val KEY_ENCODER_PADDING = "encoder-padding"
    }
}

private fun MediaFormat.intOr(key: String, default: Int): Int = if (containsKey(key)) getInteger(key) else default

private fun MediaFormat.longOr(key: String, default: Long): Long = if (containsKey(key)) getLong(key) else default
