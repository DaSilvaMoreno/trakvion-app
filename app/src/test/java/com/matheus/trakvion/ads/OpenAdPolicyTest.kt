package com.matheus.trakvion.ads

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAdPolicyTest {

    private val now = 1_000_000_000_000L
    private val fourHours = OpenAdPolicy.MIN_INTERVAL_MS

    private fun request(
        first: Boolean = true,
        launcher: Boolean = true,
        playing: Boolean = false,
        last: Long = 0L,
    ) = OpenAdPolicy.mayRequest(first, launcher, playing, last, now)

    @Test fun pedeAoAbrirDoZeroPeloIconeSemNuncaTerMostrado() = assertTrue(request())

    @Test fun naoPedeSeNaoForAPrimeiraTelaDoProcesso() = assertFalse(request(first = false))

    @Test fun naoPedeAoAbrirPelaNotificacao() = assertFalse(request(launcher = false))

    @Test fun naoPedeComMusicaTocando() = assertFalse(request(playing = true))

    @Test fun naoPedeAntesDeQuatroHoras() = assertFalse(request(last = now - fourHours + 1))

    @Test fun pedeDepoisDeQuatroHoras() = assertTrue(request(last = now - fourHours))

    @Test fun naoPedeSeORelogioVoltouNoTempo() = assertFalse(request(last = now + 60_000))

    @Test fun mostraSeCarregouRapidoComATelaNaFrenteESemMusica() =
        assertTrue(OpenAdPolicy.mayShow(1_000, screenVisible = true, playing = false))

    @Test fun naoMostraSeDemorouDemais() =
        assertFalse(OpenAdPolicy.mayShow(OpenAdPolicy.LOAD_TIMEOUT_MS + 1, screenVisible = true, playing = false))

    @Test fun naoMostraSeATelaSaiuDaFrente() =
        assertFalse(OpenAdPolicy.mayShow(1_000, screenVisible = false, playing = false))

    @Test fun naoMostraSeAMusicaComecouDuranteOCarregamento() =
        assertFalse(OpenAdPolicy.mayShow(1_000, screenVisible = true, playing = true))
}
