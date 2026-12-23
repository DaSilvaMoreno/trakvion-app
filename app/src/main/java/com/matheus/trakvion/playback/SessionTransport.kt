package com.matheus.trakvion.playback

import com.matheus.trakvion.audio.wav.WavError
import com.matheus.trakvion.metronome.MetronomeConfig
import com.matheus.trakvion.metronome.VoiceClip
import com.matheus.trakvion.session.MultitrackSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Transporte de uma sessão multitrack. A implementação mistura todas as faixas num único fluxo
 * de saída e usa um único relógio em frames; play, pausa, parada e busca atuam sobre esse relógio.
 */
interface SessionTransport {
    val status: StateFlow<TransportStatus>

    /** Medidores de sinal (Etapa 4.8): picos desde a leitura anterior, só enquanto toca. */
    val meters: StateFlow<MeterLevels> get() = MeterLevels.SilentFlow

    /**
     * Valida as faixas WAV, abre as fontes e prepara o streaming. Substitui qualquer sessão
     * carregada. Só fica pronta depois que o início de todas as faixas estiver em memória.
     */
    suspend fun load(session: MultitrackSession)

    suspend fun play()
    suspend fun pause()

    /** Para e volta ao início. */
    suspend fun stop()

    /**
     * Leva todas as faixas para [positionMs] (limitado à duração). Tocando: fade-out, prepara a
     * nova posição e volta com fade-in. Pausado ou parado: só reposiciona.
     */
    suspend fun seek(positionMs: Long)

    /**
     * Fade de performance: abaixa o som em [durationMs] (curva quadrática) e, ao zerar, para e volta
     * ao início. Não bloqueia; stop, pausa e busca durante o fade agem na hora. Só enquanto toca.
     */
    suspend fun fadeOut(durationMs: Int)

    /**
     * Mixagem: ganho linear por id de faixa (faixas ausentes = 1) e Master. Vale para a música
     * carregada e é reaplicada a cada carga. Não mexe em posição nem estado.
     */
    suspend fun setMix(
        trackGains: Map<String, Float>,
        masterGain: Float,
        trackPans: Map<String, Float> = emptyMap(),
    )

    /**
     * Fim da música (Etapa 4.2): ligado, ao chegar ao fim sozinha a sessão vai para
     * [TransportState.Finished] em vez de [TransportState.Stopped], e quem controla carrega a próxima
     * sem liberar foco nem serviço. Stop, fade e erros não mudam.
     */
    suspend fun setContinueAtEnd(enabled: Boolean)

    /**
     * Crossfade (Etapa 4.4): monta [next] na taxa da música carregada, sem descarregá-la nem
     * bloquear os outros comandos enquanto abre os arquivos, e a arma para entrar a [lengthMs] do fim
     * da atual, com a mixagem [trackGains] (por id de faixa). Substitui uma próxima já armada. Quando
     * a transição começa, a próxima vira a música carregada (status com as faixas, a duração e a
     * assinatura dela) sem passar por outro estado; a anterior é liberada quando zerar.
     */
    suspend fun prepareNext(
        next: MultitrackSession,
        lengthMs: Int,
        trackGains: Map<String, Float>,
        trackPans: Map<String, Float> = emptyMap(),
    ): PrepareNextResult

    /** Descarta a próxima armada (antes de a transição começar). */
    suspend fun cancelNext()

    /**
     * Loop de seção (Etapa 4.6): repete o trecho [startMs, endMs) da música carregada (um fim igual
     * ou além da duração vai até o fim da música). Substitui outro loop. Falso se recusado: nada
     * carregado, transição em andamento ou trecho com menos de 1 s.
     */
    suspend fun setLoop(startMs: Long, endMs: Long): Boolean

    /** Desliga o loop: a passagem atual termina (se a volta já estava decidida, ainda volta uma vez). */
    suspend fun clearLoop()

    /**
     * Salto natural (Etapa 4.9): ao chegar a [fromMs] (fim da seção atual; a duração ou além = fim
     * da música), continua em [toMs], sem fade, com a junção do loop. Substitui o loop. Falso se
     * recusado: nada carregado, transição em andamento ou posições fora da música.
     */
    suspend fun armJump(fromMs: Long, toMs: Long): Boolean

    /** Cancela o salto armado (a menos de ≈ 1 s do ponto de saída ele já está decidido e acontece). */
    suspend fun cancelJump()

    /**
     * Metrônomo (Etapa 4.12): grade, modo, som, volume e o modo sozinho (o motor mantém a saída ligada
     * com a música parada). Vale no próximo bloco de áudio, sem parar nada.
     */
    suspend fun setMetronome(config: MetronomeConfig) {}

