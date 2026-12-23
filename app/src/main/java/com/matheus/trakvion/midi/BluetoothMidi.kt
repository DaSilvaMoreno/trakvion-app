package com.matheus.trakvion.midi

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Build
import android.os.Parcelable
import android.os.ParcelUuid

/**
 * Pareamento do pedal Bluetooth (Etapa 4.15.3, recomendação D): a janela do próprio Android
 * (CompanionDeviceManager) lista os aparelhos Bluetooth MIDI por perto e o músico escolhe; o app
 * não precisa da permissão de localização que uma busca Bluetooth comum pediria.
 */
object BluetoothMidi {
    /** Serviço "MIDI sobre Bluetooth LE" (padrão da MIDI Association). */
    private val MIDI_SERVICE: ParcelUuid = ParcelUuid.fromString("03B80E5A-EDE8-4B33-A751-6CE34EC4C700")

    /**
     * Abre a busca. [showAll]: todos os aparelhos Bluetooth LE (alguns pedais não anunciam o
     * serviço MIDI). [onChooser] recebe a janela de escolha para a tela abrir; [onFailure], o
     * motivo quando não dá.
     */
    @Suppress("DEPRECATION")  // onDeviceFound(IntentSender): a forma nova só existe a partir do Android 13.
    fun startPairing(activity: Activity, showAll: Boolean, onChooser: (IntentSender) -> Unit, onFailure: (CharSequence?) -> Unit) {
        val manager = activity.getSystemService(CompanionDeviceManager::class.java)
        if (manager == null || !activity.packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP)) {
            onFailure(null)
            return
        }
        val filter = BluetoothLeDeviceFilter.Builder().apply {
            if (!showAll) setScanFilter(ScanFilter.Builder().setServiceUuid(MIDI_SERVICE).build())
        }.build()
        val request = AssociationRequest.Builder().addDeviceFilter(filter).setSingleDevice(false).build()
        manager.associate(request, object : CompanionDeviceManager.Callback() {
            override fun onDeviceFound(chooserLauncher: IntentSender) = onChooser(chooserLauncher)
            override fun onFailure(error: CharSequence?) = onFailure(error)
        }, null)
    }

    /** O pedal escolhido na janela do Android (resultado dela). */
    @Suppress("DEPRECATION")
    fun deviceFrom(data: Intent?): BluetoothDevice? =
        when (val extra = data?.getParcelableExtra<Parcelable>(CompanionDeviceManager.EXTRA_DEVICE)) {
            is ScanResult -> extra.device
            is BluetoothDevice -> extra
            else -> null
        }

    /** Bluetooth do aparelho ligado (desligado, a busca não acha nada e a janela nem abre). */
    fun isBluetoothOn(context: Context): Boolean =
        context.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter?.isEnabled == true

    /** Pedido do próprio Android para ligar o Bluetooth (o músico toca em Permitir). */
    fun enableRequest(): Intent = Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE)

    /** Android 12 ou mais novo: conectar ao pedal pede "Aparelhos próximos" (BLUETOOTH_CONNECT). */
    fun needsConnectPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED

    const val CONNECT_PERMISSION = "android.permission.BLUETOOTH_CONNECT"
}
