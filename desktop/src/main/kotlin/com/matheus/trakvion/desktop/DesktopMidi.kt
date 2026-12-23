package com.matheus.trakvion.desktop

import android.util.Log
import com.matheus.blemidi.NativeBle
import com.matheus.trakvion.midi.BleMidiDecoder
import com.matheus.trakvion.midi.MidiAction
import com.matheus.trakvion.midi.MidiInput
import com.matheus.trakvion.midi.MidiInputResult
import com.matheus.trakvion.midi.MidiParser
import com.matheus.trakvion.midi.MidiPreferences
import com.matheus.trakvion.midi.MidiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.sound.midi.MidiDevice
import javax.sound.midi.MidiMessage
import javax.sound.midi.MidiSystem
import javax.sound.midi.Receiver

/** Aparelho achado na busca do pedal Bluetooth. */
data class BluetoothCandidate(val id: String, val name: String, val midiService: Boolean, val paired: Boolean)

/** Situação da busca do pedal Bluetooth (janela de pareamento do PC). */
data class BluetoothScan(
    val scanning: Boolean = false,
    val devices: List<BluetoothCandidate> = emptyList(),
    /** Por que a busca parou sem achar (Bluetooth desligado, sem Bluetooth...); nulo se nada. */
    val problem: String? = null,
)

/**
 * Pedal MIDI do PC: USB pelo javax.sound.midi e Bluetooth pelo Bluetooth do sistema
 * (com.matheus.blemidi.NativeBle, a conexão direta do Android). Mesma lógica do Android
 * (MidiInput, MidiParser, BleMidiDecoder e os comandos aprendidos). Procura o pedal USB a cada 3 s;
 * o pedal Bluetooth salvo é reconectado sozinho (ao abrir, ao voltar ao alcance). Com um pedal
 * Bluetooth ligado, o USB espera, como no Android.
 */
class DesktopMidiController(private val preferences: MidiPreferences, private val scope: CoroutineScope) {
    private val input = MidiInput(preferences.mapping) { System.nanoTime() / 1_000_000 }
    private val parser = MidiParser()

    private val _state = MutableStateFlow(MidiState(available = true, mapping = input.mapping))
    val state: StateFlow<MidiState> = _state.asStateFlow()

    private val _actions = MutableSharedFlow<MidiAction>(extraBufferCapacity = 16)
    val actions: SharedFlow<MidiAction> = _actions.asSharedFlow()

    private val _scan = MutableStateFlow(BluetoothScan())
    val scan: StateFlow<BluetoothScan> = _scan.asStateFlow()

    private var device: MidiDevice? = null
    private var deviceName: String? = null

    /** Pedal Bluetooth em uso (conectando ou pronto); nulo sem Bluetooth. */
    private var bluetoothName: String? = null
    private var bluetoothReady = false
    private var bluetoothRetry: Job? = null
    private var scanTimeout: Job? = null

    private val bluetoothActive: Boolean get() = bluetoothName != null

    fun start() {
        NativeBle.listener = object : NativeBle.Listener {
            override fun onDevice(id: String, name: String, midiService: Boolean, paired: Boolean, rssi: Int) {
                scope.launch { addCandidate(BluetoothCandidate(id, name.trim(), midiService, paired)) }
            }

            override fun onState(state: Int, detail: String) {
                scope.launch { onBluetoothState(state, detail) }
            }

            override fun onPacket(packet: ByteArray) {
                val bytes = BleMidiDecoder.decode(packet)
                if (bytes.isNotEmpty()) scope.launch { if (bluetoothReady) onBytes(bytes) }
            }
        }
        scope.launch {
            while (true) {
                if (device?.isOpen != true && !bluetoothActive) {
                    connectBest()
                    // Sem pedal USB: o Bluetooth salvo (fora de alcance, tenta de novo a cada 10 s)
                    if (device == null && bluetoothRetry?.isActive != true) connectSavedBluetooth()
                }
                delay(3_000)
            }
        }
    }

    // ---- Pedal Bluetooth

    /** Abre a busca (a janela de pareamento mostra [scan]). */
    fun startBluetoothScan() {
        if (!NativeBle.available) {
            _scan.value = BluetoothScan(problem = "Este computador não tem Bluetooth LE.")
            return
        }
        _scan.value = BluetoothScan(scanning = true)
        NativeBle.startScan()
        scanTimeout?.cancel()
        scanTimeout = scope.launch {
            delay(SCAN_MS)
            stopBluetoothScan()
        }
    }

    fun stopBluetoothScan() {
        scanTimeout?.cancel()
        if (!_scan.value.scanning) return
        NativeBle.stopScan()
        _scan.value = _scan.value.copy(scanning = false)
    }

    /** Pedal escolhido na busca: fica salvo e o app reconecta nele sozinho daí em diante. */
    fun connectBluetooth(candidate: BluetoothCandidate) {
        stopBluetoothScan()
        val name = candidate.name.ifBlank { candidate.id }
        preferences.bluetoothAddress = candidate.id
        preferences.bluetoothName = name
        closeUsb()
        openBluetooth(candidate.id, name)
    }

    /** Esquece o pedal Bluetooth: desconecta e para de procurar por ele. */
    fun forgetBluetooth() {
        preferences.bluetoothAddress = null
        preferences.bluetoothName = null
        bluetoothRetry?.cancel()
        closeBluetooth()
        publish()
    }

    private fun connectSavedBluetooth() {
        if (bluetoothActive || device != null) return
        val address = preferences.bluetoothAddress ?: return
        openBluetooth(address, preferences.bluetoothName ?: address)
    }

