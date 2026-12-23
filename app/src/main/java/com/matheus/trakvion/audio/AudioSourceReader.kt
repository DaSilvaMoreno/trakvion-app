package com.matheus.trakvion.audio

/**
 * Acesso aos arquivos de áudio escolhidos pelo usuário. A implementação Android usa o
 * Storage Access Framework; os testes usam uma implementação falsa.
 */
interface AudioSourceReader {

    /** Lê os metadados do documento (nome, tamanho, MIME) sem abrir o conteúdo do áudio. */
    suspend fun inspect(uri: String): SourceInspection

    /** Abre o contêiner e verifica se o aparelho tem decodificador para o áudio contido. */
    suspend fun probe(uri: String): ProbeResult

    /** Tenta manter a permissão de leitura após o app fechar. Retorna `false` se o provedor não permitir. */
    fun persistReadAccess(uri: String): Boolean

    fun releaseReadAccess(uri: String)

    /** Libera permissões mantidas de URIs que não estão em [keep], para não acumulá-las. */
    fun releaseReadAccessExcept(keep: Set<String>)
}

sealed interface SourceInspection {
    /** Campos nulos quando o provedor não os informa. */
    data class Found(
        val displayName: String?,
        val sizeBytes: Long?,
        val mimeType: String?,
    ) : SourceInspection

    /** O provedor recusou o acesso ou o documento não existe mais. */
    data object Inaccessible : SourceInspection
}

sealed interface ProbeResult {
    data class Decodable(
        val codecMime: String,
        val durationMs: Long?,
        val sampleRateHz: Int?,
        val channelCount: Int?,
    ) : ProbeResult

    /** Contêiner lido, mas sem fluxo de áudio ou sem decodificador disponível para ele. */
    data class NoDecoder(val codecMime: String?) : ProbeResult

    data object Unreadable : ProbeResult
}
