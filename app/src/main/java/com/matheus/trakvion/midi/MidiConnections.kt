package com.matheus.trakvion.midi

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiManager
import android.media.midi.MidiOutputPort
import android.media.midi.MidiReceiver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Pedal MIDI do app (Etapa 4.15): conecta sozinho o pedal USB quando ele aparece (preferindo o
 * último usado), lê as mensagens dele e entrega as ações em [actions]. Funciona com a tela apagada
 * enquanto o app estiver vivo (o controlador fica na Application). Tudo roda na thread principal:
 * as mensagens chegam numa thread do sistema e são passadas para ela.
 */
class MidiController(
    private val context: Context,
    private val preferences: MidiPreferences,
) {
    private val manager: MidiManager? =
        if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_MIDI)) context.getSystemService(MidiManager::class.java) else null
    private val main = Handler(Looper.getMainLooper())
    private val input = MidiInput(preferences.mapping) { SystemClock.uptimeMillis() }
    private val parser = MidiParser()

    private val _state = MutableStateFlow(MidiState(available = manager != null, mapping = input.mapping))
    val state: StateFlow<MidiState> = _state.asStateFlow()

    private val _actions = MutableSharedFlow<MidiAction>(extraBufferCapacity = 16)
    /** Ações pedidas pelo pedal, já com a proteção contra repetição. */
    val actions: SharedFlow<MidiAction> = _actions.asSharedFlow()

    private var started = false
    private var openInfo: MidiDeviceInfo? = null
    private var device: MidiDevice? = null
    private var port: MidiOutputPort? = null
    /** Abrindo o pedal Bluetooth (a conexão leva alguns segundos). */
    private var bluetoothConnecting = false
    /**
     * Pedal Bluetooth pela conexão direta do app (Android 11 ou mais antigo, como no SF2 Studio);
     * [directName] é o nome dele. Existe desde o começo da conexão; pronto quando
     * [bluetoothConnecting] volta a falso.
     */
    private var direct: BleMidiConnection? = null
    private var directName: String? = null
    /** Nova tentativa de reconectar o pedal Bluetooth (ligado depois, fora de alcance). */
    private val bluetoothRetry = Runnable { connectSavedBluetooth() }

    private val receiver = object : MidiReceiver() {
        override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) {
            val bytes = msg.copyOfRange(offset, offset + count)
            main.post { onBytes(bytes) }
        }
    }

    private val callback = object : MidiManager.DeviceCallback() {
        override fun onDeviceAdded(device: MidiDeviceInfo) = consider(device)

        override fun onDeviceRemoved(device: MidiDeviceInfo) {
            if (device.id == openInfo?.id) {
                Log.i(TAG, "Pedal desconectado: ${nameOf(device)}")
                close()
                connectBest()
                scheduleBluetoothRetry()
            }
        }
    }

    /** Começa a procurar pedais. Sem MIDI no aparelho, não faz nada. */
    @Suppress("DEPRECATION")  // Formas com Executor só existem a partir do Android 13.
    fun start() {
        val manager = manager ?: return
        if (started) return
        started = true
        manager.registerDeviceCallback(callback, main)
        connectBest()
        connectSavedBluetooth()
    }

    /**
     * Pedal escolhido na janela de pareamento do Android (Etapa 4.15.3): fica salvo e o app
     * reconecta nele sozinho daí em diante (ao abrir, ao voltar ao alcance).
     */
    fun connectBluetooth(device: BluetoothDevice) {
        val name = bluetoothNameOf(device)
        preferences.bluetoothAddress = device.address
        preferences.bluetoothName = name
        close()
        openBluetooth(device, name)
    }

    /** Esquece o pedal Bluetooth: desconecta e para de procurar por ele. */
    fun forgetBluetooth() {
        val wasBluetooth = openInfo?.type == MidiDeviceInfo.TYPE_BLUETOOTH || direct != null
        preferences.bluetoothAddress = null
        preferences.bluetoothName = null
        main.removeCallbacks(bluetoothRetry)
        if (wasBluetooth) close()
        publish()
    }

    private fun connectSavedBluetooth() {
        if (manager == null || busy || bluetoothConnecting) return
        val address = preferences.bluetoothAddress ?: return
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        val saved = try {
            if (adapter == null || !adapter.isEnabled || BluetoothMidi.needsConnectPermission(context)) null
            else adapter.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) {
            null
        } catch (e: SecurityException) {
            null
        }
        if (saved == null) {
            scheduleBluetoothRetry()
            return
        }
        openBluetooth(saved, preferences.bluetoothName ?: address)
    }

    private fun scheduleBluetoothRetry() {
        main.removeCallbacks(bluetoothRetry)
        if (preferences.bluetoothAddress != null) main.postDelayed(bluetoothRetry, BLUETOOTH_RETRY_MS)
    }

    private fun openBluetooth(target: BluetoothDevice, name: String) {
        val manager = manager ?: return
        if (USE_DIRECT_BLUETOOTH) {
            openBluetoothDirect(target, name)
            return
        }
        bluetoothConnecting = true
        publish()
        try {
            manager.openBluetoothDevice(target, { opened ->
                bluetoothConnecting = false
                if (opened == null || device != null) {
                    opened?.close()
                    if (opened == null) Log.i(TAG, "Pedal Bluetooth fora de alcance: $name")
                    publish()
                    scheduleBluetoothRetry()
                    return@openBluetoothDevice
                }
                attach(opened, name)
            }, main)
        } catch (e: SecurityException) {
            bluetoothConnecting = false
            Log.w(TAG, "Sem permissão para o Bluetooth", e)
            publish()
        }
    }

    /**
     * Conexão direta (a do SF2 Studio): no Android 11 o MIDI Bluetooth do sistema conecta, mas
     * teclados como o SMK-37 Pro_BLE não mandam nada por ele (testado no tablet, Etapa 4.15.3).
     */
    private fun openBluetoothDirect(target: BluetoothDevice, name: String) {
        bluetoothConnecting = true
        directName = name
        lateinit var connection: BleMidiConnection
        connection = BleMidiConnection(
            context,
            target,
            onReady = {
                if (direct === connection) {
                    bluetoothConnecting = false
                    Log.i(TAG, "Pedal conectado (Bluetooth direto): $name")
                    publish()
                }
            },
            onBytes = { if (direct === connection) onBytes(it) },
            onClosed = {
                if (direct === connection) {
                    if (!bluetoothConnecting) Log.i(TAG, "Pedal desconectado: $name") else Log.i(TAG, "Pedal Bluetooth fora de alcance: $name")
                    direct = null
                    directName = null
                    bluetoothConnecting = false
                    publish()
                    connectBest()
                    scheduleBluetoothRetry()
                }
            },
        )
        direct = connection
        publish()
        connection.connect()
    }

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

    internal fun onBytes(bytes: ByteArray) {
        // Diagnóstico: o que o pedal manda (cada aparelho tem o seu jeito).
        Log.d(TAG, "Recebido: " + bytes.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) })
        parser.parse(bytes) { event ->
            when (val result = input.onEvent(event)) {
                is MidiInputResult.Fire -> _actions.tryEmit(result.action)
                is MidiInputResult.Learned -> preferences.mapping = input.mapping
                MidiInputResult.Ignored -> Unit
            }
        }
        publish()
    }

    @Suppress("DEPRECATION")
    private fun connectBest() {
        val manager = manager ?: return
        if (busy) return
        val usable = manager.devices.filter(::isUsable)
        val remembered = preferences.lastDeviceName
        (usable.firstOrNull { nameOf(it) == remembered } ?: usable.firstOrNull())?.let(::open)
    }

    private fun consider(info: MidiDeviceInfo) {
        if (!busy && isUsable(info)) open(info)
    }

    /** Pedal USB que manda mensagens (porta de saída dele). Bluetooth entra na 4.15.3. */
    private fun isUsable(info: MidiDeviceInfo): Boolean = info.type == MidiDeviceInfo.TYPE_USB && info.outputPortCount > 0

    private fun open(info: MidiDeviceInfo) {
        val manager = manager ?: return
        openInfo = info
        manager.openDevice(info, { opened ->
            if (opened == null || openInfo?.id != info.id) {
                opened?.close()
                return@openDevice
            }
            if (attach(opened, nameOf(info))) preferences.lastDeviceName = nameOf(info)
        }, main)
    }

    /** Liga a porta de saída do pedal aberto ao leitor; falso se ele não tem porta de saída. */
    private fun attach(opened: MidiDevice, name: String): Boolean {
        val output = opened.openOutputPort(0)
        if (output == null) {
            Log.e(TAG, "Pedal sem porta de saída: $name")
            opened.close()
            openInfo = null
            publish()
            return false
        }
        output.connect(receiver)
        openInfo = opened.info
        device = opened
        port = output
        Log.i(TAG, "Pedal conectado: $name")
        publish()
        return true
    }

    /** Já tem pedal (USB ou Bluetooth), conectado ou conectando pela conexão direta. */
    private val busy: Boolean get() = device != null || direct != null

    @Suppress("MissingPermission")  // Nome só com a permissão (Android 12+); sem ela, o endereço.
    private fun bluetoothNameOf(device: BluetoothDevice): String =
        try {
            device.name?.takeIf { it.isNotBlank() } ?: device.address
        } catch (e: SecurityException) {
            device.address
        }

    private fun close() {
        direct?.let {
            it.close()
            direct = null
            directName = null
            bluetoothConnecting = false
        }
        try {
            port?.disconnect(receiver)
            port?.close()
            device?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Erro ao fechar o pedal", e)
        }
        port = null
        device = null
        openInfo = null
        publish()
    }

    private fun publish() {
        _state.value = MidiState(
            available = manager != null,
            connectedName = openInfo?.takeIf { device != null }?.let(::nameOf)
                ?: directName?.takeIf { direct != null && !bluetoothConnecting },
            mapping = input.mapping,
            learning = input.learning,
            lastPress = input.lastPress,
            bluetoothName = preferences.bluetoothName,
            bluetoothConnecting = bluetoothConnecting,
        )
    }

    private fun nameOf(info: MidiDeviceInfo): String {
        val properties = info.properties
        return properties.getString(MidiDeviceInfo.PROPERTY_NAME)
            ?: properties.getString(MidiDeviceInfo.PROPERTY_PRODUCT)
            ?: "MIDI ${info.id}"
    }

    private companion object {
        const val TAG = "TrakvionMidi"
        const val BLUETOOTH_RETRY_MS = 10_000L
        /** Até o Android 11, conexão direta (o padrão do SF2 Studio); do 12 em diante, a do sistema. */
        val USE_DIRECT_BLUETOOTH = Build.VERSION.SDK_INT < Build.VERSION_CODES.S
    }
}
