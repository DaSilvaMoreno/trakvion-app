package com.matheus.trakvion.ads

/**
 * Regras do anúncio de abertura (Etapa 5.1). Sem Android aqui, para testar com JUnit.
 *
 * O Trakvion é usado ao vivo: o anúncio só pode aparecer quando o app abre do zero pelo ícone,
 * nunca com música tocando, nunca ao voltar de outro app ou da notificação, e no máximo uma vez
 * a cada [MIN_INTERVAL_MS].
 */
object OpenAdPolicy {

    /** No máximo um anúncio de abertura a cada 4 horas. */
    const val MIN_INTERVAL_MS: Long = 4L * 60 * 60 * 1000

    /** Tempo máximo da tela de abertura esperando o anúncio; depois o app segue sem ele. */
    const val LOAD_TIMEOUT_MS: Long = 8_000

    /**
     * Pode PEDIR um anúncio agora?
     * @param firstScreenOfProcess primeira tela desde que o processo do app nasceu (abertura do zero).
     * @param openedFromLauncher aberto pelo ícone do app (não pela notificação, nem recriado).
     * @param playing a música está tocando ou carregando para tocar.
     * @param lastShownAtMs quando o último anúncio de abertura apareceu (0 = nunca).
     */
    fun mayRequest(
        firstScreenOfProcess: Boolean,
        openedFromLauncher: Boolean,
        playing: Boolean,
        lastShownAtMs: Long,
        nowMs: Long,
    ): Boolean {
        if (!firstScreenOfProcess || !openedFromLauncher || playing) return false
        // Relógio voltou no tempo (aparelho com data errada): conta como se tivesse acabado de mostrar.
        if (lastShownAtMs > nowMs) return false
        return lastShownAtMs == 0L || nowMs - lastShownAtMs >= MIN_INTERVAL_MS
    }

    /**
     * Pode MOSTRAR o anúncio que acabou de carregar?
     * @param elapsedSinceRequestMs quanto tempo o carregamento levou.
     * @param screenVisible a tela do Trakvion ainda está na frente.
     * @param playing a música começou a tocar enquanto o anúncio carregava.
     */
    fun mayShow(elapsedSinceRequestMs: Long, screenVisible: Boolean, playing: Boolean): Boolean =
        elapsedSinceRequestMs <= LOAD_TIMEOUT_MS && screenVisible && !playing
}
