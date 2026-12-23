package com.matheus.blemidi

/**
 * Bluetooth MIDI do PC (desktop/native/ble): Windows pelo Bluetooth do próprio Windows, Mac pelo
 * CoreBluetooth. A parte em C++ vai dentro do motor do app (já carregado ao abrir). Arquivo igual
 * no SF2 Studio e no Trakvion. Um único [listener] por vez; os avisos chegam em threads do sistema
 * e os pacotes vêm com o envelope BLE-MIDI (quem decodifica é o app).
 */
object NativeBle {
    const val CONNECTING = 1
    const val READY = 2
    const val DISCONNECTED = 3
    const val FAILED = 4
    const val SCAN_STOPPED = 5

    interface Listener {
        /** [paired]: pareado ou já ligado ao sistema (pode não estar se anunciando). */
        fun onDevice(id: String, name: String, midiService: Boolean, paired: Boolean, rssi: Int) = Unit

        /**
         * Detalhe de [CONNECTING]: "" ou "pairing"; de [FAILED]: "unreachable", "noservice",
         * "refused", "off", "denied"; de [SCAN_STOPPED]: "" (fim normal), "off", "noadapter",
         * "denied", "error".
         */
        fun onState(state: Int, detail: String) = Unit

        fun onPacket(packet: ByteArray) = Unit
    }

    @Volatile
    var listener: Listener? = null

    /** Falso se o motor não tem a parte de Bluetooth. */
    val available: Boolean by lazy {
        try {
            nativeInit()
        } catch (e: UnsatisfiedLinkError) {
            false
        }
    }

    fun startScan() {
        if (available) nativeStartScan()
    }

    fun stopScan() {
        if (available) nativeStopScan()
    }

    /** [id]: o que veio em [Listener.onDevice] (endereço no Windows, identificador no Mac). */
    fun connect(id: String) {
        if (available) nativeConnect(id)
    }

    /** Desconecta sem aviso em [Listener.onState]. */
    fun disconnect() {
        if (available) nativeDisconnect()
    }

    @JvmStatic
    private fun onNativeDevice(id: String, name: String, flags: Int, rssi: Int) {
        listener?.onDevice(id, name, flags and 1 != 0, flags and 2 != 0, rssi)
    }

    @JvmStatic
    private fun onNativeState(state: Int, detail: String) {
        listener?.onState(state, detail)
    }

    @JvmStatic
    private fun onNativePacket(packet: ByteArray) {
        listener?.onPacket(packet)
    }

    @JvmStatic private external fun nativeInit(): Boolean
    @JvmStatic private external fun nativeStartScan()
    @JvmStatic private external fun nativeStopScan()
    @JvmStatic private external fun nativeConnect(id: String)
    @JvmStatic private external fun nativeDisconnect()
}