    private fun openBluetooth(id: String, name: String) {
        bluetoothRetry?.cancel()
        bluetoothName = name
        bluetoothReady = false
        publish()
        NativeBle.connect(id)
    }

    private fun closeBluetooth() {
        if (!bluetoothActive) return
        NativeBle.disconnect()
        bluetoothName = null
        bluetoothReady = false
    }

    private fun scheduleBluetoothRetry() {
        bluetoothRetry?.cancel()
        if (preferences.bluetoothAddress == null) return
        bluetoothRetry = scope.launch {
            delay(BLUETOOTH_RETRY_MS)
            connectSavedBluetooth()
        }
    }

    private fun addCandidate(candidate: BluetoothCandidate) {
        val current = _scan.value
        if (!current.scanning) return
        val existing = current.devices.indexOfFirst { it.id == candidate.id }
        val devices = when {
            existing < 0 -> current.devices + candidate
            // Mesmo aparelho: guarda o nome quando chega (vem num anúncio separado) e o serviço MIDI.
            else -> current.devices.toMutableList().also { list ->
                val old = list[existing]
                list[existing] = old.copy(
                    name = old.name.ifBlank { candidate.name },
                    midiService = old.midiService || candidate.midiService,
                    paired = old.paired || candidate.paired,
                )
            }
        }
        if (devices != current.devices) _scan.value = current.copy(devices = devices)
    }

    private fun onBluetoothState(state: Int, detail: String) {
        when (state) {
            NativeBle.SCAN_STOPPED -> {
                scanTimeout?.cancel()
                _scan.value = _scan.value.copy(scanning = false, problem = scanProblem(detail))
            }
            NativeBle.READY -> if (bluetoothActive) {
                bluetoothReady = true
                Log.i(TAG, "Pedal conectado (Bluetooth): $bluetoothName")
                publish()
            }
            NativeBle.DISCONNECTED, NativeBle.FAILED -> if (bluetoothActive) {
                Log.i(TAG, if (bluetoothReady) "Pedal desconectado: $bluetoothName" else "Pedal Bluetooth não conectou ($detail): $bluetoothName")
                bluetoothName = null
                bluetoothReady = false
                publish()
                scheduleBluetoothRetry()
            }
        }
    }

    private fun scanProblem(detail: String): String? = when (detail) {
        "off" -> "O Bluetooth está desligado: ligue o Bluetooth do computador e procure de novo."
        "noadapter" -> "Este computador não tem Bluetooth LE."
        "denied" -> if (DesktopPlatform.isMac) "Permita o Bluetooth para o Trakvion em Ajustes do Sistema > " +
            "Privacidade e Segurança > Bluetooth." else "O Windows bloqueou o Bluetooth para o Trakvion."
        "error" -> "Erro ao procurar aparelhos Bluetooth."
        else -> null
    }

    // ---- Comandos

    fun startLearning(action: MidiAction) {
        input.startLearning(action)
        publish()
    }

    fun cancelLearning() {
        input.cancelLearning()
        publish()
    }

    fun clear(action: MidiAction) {
        input.clear(action)
        preferences.mapping = input.mapping
        publish()
    }

    // ---- Pedal USB

    private fun connectBest() {
        val inputs = try {
            MidiSystem.getMidiDeviceInfo().filter { info ->
                val dev = MidiSystem.getMidiDevice(info)
                dev.maxTransmitters != 0 && dev !is javax.sound.midi.Sequencer && dev !is javax.sound.midi.Synthesizer
            }
        } catch (e: Exception) {
            emptyList()
        }
        val remembered = preferences.lastDeviceName
        val chosen = inputs.firstOrNull { it.name == remembered } ?: inputs.firstOrNull()
        if (chosen == null) {
            if (deviceName != null) {
                deviceName = null
                device = null
                publish()
            }
            return
        }
        try {
            val opened = MidiSystem.getMidiDevice(chosen)
            opened.open()
            opened.transmitter.receiver = object : Receiver {
                override fun send(message: MidiMessage, timeStamp: Long) {
                    val bytes = message.message.copyOf(message.length)
                    scope.launch { onBytes(bytes) }
                }
                override fun close() = Unit
            }
            device = opened
            deviceName = chosen.name
            preferences.lastDeviceName = chosen.name
            Log.i(TAG, "Pedal conectado: ${chosen.name}")
        } catch (e: Exception) {
            Log.w(TAG, "Não abriu o MIDI ${chosen.name}: $e")
        }
        publish()
    }

    private fun closeUsb() {
        try {
            device?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Erro ao fechar o pedal", e)
        }
        device = null
        deviceName = null
    }

    private fun onBytes(bytes: ByteArray) {
        parser.parse(bytes) { event ->
            when (val result = input.onEvent(event)) {
                is MidiInputResult.Fire -> _actions.tryEmit(result.action)
                is MidiInputResult.Learned -> preferences.mapping = input.mapping
                MidiInputResult.Ignored -> Unit
            }
        }
        publish()
    }

    private fun publish() {
        _state.value = MidiState(
            available = true,
            connectedName = deviceName ?: bluetoothName?.takeIf { bluetoothReady },
            mapping = input.mapping,
            learning = input.learning,
            lastPress = input.lastPress,
            bluetoothName = preferences.bluetoothName,
            bluetoothConnecting = bluetoothActive && !bluetoothReady,
        )
    }

    private companion object {
        const val TAG = "TrakvionMidi"
        const val SCAN_MS = 12_000L
        const val BLUETOOTH_RETRY_MS = 10_000L
    }
}