    /**
     * Trecho tocado da música carregada (Etapa 4.13). Se a posição ficar fora, vai para dentro dele.
     * A carga já aplica o trecho da música carregada; a próxima armada recebe o dela.
     */
    suspend fun setTrim(trim: com.matheus.trakvion.session.SongTrim) {}

    /**
     * Transpose da música carregada (Etapa 4.14): semitons e as faixas (por id) que não mudam de
     * tom. Vale na hora. A carga já aplica os da música carregada; a próxima armada recebe os dela.
     */
    suspend fun setTranspose(semitones: Int, fixedTrackIds: Set<String>) {}

    /** Saída do som (Etapa 4.16.2): id do aparelho do Android; 0 = automático. Vale na hora. */
    suspend fun setOutputDevice(deviceId: Int) {}

    /** Modo dividido (Etapa 4.16.3): liga e desliga; vale para a música carregada e a próxima. */
    suspend fun setSplitMode(on: Boolean) {}

    /** Faixas (por id) da música carregada que vão para o L no modo dividido. Na hora. */
    suspend fun setSplitTracks(leftTrackIds: Set<String>) {}

    /** Para e libera as faixas carregadas. */
    suspend fun unload()

    /**
     * Fade de volume: leva o volume de tudo a [level] (0 a 1) em [durationMs] por percurso inteiro,
     * sem parar a reprodução (o Fade da barra para no fim; este só abaixa). 0 ms = na hora.
     */
    suspend fun setVolumeFade(level: Float, durationMs: Int) {}

    /** Vozes da contagem do metrônomo (Etapa 4.12), números 1 a 12; os ausentes usam o click. */
    suspend fun setMetronomeVoices(clips: Map<Int, VoiceClip>) {}

    /** Libera o motor. O transporte não pode ser usado depois. */
    fun release()
}

/**
 * [Finished]: a música chegou ao fim sozinha com o avanço automático ligado; o motor já parou no
 * início e a próxima vai ser carregada. Conta como ocupado (foco e serviço continuam).
 */
enum class TransportState { Idle, Loading, Ready, Playing, Paused, Stopped, Finished, Error }

data class TransportStatus(
    val state: TransportState = TransportState.Idle,
    /** Posição do relógio do mixer, em frames processados na taxa da sessão. */
    val positionFrames: Long = 0,
    val totalFrames: Long = 0,
    val sampleRate: Int = 0,
    /** URIs da sessão que foi carregada, para saber se ela mudou desde então. */
    val loadedSignature: Set<String> = emptySet(),
    val excluded: List<ExcludedTrack> = emptyList(),
    /** Faixas convertidas para a taxa da sessão. */
    val resampledCount: Int = 0,
    /** Faixas cujo cabeçalho declara mais áudio do que o arquivo contém. */
    val truncatedCount: Int = 0,
    /** Esperando dados (após uma busca ou durante uma falta de dados): o relógio fica parado. */
    val buffering: Boolean = false,
    /** Faltas de dados desde o carregamento; cada uma pausa todas as faixas juntas. */
    val underruns: Int = 0,
    /**
     * Posição apresentada (o que está saindo na saída de áudio), já suavizada: enquanto toca só
     * anda para frente e nunca passa da posição lógica. Só é usada enquanto toca.
     */
    val presentedFrames: Long = 0,
    /** Latência de saída estimada e se veio de um timestamp válido do dispositivo. */
    val outputLatency: OutputLatency? = null,
    /** Tempo que falta no fade de performance em andamento; nulo sem fade. */
    val fadeRemainingMs: Int? = null,
    val error: TransportError? = null,
    /** Crossfade (Etapa 4.4): próxima armada ou transição em andamento; nulo sem nenhuma. */
    val transition: TransitionStatus? = null,
    /** Loop de seção (Etapa 4.6) ligado, ou desligado ainda fazendo a última volta; nulo sem loop. */
    val loop: LoopStatus? = null,
    /** Salto natural (Etapa 4.9) armado e ainda não feito; nulo sem salto. */
    val jump: JumpStatus? = null,
    /** Trecho tocado (Etapa 4.13) em frames: começo e fim (0 = fim do arquivo). */
    val playStartFrames: Long = 0,
    val playEndFrames: Long = 0,
) {
    val isLoaded: Boolean get() = totalFrames > 0
    /** Onde a música termina de fato: o fim do trecho, ou o do arquivo. */
    val endFrames: Long get() = if (playEndFrames in 1 until totalFrames) playEndFrames else totalFrames
    val playStartMs: Long get() = if (sampleRate > 0) playStartFrames * 1000 / sampleRate else 0
    val playEndMs: Long get() = if (sampleRate > 0) endFrames * 1000 / sampleRate else 0
    /** Posição lógica (frames processados pelo mixer). */
    val positionMs: Long get() = if (sampleRate > 0) positionFrames * 1000 / sampleRate else 0
    val durationMs: Long get() = if (sampleRate > 0) totalFrames * 1000 / sampleRate else 0

    /**
     * Posição mostrada na tela: tocando, a apresentada (o áudio ouvido); parado, pausado ou após
     * busca, a lógica — que nesses casos coincide com o que se ouve por último.
     */
    val displayFrames: Long get() = if (state == TransportState.Playing) presentedFrames else positionFrames
    val displayMs: Long get() = if (sampleRate > 0) displayFrames * 1000 / sampleRate else 0
}

