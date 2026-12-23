package com.matheus.trakvion.waveform

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.matheus.trakvion.playback.NativeStatus
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Picos de uma faixa tocada direto (MP3, FLAC, OGG, M4A): decodifica com o decodificador do
 * Android aos poucos, a cada [step], para a geração poder pausar quando a música toca. Os blocos
 * seguem a mesma regra do PeakExtractor do WAV (10 ms, corte do atraso do codificador), então a
 * forma de onda fica alinhada com o que o motor toca.
 */
class DecodedPeakJob private constructor(
    private val extractor: MediaExtractor,
    private val codec: MediaCodec,
    durationUs: Long,
    private var sampleRate: Int,
    private var channels: Int,
    private var skipFrames: Long,
) : PeakJob {
    private var peaks = ByteArray(maxOf(16L, durationUs / 1000 / WAVEFORM_BUCKET_MS + 16).toInt().coerceAtMost(MaxBuckets))
    private var count = 0
    private var estimated = maxOf(1L, durationUs / 1000 / WAVEFORM_BUCKET_MS)
    private var inputDone = false
    private var outputDone = false
    private var frame = 0L            // Quadros já usados (depois do corte do começo).
    private var bucketPeak = 0
    private var shorts = ShortArray(0)
    private var floatOut = false
    private val info = MediaCodec.BufferInfo()

    override val totalBuckets: Long get() = if (outputDone) count.toLong() else maxOf(estimated, count + 1L)
    override val doneBuckets: Long get() = count.toLong()
    override val isDone: Boolean get() = outputDone

    override fun step(maxBuckets: Int): Int {
        val target = count + maxOf(1, maxBuckets)
        return try {
            while (!outputDone && count < target) pump()
            NativeStatus.OK
        } catch (_: RuntimeException) {
            NativeStatus.READ_ERROR
        }
    }

    /** Uma volta: entrega um bloco comprimido e consome uma saída decodificada. */
    private fun pump() {
        if (!inputDone) {
            val inIndex = codec.dequeueInputBuffer(TimeoutUs)
            if (inIndex >= 0) {
                val size = extractor.readSampleData(codec.getInputBuffer(inIndex)!!, 0)
                if (size < 0) {
                    codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputDone = true
                } else {
                    codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                    extractor.advance()
                }
            }
        }
        when (val outIndex = codec.dequeueOutputBuffer(info, TimeoutUs)) {
            MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                sampleRate = codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = codec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                val out = codec.outputFormat
                floatOut = out.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                    out.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
            }
            in 0..Int.MAX_VALUE -> {
                val output = codec.getOutputBuffer(outIndex)!!
                output.position(info.offset)
                output.limit(info.offset + info.size)
                val n = info.size / if (floatOut) 4 else 2
                if (shorts.size < n) shorts = ShortArray(n)
                if (floatOut) {
                    // Decodificador que só entrega float: vira a mesma escala de 16 bits.
                    val floats = output.order(ByteOrder.nativeOrder()).asFloatBuffer()
                    for (k in 0 until n) shorts[k] = (floats.get(k).coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                } else {
                    output.order(ByteOrder.nativeOrder()).asShortBuffer().get(shorts, 0, n)
                }
                codec.releaseOutputBuffer(outIndex, false)
                consume(n)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) finish()
            }
        }
    }

    private fun consume(samples: Int) {
        var i = 0
        while (i + channels <= samples) {
            if (skipFrames > 0) {
                skipFrames--
            } else {
                for (c in 0 until channels) bucketPeak = maxOf(bucketPeak, abs(shorts[i + c].toInt()))
                frame++
                // Fim do bloco: mesma conta do PeakExtractor (início do bloco b = b × taxa / 100).
                if (frame >= (count + 1L) * sampleRate / (1000 / WAVEFORM_BUCKET_MS)) push()
            }
            i += channels
        }
    }

    private fun push() {
        if (count >= MaxBuckets) return
        if (count == peaks.size) peaks = peaks.copyOf(minOf(MaxBuckets, peaks.size * 2))
        peaks[count++] = (minOf(32767, bucketPeak) * 255 / 32767).toByte()
        bucketPeak = 0
    }

    private fun finish() {
        if (frame > count.toLong() * sampleRate / (1000 / WAVEFORM_BUCKET_MS)) push()  // Bloco final incompleto.
        outputDone = true
    }

    override fun result(): ByteArray = peaks.copyOf(count)

    override fun close() {
        try { codec.stop() } catch (_: IllegalStateException) {}
        codec.release()
        extractor.release()
    }

    companion object {
        private const val TimeoutUs = 10_000L
        /** Igual ao limite do PeakExtractor (~10 horas). */
        private const val MaxBuckets = 4_000_000

        /** Abre o arquivo e o decodificador; nulo se não tem áudio ou decodificador. */
        fun open(context: Context, uri: String): DecodedPeakJob? {
            val extractor = MediaExtractor()
            var codec: MediaCodec? = null
            try {
                extractor.setDataSource(context.applicationContext, Uri.parse(uri), null)
                val track = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                } ?: return null.also { extractor.release() }
                extractor.selectTrack(track)
                val format = extractor.getTrackFormat(track)
                val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format)
                    ?: return null.also { extractor.release() }
                format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                codec = MediaCodec.createByCodecName(name).apply {
                    configure(format, null, null, 0)
                    start()
                }
                return DecodedPeakJob(
                    extractor,
                    codec,
                    format.longOr(MediaFormat.KEY_DURATION),
                    format.intOr(MediaFormat.KEY_SAMPLE_RATE, 44_100),
                    format.intOr(MediaFormat.KEY_CHANNEL_COUNT, 2),
                    format.intOr("encoder-delay", 0).toLong(),
                )
            } catch (_: Exception) {
                codec?.release()
                extractor.release()
                return null
            }
        }

        private fun MediaFormat.intOr(key: String, default: Int) = if (containsKey(key)) getInteger(key) else default
        private fun MediaFormat.longOr(key: String) = if (containsKey(key)) getLong(key) else 0L
    }
}
