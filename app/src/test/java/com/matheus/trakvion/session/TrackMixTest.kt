package com.matheus.trakvion.session

import com.matheus.trakvion.audio.AudioFormat
import com.matheus.trakvion.setlist.Setlist
import com.matheus.trakvion.setlist.SetlistCodec
import com.matheus.trakvion.ui.performance.faderLabel
import com.matheus.trakvion.ui.performance.panLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrackMixTest {

    @Test
    fun `faixas que tocam seguem mudo e solo sem olhar o fader`() {
        val bus = Bus("b", "Bateria", TrackMix(fader = 0f, solo = true))
        val tracks = listOf(
            SessionTrack("k", "u1", "k", AudioFormat.WAV, busId = "b", mix = TrackMix(fader = 0f)),
            SessionTrack("v", "u2", "v", AudioFormat.WAV),
            SessionTrack("s", "u3", "s", AudioFormat.WAV, busId = "b", mix = TrackMix(muted = true)),
        )
        // Bus em solo: "k" toca (mesmo com fader zerado); "s" segue muda; "v" fica fora.
        assertEquals(setOf("k"), MixMath.audibleTracks(tracks, listOf(bus)))
        assertEquals(setOf("k", "v"), MixMath.audibleTracks(tracks, listOf(bus.copy(mix = TrackMix()))))
    }

    @Test
    fun `curva do fader`() {
        assertNull(FaderCurve.toDb(0f))
        assertEquals(0f, FaderCurve.toGain(0f))
        assertEquals(0f, FaderCurve.toDb(FaderCurve.UNITY)!!, 1e-6f)
        assertEquals(1f, FaderCurve.toGain(FaderCurve.UNITY), 1e-6f)
        assertEquals(6f, FaderCurve.toDb(1f)!!, 1e-6f)
        assertEquals(1.9953f, FaderCurve.toGain(1f), 1e-3f)  // +6 dB no topo.
        assertEquals(-30f, FaderCurve.toDb(0.375f)!!, 1e-4f)
        assertEquals(-60f, FaderCurve.toDb(0.0001f)!!, 0.01f)
        assertEquals(0f, FaderCurve.fromDb(-60f))  // −60 dB ou menos = desligado.
        for (db in listOf(-59f, -30f, -6f, 0f, 3f, 6f)) {
            assertEquals(db, FaderCurve.toDb(FaderCurve.fromDb(db))!!, 1e-4f)
        }
        assertEquals(FaderCurve.UNITY, FaderCurve.fromGain(1f), 1e-6f)
        assertEquals(0f, FaderCurve.fromGain(0f))
    }

    @Test
    fun `texto do fader`() {
        assertEquals("0,0 dB", faderLabel(FaderCurve.UNITY))
        assertEquals("+6,0 dB", faderLabel(1f))
        assertEquals("−30,0 dB", faderLabel(0.375f))
        assertEquals("−∞", faderLabel(0f))
    }

    @Test
    fun `texto do panorama`() {
        assertEquals("C", panLabel(0f))
        assertEquals("L 100%", panLabel(-1f))
        assertEquals("R 100%", panLabel(1f))
        assertEquals("L 50%", panLabel(-0.5f))
        assertEquals("R 75%", panLabel(0.75f))
    }

    private fun track(id: String, fader: Float = FaderCurve.UNITY, muted: Boolean = false, solo: Boolean = false) =
        SessionTrack(id, "u$id", id, AudioFormat.WAV, mix = TrackMix(fader, muted, solo))

    @Test
    fun `ganho efetivo com mudo e solo`() {
        val plain = MixMath.effectiveGains(listOf(track("a"), track("b", fader = 0f), track("c", muted = true)))
        assertEquals(mapOf("a" to 1f, "b" to 0f, "c" to 0f), plain)

        val soloed = MixMath.effectiveGains(
            listOf(track("a", solo = true, fader = 1f), track("b"), track("c", solo = true, muted = true)),
        )
        assertEquals(FaderCurve.toGain(1f), soloed["a"]!!, 1e-6f)
        assertEquals(0f, soloed["b"])
        assertEquals(1f, soloed["c"])  // Em solo, o mudo da própria faixa não vale.
    }

    @Test
    fun `setlist versao 4 guarda a mixagem e abre a versao 3 em 0 dB`() {
        val song = MultitrackSession("m", tracks = listOf(track("a", fader = 0.4f, muted = true), track("b", solo = true)))
        val decoded = SetlistCodec.decode(SetlistCodec.encode(Setlist(listOf(song), "m")))
        assertEquals(TrackMix(0.4f, muted = true, solo = false), decoded.songs[0].tracks[0].mix)
        assertEquals(TrackMix(FaderCurve.UNITY, muted = false, solo = true), decoded.songs[0].tracks[1].mix)

        val v3 = """{"version": 3, "currentId": "a", "nextId": null, "songs": [{"id": "a", "name": "X", "sections": [],
            "tracks": [{"id": "t", "sourceUri": "u", "displayName": "t.wav", "format": "WAV"}]}]}"""
        assertEquals(TrackMix(), SetlistCodec.decode(v3).songs[0].tracks[0].mix)
    }

    // ---- Buses (Etapa 4.11) ----

    private fun inBus(id: String, busId: String, muted: Boolean = false, solo: Boolean = false) =
        track(id, muted = muted, solo = solo).copy(busId = busId)

    private fun bus(id: String, fader: Float = FaderCurve.UNITY, muted: Boolean = false, solo: Boolean = false) =
        Bus(id, id, TrackMix(fader, muted, solo))

    @Test
    fun `fader do bus multiplica o das faixas dele`() {
        val gains = MixMath.effectiveGains(
            listOf(inBus("a", "bat").copy(mix = TrackMix(fader = FaderCurve.fromDb(-6f))), inBus("b", "bat"), track("c")),
            listOf(bus("bat", fader = FaderCurve.fromDb(-6f))),
        )
        assertEquals(FaderCurve.toGain(FaderCurve.fromDb(-12f)), gains["a"]!!, 1e-5f)  // -6 dB + -6 dB.
        assertEquals(FaderCurve.toGain(FaderCurve.fromDb(-6f)), gains["b"]!!, 1e-5f)
        assertEquals(1f, gains["c"])  // Sem bus: como antes.
    }

    @Test
    fun `mudo do bus cala as faixas dele mesmo em solo`() {
        val gains = MixMath.effectiveGains(
            listOf(inBus("a", "bat", solo = true), inBus("b", "bat"), track("c")),
            listOf(bus("bat", muted = true)),
        )
        assertEquals(0f, gains["a"])
        assertEquals(0f, gains["b"])
        assertEquals(0f, gains["c"])  // Há solo (a), então c cala.
    }

    @Test
    fun `solo do bus toca as faixas dele e respeita o mudo de cada uma`() {
        val gains = MixMath.effectiveGains(
            listOf(inBus("a", "voz"), inBus("b", "voz", muted = true), track("c"), track("d", solo = true), inBus("e", "bat")),
            listOf(bus("voz", solo = true), bus("bat")),
        )
        assertEquals(1f, gains["a"])
        assertEquals(0f, gains["b"])  // Mudo dentro do bus em solo.
        assertEquals(0f, gains["c"])
        assertEquals(1f, gains["d"])  // Solo de faixa soma com o solo do bus.
        assertEquals(0f, gains["e"])
    }

    @Test
    fun `bus em solo sem faixas e bus inexistente nao mudam nada`() {
        val gains = MixMath.effectiveGains(
            listOf(track("a"), track("b").copy(busId = "sumiu")),
            listOf(bus("vazio", solo = true)),
        )
        assertEquals(mapOf("a" to 1f, "b" to 1f), gains)
    }

    @Test
    fun `setlist versao 7 guarda os buses e abre a 6 sem buses`() {
        val song = MultitrackSession(
            "m",
            tracks = listOf(inBus("a", "bat"), track("b"), track("c").copy(busId = "sumiu")),
            buses = listOf(Bus("bat", "Bateria", TrackMix(0.5f, muted = true, solo = false))),
        )
        val decoded = SetlistCodec.decode(SetlistCodec.encode(Setlist(listOf(song), "m"))).songs[0]
        assertEquals(song.buses, decoded.buses)
        assertEquals("bat", decoded.tracks[0].busId)
        assertNull(decoded.tracks[1].busId)
        assertNull(decoded.tracks[2].busId)  // Bus que não existe: fica sem bus.

        val v6 = """{"version": 6, "currentId": "a", "nextId": null, "songs": [{"id": "a", "name": "X", "sections": [],
            "tracks": [{"id": "t", "sourceUri": "u", "displayName": "t.wav", "format": "WAV"}]}]}"""
        val old = SetlistCodec.decode(v6).songs[0]
        assertEquals(emptyList<Bus>(), old.buses)
        assertNull(old.tracks[0].busId)
    }
}
