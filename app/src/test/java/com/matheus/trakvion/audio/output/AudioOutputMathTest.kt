package com.matheus.trakvion.audio.output

import android.media.AudioDeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import kotlinx.coroutines.cancel
import org.junit.Test

class AudioOutputMathTest {

    private fun output(kind: AudioOutputKind, vararg channels: Int) =
        AudioOutputInfo(id = 1, name = "x", kind = kind, channelCounts = channels.toList(), sampleRates = emptyList())

    @Test
    fun `tipos de saida que servem para tocar`() {
        assertEquals(AudioOutputKind.Usb, AudioOutputMath.kindOf(AudioDeviceInfo.TYPE_USB_DEVICE))
        assertEquals(AudioOutputKind.Usb, AudioOutputMath.kindOf(AudioDeviceInfo.TYPE_USB_HEADSET))
        assertEquals(AudioOutputKind.Wired, AudioOutputMath.kindOf(AudioDeviceInfo.TYPE_WIRED_HEADPHONES))
        assertEquals(AudioOutputKind.Speaker, AudioOutputMath.kindOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        assertEquals(AudioOutputKind.Bluetooth, AudioOutputMath.kindOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        assertNull(AudioOutputMath.kindOf(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE))  // Ouvido da ligação.
        assertNull(AudioOutputMath.kindOf(AudioDeviceInfo.TYPE_TELEPHONY))
    }

    @Test
    fun `pares estereo e ordem do teste`() {
        assertEquals(listOf("1-2"), AudioOutputMath.stereoPairs(2))
        assertEquals(listOf("1-2", "3-4"), AudioOutputMath.stereoPairs(4))
        assertEquals(listOf("1-2", "3-4", "5-6", "7-8"), AudioOutputMath.stereoPairs(8))
        // Do maior informado para baixo; USB sem informação começa em 8.
        assertEquals(listOf(4, 2), AudioOutputMath.probeOrder(output(AudioOutputKind.Usb, 2, 4)))
        assertEquals(listOf(8, 6, 4, 2), AudioOutputMath.probeOrder(output(AudioOutputKind.Usb)))
        assertEquals(listOf(2), AudioOutputMath.probeOrder(output(AudioOutputKind.Speaker)))
        assertEquals(listOf(8, 6, 4, 2), AudioOutputMath.probeOrder(output(AudioOutputKind.Usb, 2, 10)))  // Acima de 8: limita.
    }

    @Test
    fun `lembra a placa pelo nome e volta ao automatico sem ela`() {
        val speaker = AudioOutputInfo(2, "SM-T510", AudioOutputKind.Speaker, listOf(2), listOf(48000))
        val board = AudioOutputInfo(69, "USB Audio", AudioOutputKind.Usb, listOf(2), listOf(44100))
        val outputs = kotlinx.coroutines.flow.MutableStateFlow(listOf(speaker))
        val prefs = InMemoryOutputPreferences(chosenOutputName = "USB Audio")  // Escolhida antes.
        val applied = mutableListOf<Int>()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        val routing = OutputRouting(outputs, prefs, scope) { applied += it }
        assertEquals(listOf(0), applied)  // Placa não está plugada: automático.

        outputs.value = listOf(speaker, board.copy(id = 71))  // Plugou (o id muda a cada vez).
        assertEquals(listOf(0, 71), applied)
        outputs.value = listOf(speaker)  // Desplugou: automático, sem esquecer.
        assertEquals(listOf(0, 71, 0), applied)
        assertEquals("USB Audio", routing.chosen.value)

        routing.choose(null)  // Escolheu "Automático": nada muda no som (já está nele).
        assertEquals(null, prefs.chosenOutputName)
        assertEquals(listOf(0, 71, 0), applied)
        outputs.value = listOf(speaker, board)
        assertEquals(listOf(0, 71, 0), applied)  // Automático: a placa plugada não muda a escolha.
        routing.choose(board)
        assertEquals(listOf(0, 71, 0, 69), applied)
        assertEquals("USB Audio", prefs.chosenOutputName)
        scope.cancel()
    }

    @Test
    fun `modo dividido so na placa escolhida e conectada`() {
        val speaker = AudioOutputInfo(2, "SM-T510", AudioOutputKind.Speaker, listOf(2), listOf(48000))
        val board = AudioOutputInfo(69, "USB Audio", AudioOutputKind.Usb, listOf(2), listOf(44100))
        val outputs = kotlinx.coroutines.flow.MutableStateFlow(listOf(speaker, board))
        val prefs = InMemoryOutputPreferences()
        val split = mutableListOf<Boolean>()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        val routing = OutputRouting(outputs, prefs, scope, applySplit = { split += it }) {}
        routing.setSplit(true)  // Sem saída escolhida: nada.
        assertEquals(listOf(false), split)
        routing.choose(board)
        routing.setSplit(true)
        assertEquals(listOf(false, true), split)
        assertEquals(setOf("USB Audio"), prefs.splitOutputs)
        outputs.value = listOf(speaker)  // Desplugou: estéreo de sempre no tablet.
        assertEquals(listOf(false, true, false), split)
        outputs.value = listOf(speaker, board.copy(id = 70))  // Voltou: dividido de novo.
        assertEquals(listOf(false, true, false, true), split)
        routing.choose(null)  // Automático: estéreo, sem esquecer a escolha da placa.
        assertEquals(listOf(false, true, false, true, false), split)
        assertEquals(setOf("USB Audio"), prefs.splitOutputs)
        scope.cancel()
    }
}
