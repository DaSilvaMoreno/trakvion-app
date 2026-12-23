package com.matheus.trakvion.testing

import java.io.ByteArrayOutputStream

/** Gera um WAV PCM mínimo (fmt + data com silêncio) para testes. */
fun pcmWav(channels: Int, sampleRate: Int, frames: Int, bits: Int = 16, formatTag: Int = 1): ByteArray {
    val blockAlign = channels * bits / 8
    val dataBytes = frames * blockAlign
    return ByteArrayOutputStream().apply {
        ascii("RIFF"); le32(36L + dataBytes); ascii("WAVE")
        ascii("fmt "); le32(16)
        le16(formatTag); le16(channels); le32(sampleRate.toLong()); le32(sampleRate.toLong() * blockAlign)
        le16(blockAlign); le16(bits)
        ascii("data"); le32(dataBytes.toLong())
        write(ByteArray(dataBytes))
    }.toByteArray()
}

private fun ByteArrayOutputStream.ascii(text: String) = write(text.toByteArray(Charsets.US_ASCII))

private fun ByteArrayOutputStream.le16(value: Int) {
    write(value and 0xFF); write((value shr 8) and 0xFF)
}

private fun ByteArrayOutputStream.le32(value: Long) {
    for (shift in 0 until 32 step 8) write(((value shr shift) and 0xFF).toInt())
}
