package com.matheus.trakvion.audio

/**
 * Formatos de áudio que o Trakvion pretende aceitar.
 *
 * Nesta etapa o formato serve apenas para validar e identificar o arquivo selecionado;
 * nenhuma decodificação é feita.
 */
enum class AudioFormat(
    val label: String,
    private val extensions: Set<String>,
    private val mimeTypes: Set<String>,
) {
    WAV("WAV", setOf("wav", "wave"), setOf("audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave")),
    MP3("MP3", setOf("mp3"), setOf("audio/mpeg", "audio/mp3", "audio/mpeg3")),
    FLAC("FLAC", setOf("flac"), setOf("audio/flac", "audio/x-flac")),
    OGG("OGG", setOf("ogg", "oga", "opus"), setOf("audio/ogg", "application/ogg", "audio/opus", "audio/vorbis")),
    M4A("M4A", setOf("m4a"), setOf("audio/mp4", "audio/x-m4a", "audio/m4a")),
    AAC("AAC", setOf("aac"), setOf("audio/aac", "audio/aacp", "audio/x-aac"));

    companion object {
        /**
         * Tipos passados ao seletor do sistema. "application/ogg" é incluído porque alguns
         * provedores classificam arquivos OGG fora de "audio/".
         */
        val pickerMimeTypes: Array<String> = arrayOf("audio/*", "application/ogg")

        /**
         * Identifica o formato pelo MIME type informado pelo provedor e, se ele for genérico
         * ou ausente (ex.: "application/octet-stream"), pela extensão do nome do arquivo.
         * Retorna `null` quando o arquivo não corresponde a nenhum formato suportado.
         */
        fun detect(fileName: String?, mimeType: String?): AudioFormat? {
            val mime = mimeType?.substringBefore(';')?.trim()?.lowercase()
            if (mime != null) {
                entries.firstOrNull { mime in it.mimeTypes }?.let { return it }
            }
            val extension = fileName
                ?.substringAfterLast('.', missingDelimiterValue = "")
                ?.lowercase()
                .orEmpty()
            if (extension.isEmpty()) return null
            return entries.firstOrNull { extension in it.extensions }
        }
    }
}
