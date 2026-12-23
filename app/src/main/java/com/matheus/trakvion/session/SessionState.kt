package com.matheus.trakvion.session

/** Estado da música em edição: faixas, importação em andamento e o aviso mais recente. */
data class SessionUiState(
    val session: MultitrackSession,
    val isImporting: Boolean = false,
    val message: SessionMessage? = null,
    /** Faixas recém-adicionadas em outro formato esperando a escolha: converter para WAV ou tocar direto. */
    val formatChoice: FormatChoice? = null,
)

/** Pergunta feita ao adicionar MP3 e outros formatos. Enquanto ela está aberta, nada é convertido. */
data class FormatChoice(val trackIds: Set<String>, val names: List<String>)

sealed interface SessionMessage {
    data class ImportFinished(val report: ImportReport) : SessionMessage
    data object PickerUnavailable : SessionMessage

    /** A imagem escolhida para capa não pôde ser lida (Etapa 4.10). */
    data object CoverFailed : SessionMessage

    /** A setlist salva não pôde ser lida; o arquivo foi guardado com outro nome. */
    data class SetlistUnreadable(val backupName: String?) : SessionMessage

    /** A última alteração da setlist não foi gravada (por exemplo, armazenamento cheio). */
    data object SetlistSaveFailed : SessionMessage

    /** Perto do limite de arquivos com permissão de leitura mantida pelo Android. */
    data class PermissionLimitNear(val used: Int, val limit: Int) : SessionMessage

    /** Play com faixas da música ainda em conversão (Etapa 4.19): espera terminar. */
    data class StillConverting(val tracks: Int) : SessionMessage

    /** Sem espaço para a cópia WAV de uma faixa (Etapa 4.19). */
    data class ConversionNoSpace(val neededBytes: Long) : SessionMessage
}
