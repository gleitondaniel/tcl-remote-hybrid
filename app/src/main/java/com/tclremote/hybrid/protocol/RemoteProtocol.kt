package com.tclremote.hybrid.protocol

enum class ConnectionMode(val label: String) {
    WIFI("Wi-Fi"),
    BLUETOOTH("Bluetooth"),
    IR("IR")
}

enum class RemoteKey {
    POWER, SETTINGS,
    HOME, MENU,
    UP, DOWN, LEFT, RIGHT, OK,
    BACK, INPUT,
    ASSISTANT, KEYBOARD,
    VOL_UP, MUTE, VOL_DOWN,
    CH_UP, CH_DOWN,
    NETFLIX, GLOBOPLAY
}

interface RemoteDriver {
    val mode: ConnectionMode
    fun isHardwareAvailable(): Boolean
    fun sendKey(key: RemoteKey): String
}