/**
 * Próxima música no motor. [Armed]: montada e esperando o ponto de entrada ([nextReady] quando os
 * dados dela já estão prontos). [Running]: as duas soando; a próxima já é a música carregada e
 * [remainingMs] é o que falta para a anterior zerar.
 */
data class TransitionStatus(
    val phase: TransitionPhase,
    /** URIs da próxima (na fase Running, iguais a [TransportStatus.loadedSignature]). */
    val nextSignature: Set<String>,
    val nextReady: Boolean = false,
    val remainingMs: Int? = null,
)

enum class TransitionPhase { Armed, Running }

/**
 * Picos lineares (0 = silêncio, 1 = 0 dBFS) lidos do motor a cada atualização da posição: o Master
 * na saída e cada faixa da música atual (por id) depois do fader dela.
 */
data class MeterLevels(val master: Float = 0f, val tracks: Map<String, Float> = emptyMap()) {
    companion object {
        val Silent = MeterLevels()
        internal val SilentFlow: StateFlow<MeterLevels> = MutableStateFlow(Silent)
    }
}

/** Salto armado: ao chegar a [fromMs], continua em [toMs]; [decided] = já não dá para cancelar. */
data class JumpStatus(val fromMs: Long, val toMs: Long, val decided: Boolean = false)

/** Trecho em loop; [exiting] = desligado, mas a volta desta passagem já estava decidida. */
data class LoopStatus(val startMs: Long, val endMs: Long, val exiting: Boolean = false)

sealed interface PrepareNextResult {
    data object Armed : PrepareNextResult
    /** Nada carregado, ou a música carregada mudou enquanto a próxima era montada. */
    data object NoCurrent : PrepareNextResult
    /** Uma transição já está em andamento. */
    data object Busy : PrepareNextResult
    data class Failed(val error: TransportError, val excluded: List<ExcludedTrack> = emptyList()) : PrepareNextResult
}

sealed interface TransportError {
    data object NoPlayableTracks : TransportError
    data class InsufficientMemory(val requiredBytes: Long, val availableBytes: Long) : TransportError
    data class TooManyTracks(val maxTracks: Int) : TransportError
    data class LoadFailed(val code: Int) : TransportError
    /** Uma faixa deixou de poder ser lida durante a reprodução; a sessão foi descarregada. */
    data class ReadFailed(val trackName: String?) : TransportError
    data class OutputUnavailable(val code: Int) : TransportError
    data object OutputDisconnected : TransportError
}

data class ExcludedTrack(
    val trackId: String,
    val displayName: String?,
    val reason: ExclusionReason,
)

sealed interface ExclusionReason {
    /** Nesta fase o motor toca apenas WAV. */
    data class NotWav(val formatLabel: String) : ExclusionReason
    data class InvalidWav(val error: WavError) : ExclusionReason
    data class UnsupportedChannels(val channels: Int) : ExclusionReason
    data object Unreadable : ExclusionReason
    data class DecodeFailed(val code: Int) : ExclusionReason
    /** Tamanho impossível de tratar (estouro aritmético nos cálculos da faixa). */
    data object TooLarge : ExclusionReason
    /** O provedor do arquivo não permite leitura por posição (ex.: arquivo na nuvem). */
    data object NotSeekable : ExclusionReason
    /** Tocada direto (sem cópia WAV): não decodificou ([reason]). */
    data class DirectFailed(val reason: String) : ExclusionReason
    /** Tocada direto: a faixa decodificada não cabe na memória livre ([neededBytes]). */
    data class DirectNoMemory(val neededBytes: Long) : ExclusionReason
}
