package com.matheus.trakvion.midi

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.UUID

/**
 * Conexão Bluetooth direta com o pedal (Etapa 4.15.3, a mesma sequência do SF2 Studio): no
 * Android 11 ou mais antigo, o MIDI Bluetooth do próprio sistema conecta e liga as notificações,
 * mas vários teclados e pedais não mandam nada por ele. Aqui o app faz tudo: prioridade alta,
 * pausa (a criptografia termina), descobrir serviços, pacotes maiores (MTU), ler o canal MIDI,
 * ligar as notificações e conferir que o pedal aceitou (se recusar por falta de pareamento,
 * pareia e tenta de novo). Callbacks na thread principal; [onBytes] recebe MIDI comum.
 */
@SuppressLint("MissingPermission")  // Quem chama confere a permissão (Android 12+); até o 11 é só BLUETOOTH.
class BleMidiConnection(
    private val context: Context,
    private val device: BluetoothDevice,
    private val onReady: () -> Unit,
    private val onBytes: (ByteArray) -> Unit,
    /** Caiu ou não conectou (fora de alcance, desligado). Depois disso, a conexão já está fechada. */
    private val onClosed: () -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private var midi: BluetoothGattCharacteristic? = null
    private var bondRetried = false
    private var ready = false
    private var closed = false
    private var packets = 0

    fun connect() {
        gatt = try {
            device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: SecurityException) {
            Log.w(TAG, "Sem permissão para o Bluetooth", e)
            null
        }
        if (gatt == null) main.post { finish() }
    }

    /** Fecha sem avisar [onClosed] (o app pediu). */
    fun close() {
        closed = true
        main.removeCallbacksAndMessages(null)
        release()
    }

    private fun release() {
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Erro ao fechar o Bluetooth", e)
        }
        gatt = null
    }

    private fun finish() {
        if (closed) return
        closed = true
        release()
        onClosed()
    }

    private fun readChannel(gatt: BluetoothGatt) {
        val ch = midi ?: return
        val ok = try { gatt.readCharacteristic(ch) } catch (e: Exception) { false }
        Log.i(TAG, "4/5 lendo o canal MIDI: $ok")
        if (!ok) enableNotifications(gatt)
    }

    @Suppress("DEPRECATION")  // writeDescriptor(descriptor, value) só existe a partir do Android 13.
    private fun enableNotifications(gatt: BluetoothGatt) {
        val ch = midi ?: return
        gatt.setCharacteristicNotification(ch, true)
        val descriptor = ch.getDescriptor(CLIENT_CONFIG)
        if (descriptor == null) {
            Log.e(TAG, "5/5 o pedal não tem o descritor de notificações")
            finish()
            return
        }
        descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        Log.i(TAG, "5/5 ligando notificações: ${gatt.writeDescriptor(descriptor)}")
    }

    private fun onPacket(packet: ByteArray) {
        if (++packets <= 30) Log.d(TAG, "Pacote #$packets: " + packet.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) })
        val bytes = BleMidiDecoder.decode(packet)
        if (bytes.isNotEmpty()) onBytes(bytes)
    }

    // Tudo passa para a thread principal: o sistema chama numa thread dele.
    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                if (closed) return@post
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    Log.i(TAG, "1/5 conectado (status $status, pareamento ${g.device.bondState})")
                    try { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) } catch (_: Exception) {}
                    main.postDelayed({ if (!closed) Log.i(TAG, "2/5 descobrindo serviços: ${g.discoverServices()}") }, DISCOVER_DELAY_MS)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    Log.i(TAG, "Desconectado (status $status)")
                    finish()
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post {
                if (closed) return@post
                val ch = g.getService(MIDI_SERVICE)?.getCharacteristic(MIDI_CHARACTERISTIC)
                if (status != BluetoothGatt.GATT_SUCCESS || ch == null) {
                    Log.e(TAG, "2/5 serviço MIDI não encontrado (status $status)")
                    finish()
                    return@post
                }
                midi = ch
                val ok = try { g.requestMtu(MTU) } catch (e: Exception) { false }
                Log.i(TAG, "3/5 pedindo MTU: $ok")
                if (!ok) readChannel(g)
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            main.post {
                if (closed) return@post
                Log.i(TAG, "3/5 MTU = $mtu (status $status)")
                readChannel(g)
            }
        }

        @Deprecated("Android 12 ou menos")
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            main.post { if (!closed) enableNotifications(g) }
        }

        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            main.post { if (!closed) enableNotifications(g) }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            main.post {
                if (closed) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    Log.i(TAG, "5/5 o pedal aceitou mandar os sinais")
                    if (!ready) {
                        ready = true
                        onReady()
                    }
                    return@post
                }
                Log.e(TAG, "5/5 o pedal recusou (status $status)")
                if (bondRetried) {
                    finish()
                    return@post
                }
                // Recusa por falta de pareamento/criptografia: pareia e tenta mais uma vez.
                bondRetried = true
                try { if (g.device.bondState != BluetoothDevice.BOND_BONDED) g.device.createBond() } catch (_: Exception) {}
                main.postDelayed({ if (!closed) enableNotifications(g) }, BOND_RETRY_MS)
            }
        }

        @Deprecated("Android 12 ou menos")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val packet = characteristic.value?.copyOf() ?: return
            main.post { if (!closed) onPacket(packet) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            val packet = value.copyOf()
            main.post { if (!closed) onPacket(packet) }
        }
    }

    private companion object {
        const val TAG = "TrakvionMidi"
        val MIDI_SERVICE: UUID = UUID.fromString("03B80E5A-EDE8-4B33-A751-6CE34EC4C700")
        val MIDI_CHARACTERISTIC: UUID = UUID.fromString("7772E5DB-3868-4112-A1A9-F2669D106BF3")
        val CLIENT_CONFIG: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val DISCOVER_DELAY_MS = 600L
        const val BOND_RETRY_MS = 4_000L
        const val MTU = 185
    }
}
