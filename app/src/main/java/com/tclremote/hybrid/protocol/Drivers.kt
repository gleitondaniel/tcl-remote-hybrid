package com.tclremote.hybrid.protocol

import android.bluetooth.BluetoothManager
import android.content.Context
import android.hardware.ConsumerIrManager

class IrRemoteDriver(context: Context) : RemoteDriver {
    override val mode = ConnectionMode.IR
    private val irManager = context.getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager

    // Códigos base RCA/TCL (38 kHz). Podem ser ajustados conforme a série da TV TCL.
    private val rcaCommands = mapOf(
        RemoteKey.POWER to 0x2A,
        RemoteKey.SETTINGS to 0xD8,
        RemoteKey.HOME to 0xF7,
        RemoteKey.MENU to 0x5B,
        RemoteKey.UP to 0xA6,
        RemoteKey.DOWN to 0xA7,
        RemoteKey.LEFT to 0xA9,
        RemoteKey.RIGHT to 0xA8,
        RemoteKey.OK to 0x0B,
        RemoteKey.BACK to 0x2F,
        RemoteKey.INPUT to 0x5C,
        RemoteKey.VOL_UP to 0xD0,
        RemoteKey.VOL_DOWN to 0xD1,
        RemoteKey.MUTE to 0xC0,
        RemoteKey.CH_UP to 0xD2,
        RemoteKey.CH_DOWN to 0xD3
    )

    override fun isHardwareAvailable(): Boolean = irManager?.hasIrEmitter() == true

    override fun sendKey(key: RemoteKey): String {
        val manager = irManager
        if (manager == null || !manager.hasIrEmitter()) {
            return "Este celular não possui emissor IR"
        }
        val cmd = rcaCommands[key] ?: return "IR: tecla ${key.name} ainda não mapeada"
        return try {
            manager.transmit(38000, buildRcaPattern(address = 0x0F, command = cmd))
            "IR enviado: ${key.name}"
        } catch (e: Exception) {
            "Erro IR: ${e.localizedMessage}"
        }
    }

    // Gera pulsos no padrão RCA (comum em TVs Semp TCL no Brasil)
    private fun buildRcaPattern(address: Int, command: Int): IntArray {
        val pulses = mutableListOf(4000, 4000)
        fun appendBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                pulses.add(500)
                pulses.add(if (((value shr i) and 1) == 1) 2000 else 1000)
            }
        }
        appendBits(address, 4)
        appendBits(command, 8)
        appendBits(address.inv() and 0x0F, 4)
        appendBits(command.inv() and 0xFF, 8)
        pulses.add(500)
        pulses.add(8000)
        return pulses.toIntArray()
    }
}

class BluetoothHidDriver(context: Context) : RemoteDriver {
    override val mode = ConnectionMode.BLUETOOTH
    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager

    override fun isHardwareAvailable(): Boolean = btManager?.adapter != null

    override fun sendKey(key: RemoteKey): String {
        if (!isHardwareAvailable()) return "Bluetooth indisponível neste aparelho"
        // Etapa 2: conectar BluetoothHidDevice.sendReport() com HID Report Descriptor
        return "BT HID pronto para parear (${key.name})"
    }
}

class WifiRemoteDriver(private val context: Context) : RemoteDriver {
    override val mode = ConnectionMode.WIFI

    override fun isHardwareAvailable(): Boolean = true

    override fun sendKey(key: RemoteKey): String {
        // Etapa 3: descoberta mDNS (_androidtvremote2._tcp) + envio TLS/Protobuf
        return "Wi-Fi pronto para conectar (${key.name})"
    }
}
