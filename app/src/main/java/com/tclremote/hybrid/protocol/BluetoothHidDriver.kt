package com.tclremote.hybrid.protocol

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.text.Normalizer
import java.util.concurrent.Executors

class BluetoothHidDriver(
    private val context: Context,
    private val onStatusChange: (connectedDeviceName: String?, message: String) -> Unit
) : RemoteDriver {

    override val mode = ConnectionMode.BLUETOOTH

    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val btAdapter: BluetoothAdapter? get() = btManager?.adapter
    private val sendExecutor = Executors.newSingleThreadExecutor()

    private var hidDevice: BluetoothHidDevice? = null
    private var connectedDevice: BluetoothDevice? = null
    private var isAppRegistered = false

    companion object {
        private const val REPORT_ID_KEYBOARD = 1
        private const val REPORT_ID_CONSUMER = 2

        // Descritor HID combinado: Teclado (ID 1) + Controle Multimídia/TV (ID 2)
        private val HID_REPORT_DESCRIPTOR = byteArrayOf(
            // === Report ID 1: Keyboard ===
            0x05.toByte(), 0x01.toByte(),       // Usage Page (Generic Desktop)
            0x09.toByte(), 0x06.toByte(),       // Usage (Keyboard)
            0xA1.toByte(), 0x01.toByte(),       // Collection (Application)
            0x85.toByte(), 0x01.toByte(),       //   Report ID (1)
            0x05.toByte(), 0x07.toByte(),       //   Usage Page (Key Codes)
            0x19.toByte(), 0xE0.toByte(),       //   Usage Minimum (224)
            0x29.toByte(), 0xE7.toByte(),       //   Usage Maximum (231)
            0x15.toByte(), 0x00.toByte(),       //   Logical Minimum (0)
            0x25.toByte(), 0x01.toByte(),       //   Logical Maximum (1)
            0x75.toByte(), 0x01.toByte(),       //   Report Size (1)
            0x95.toByte(), 0x08.toByte(),       //   Report Count (8)
            0x81.toByte(), 0x02.toByte(),       //   Input (Data, Variable, Absolute)
            0x95.toByte(), 0x01.toByte(),       //   Report Count (1)
            0x75.toByte(), 0x08.toByte(),       //   Report Size (8)
            0x81.toByte(), 0x01.toByte(),       //   Input (Constant)
            0x95.toByte(), 0x06.toByte(),       //   Report Count (6)
            0x75.toByte(), 0x08.toByte(),       //   Report Size (8)
            0x15.toByte(), 0x00.toByte(),       //   Logical Minimum (0)
            0x25.toByte(), 0x65.toByte(),       //   Logical Maximum (101)
            0x05.toByte(), 0x07.toByte(),       //   Usage Page (Key Codes)
            0x19.toByte(), 0x00.toByte(),       //   Usage Minimum (0)
            0x29.toByte(), 0x65.toByte(),       //   Usage Maximum (101)
            0x81.toByte(), 0x00.toByte(),       //   Input (Data, Array)
            0xC0.toByte(),                      // End Collection

            // === Report ID 2: Consumer Control (TV / Mídia) ===
            0x05.toByte(), 0x0C.toByte(),       // Usage Page (Consumer)
            0x09.toByte(), 0x01.toByte(),       // Usage (Consumer Control)
            0xA1.toByte(), 0x01.toByte(),       // Collection (Application)
            0x85.toByte(), 0x02.toByte(),       //   Report ID (2)
            0x19.toByte(), 0x00.toByte(),       //   Usage Minimum (0x0000)
            0x2A.toByte(), 0xFF.toByte(), 0x03.toByte(), // Usage Maximum (0x03FF)
            0x15.toByte(), 0x00.toByte(),       //   Logical Minimum (0)
            0x26.toByte(), 0xFF.toByte(), 0x03.toByte(), // Logical Maximum (0x03FF)
            0x75.toByte(), 0x10.toByte(),       //   Report Size (16 bits)
            0x95.toByte(), 0x01.toByte(),       //   Report Count (1)
            0x81.toByte(), 0x00.toByte(),       //   Input (Data, Array)
            0xC0.toByte()                       // End Collection
        )
    }

    private val hidCallback = object : BluetoothHidDevice.Callback() {
        @SuppressLint("MissingPermission")
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            isAppRegistered = registered
            if (registered) {
                if (pluggedDevice != null) {
                    hidDevice?.connect(pluggedDevice)
                }
                onStatusChange(connectedDevice?.name, "Bluetooth HID ativo — pronto para conectar")
            } else {
                connectedDevice = null
                onStatusChange(null, "Perfil Bluetooth HID desativado")
            }
        }

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChanged(device: BluetoothDevice?, state: Int) {
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    connectedDevice = device
                    onStatusChange(device?.name ?: "TV TCL", "Conectado via Bluetooth: ${device?.name ?: "TV"}")
                }
                BluetoothProfile.STATE_CONNECTING -> {
                    onStatusChange(null, "Conectando a ${device?.name ?: "TV"}...")
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (connectedDevice?.address == device?.address) {
                        connectedDevice = null
                    }
                    onStatusChange(null, "Bluetooth desconectado")
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onGetReport(device: BluetoothDevice?, type: Byte, id: Byte, bufferSize: Int) {
            val empty = ByteArray(if (id.toInt() == REPORT_ID_KEYBOARD) 8 else 2)
            hidDevice?.replyReport(device, type, id, empty)
        }
    }

    private val profileListener = object : BluetoothProfile.ServiceListener {
        @SuppressLint("MissingPermission")
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
            if (profile == BluetoothProfile.HID_DEVICE && proxy is BluetoothHidDevice) {
                hidDevice = proxy
                registerHidApp()
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.HID_DEVICE) {
                hidDevice = null
                connectedDevice = null
                isAppRegistered = false
                onStatusChange(null, "Serviço Bluetooth HID desconectado")
            }
        }
    }

    override fun isHardwareAvailable(): Boolean = btAdapter != null

    fun hasPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun isBluetoothEnabled(): Boolean = btAdapter?.isEnabled == true

    @SuppressLint("MissingPermission")
    fun startService() {
        val adapter = btAdapter
        if (adapter == null) {
            onStatusChange(null, "Bluetooth indisponível neste aparelho")
            return
        }
        if (!hasPermissions()) {
            onStatusChange(null, "Permissão de Bluetooth necessária")
            return
        }
        if (!adapter.isEnabled) {
            onStatusChange(null, "Ative o Bluetooth do celular")
            return
        }
        if (hidDevice != null) {
            if (!isAppRegistered) registerHidApp()
            return
        }
        adapter.getProfileProxy(context, profileListener, BluetoothProfile.HID_DEVICE)
    }

    @SuppressLint("MissingPermission")
    private fun registerHidApp() {
        val sdp = BluetoothHidDeviceAppSdpSettings(
            "TCL Controle",
            "Controle Remoto Bluetooth",
            "TCLRemote",
            BluetoothHidDevice.SUBCLASS1_KEYBOARD,
            HID_REPORT_DESCRIPTOR
        )
        hidDevice?.registerApp(sdp, null, null, context.mainExecutor, hidCallback)
    }

    @SuppressLint("MissingPermission")
    fun getBondedDevices(): List<BluetoothDevice> {
        if (!hasPermissions()) return emptyList()
        return btAdapter?.bondedDevices?.toList()?.sortedBy { it.name ?: it.address } ?: emptyList()
    }

    @SuppressLint("MissingPermission")
    fun connectTo(device: BluetoothDevice) {
        if (!hasPermissions()) return
        if (!isAppRegistered) startService()
        val ok = hidDevice?.connect(device) ?: false
        if (ok) {
            onStatusChange(null, "Conectando a ${device.name ?: device.address}...")
        } else {
            onStatusChange(null, "Não foi possível iniciar conexão com ${device.name ?: "dispositivo"}")
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        if (!hasPermissions()) return
        connectedDevice?.let { hidDevice?.disconnect(it) }
    }

    @SuppressLint("MissingPermission")
    fun release() {
        try {
            if (hasPermissions() && isAppRegistered) {
                hidDevice?.unregisterApp()
            }
            hidDevice?.let { btAdapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, it) }
        } catch (_: Exception) {
        } finally {
            hidDevice = null
            connectedDevice = null
            isAppRegistered = false
        }
    }

    override fun sendKey(key: RemoteKey): String {
        if (!hasPermissions()) return "Conceda permissão de Bluetooth primeiro"
        if (!isBluetoothEnabled()) return "Ative o Bluetooth do celular"
        val device = connectedDevice ?: return "Conecte à TV TCL usando o botão abaixo"

        return when (key) {
            // Navegação padrão via Keyboard HID (D-Pad)
            RemoteKey.UP -> sendKeyboardCode(device, 0x52, "Cima")
            RemoteKey.DOWN -> sendKeyboardCode(device, 0x51, "Baixo")
            RemoteKey.LEFT -> sendKeyboardCode(device, 0x50, "Esquerda")
            RemoteKey.RIGHT -> sendKeyboardCode(device, 0x4F, "Direita")

            // Comandos TV/Android TV via Consumer Control HID
            RemoteKey.OK -> sendConsumerCode(device, 0x0041, "OK")
            RemoteKey.BACK -> sendConsumerCode(device, 0x0224, "Voltar")
            RemoteKey.HOME -> sendConsumerCode(device, 0x0223, "Home")
            RemoteKey.MENU -> sendConsumerCode(device, 0x0040, "Menu")
            RemoteKey.POWER -> sendConsumerCode(device, 0x0030, "Power (Standby)")
            RemoteKey.VOL_UP -> sendConsumerCode(device, 0x00E9, "Vol +")
            RemoteKey.VOL_DOWN -> sendConsumerCode(device, 0x00EA, "Vol -")
            RemoteKey.MUTE -> sendConsumerCode(device, 0x00E2, "Mudo")
            RemoteKey.CH_UP -> sendConsumerCode(device, 0x009C, "CH +")
            RemoteKey.CH_DOWN -> sendConsumerCode(device, 0x009D, "CH -")
            RemoteKey.ASSISTANT -> sendConsumerCode(device, 0x0221, "Busca / Assistente")
            RemoteKey.SETTINGS -> sendConsumerCode(device, 0x0183, "Configurações")
            RemoteKey.INPUT -> sendConsumerCode(device, 0x0082, "Input")
            RemoteKey.KEYBOARD -> "Use o teclado pop-up para digitar"
            RemoteKey.NETFLIX, RemoteKey.GLOBOPLAY -> "Atalho ${key.name}: será ativado no modo Wi-Fi"
        }
    }

    @SuppressLint("MissingPermission")
    fun sendText(rawText: String, pressEnterAtEnd: Boolean = false): String {
        val device = connectedDevice ?: return "Conecte à TV TCL via Bluetooth primeiro"
        val normalized = Normalizer.normalize(rawText, Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")

        sendExecutor.execute {
            for (ch in normalized) {
                val mapped = charToHidKey(ch) ?: continue
                val report = byteArrayOf(mapped.first.toByte(), 0, mapped.second.toByte(), 0, 0, 0, 0, 0)
                hidDevice?.sendReport(device, REPORT_ID_KEYBOARD, report)
                Thread.sleep(30)
                hidDevice?.sendReport(device, REPORT_ID_KEYBOARD, ByteArray(8))
                Thread.sleep(25)
            }
            if (pressEnterAtEnd) {
                val enterReport = byteArrayOf(0, 0, 0x28, 0, 0, 0, 0, 0)
                hidDevice?.sendReport(device, REPORT_ID_KEYBOARD, enterReport)
                Thread.sleep(35)
                hidDevice?.sendReport(device, REPORT_ID_KEYBOARD, ByteArray(8))
            }
        }
        return "Texto enviado para a TV"
    }

    @SuppressLint("MissingPermission")
    fun sendBackspace(): String {
        val device = connectedDevice ?: return "Conecte à TV TCL via Bluetooth primeiro"
        return sendKeyboardCode(device, 0x2A, "Apagar")
    }

    @SuppressLint("MissingPermission")
    private fun sendKeyboardCode(device: BluetoothDevice, keyCode: Int, label: String): String {
        sendExecutor.execute {
            val press = byteArrayOf(0, 0, keyCode.toByte(), 0, 0, 0, 0, 0)
            hidDevice?.sendReport(device, REPORT_ID_KEYBOARD, press)
            Thread.sleep(40)
            hidDevice?.sendReport(device, REPORT_ID_KEYBOARD, ByteArray(8))
            Thread.sleep(20)
        }
        return "BT enviado: $label"
    }

    @SuppressLint("MissingPermission")
    private fun sendConsumerCode(device: BluetoothDevice, usage: Int, label: String): String {
        sendExecutor.execute {
            val press = byteArrayOf((usage and 0xFF).toByte(), ((usage shr 8) and 0xFF).toByte())
            hidDevice?.sendReport(device, REPORT_ID_CONSUMER, press)
            Thread.sleep(45)
            hidDevice?.sendReport(device, REPORT_ID_CONSUMER, byteArrayOf(0, 0))
            Thread.sleep(20)
        }
        return "BT enviado: $label"
    }

    private fun charToHidKey(ch: Char): Pair<Int, Int>? = when (ch) {
        in 'a'..'z' -> 0x00 to (0x04 + (ch - 'a'))
        in 'A'..'Z' -> 0x02 to (0x04 + (ch - 'A'))
        in '1'..'9' -> 0x00 to (0x1E + (ch - '1'))
        '0' -> 0x00 to 0x27
        ' ' -> 0x00 to 0x2C
        '\n' -> 0x00 to 0x28
        '-' -> 0x00 to 0x2D
        '_' -> 0x02 to 0x2D
        '.' -> 0x00 to 0x37
        ',' -> 0x00 to 0x36
        '/' -> 0x00 to 0x38
        '@' -> 0x02 to 0x1F
        else -> null
    }
}
