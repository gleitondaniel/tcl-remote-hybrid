package com.tclremote.hybrid.protocol

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.text.Normalizer
import java.util.Calendar
import java.util.concurrent.Executors
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

data class DiscoveredTv(
    val name: String,
    val host: String,
    val port: Int = 6466
)

class WifiRemoteDriver(
    private val context: Context,
    private val onStatusChange: (connectedTvName: String?, isConnected: Boolean, message: String) -> Unit,
    private val onPinRequested: (tv: DiscoveredTv) -> Unit,
    private val onDevicesUpdated: (List<DiscoveredTv>) -> Unit
) : RemoteDriver {

    override val mode = ConnectionMode.WIFI

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newCachedThreadPool()
    private val writeExecutor = Executors.newSingleThreadExecutor()
    private val prefs = context.getSharedPreferences("tcl_wifi_remote_prefs", Context.MODE_PRIVATE)
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager

    @Volatile private var remoteSocket: SSLSocket? = null
    @Volatile private var remoteOut: OutputStream? = null
    @Volatile private var isConnectedFlag = false
    @Volatile private var currentTv: DiscoveredTv? = null

    @Volatile private var pairingSocket: SSLSocket? = null
    @Volatile private var pairingServerCert: X509Certificate? = null
    @Volatile private var pairingTargetTv: DiscoveredTv? = null

    @Volatile private var imeCounter: Int = -1
    @Volatile private var fieldCounter: Int = -1

    private val discoveredMap = LinkedHashMap<String, DiscoveredTv>()
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    companion object {
        private const val KEY_ALIAS = "tcl_remote_v2_client_cert"
        private const val SERVICE_TYPE = "_androidtvremote2._tcp."
        private const val PAIRING_PORT = 6467
        private const val REMOTE_PORT = 6466
        private const val KEY_SAVED_HOST = "saved_tv_host"
        private const val KEY_SAVED_NAME = "saved_tv_name"
    }

    override fun isHardwareAvailable(): Boolean = true

    fun isConnected(): Boolean = isConnectedFlag

    fun getSavedTv(): DiscoveredTv? {
        val host = prefs.getString(KEY_SAVED_HOST, null)?.takeIf { it.isNotBlank() } ?: return null
        val name = prefs.getString(KEY_SAVED_NAME, null) ?: "TV TCL ($host)"
        return DiscoveredTv(name = name, host = host, port = REMOTE_PORT)
    }

    private fun saveTv(tv: DiscoveredTv) {
        prefs.edit()
            .putString(KEY_SAVED_HOST, tv.host)
            .putString(KEY_SAVED_NAME, tv.name)
            .apply()
    }

    private fun notifyStatus(name: String?, connected: Boolean, msg: String) {
        isConnectedFlag = connected
        mainHandler.post { onStatusChange(name, connected, msg) }
    }

    // === Descoberta mDNS na rede local ===

    @Suppress("DEPRECATION")
    fun startDiscovery() {
        stopDiscovery()
        discoveredMap.clear()
        getSavedTv()?.let { discoveredMap[it.host] = it }
        mainHandler.post { onDevicesUpdated(discoveredMap.values.toList()) }

        val manager = nsdManager ?: return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}

            override fun onServiceFound(service: NsdServiceInfo) {
                if (!service.serviceType.contains("androidtvremote2")) return
                try {
                    manager.resolveService(service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}

                        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                            val hostAddr = serviceInfo.host
                            if (hostAddr is Inet4Address) {
                                val ip = hostAddr.hostAddress ?: return
                                val tv = DiscoveredTv(
                                    name = serviceInfo.serviceName ?: "TV TCL",
                                    host = ip,
                                    port = if (serviceInfo.port > 0) serviceInfo.port else REMOTE_PORT
                                )
                                synchronized(discoveredMap) {
                                    discoveredMap[ip] = tv
                                    val list = discoveredMap.values.toList()
                                    mainHandler.post { onDevicesUpdated(list) }
                                }
                            }
                        }
                    })
                } catch (_: Exception) {
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { stopDiscovery() }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) { stopDiscovery() }
        }

        discoveryListener = listener
        try {
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Exception) {
        }
    }

    fun stopDiscovery() {
        val listener = discoveryListener ?: return
        discoveryListener = null
        try {
            nsdManager?.stopServiceDiscovery(listener)
        } catch (_: Exception) {
        }
    }

    // === Certificado TLS nativo (AndroidKeyStore) ===

    private fun getOrCreateKeyMaterial(): Pair<PrivateKey, X509Certificate> {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!ks.containsAlias(KEY_ALIAS)) {
            val now = Calendar.getInstance()
            val end = Calendar.getInstance().apply { add(Calendar.YEAR, 25) }
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY or KeyProperties.PURPOSE_DECRYPT
            )
                .setKeySize(2048)
                .setDigests(
                    KeyProperties.DIGEST_NONE,
                    KeyProperties.DIGEST_SHA1,
                    KeyProperties.DIGEST_SHA256,
                    KeyProperties.DIGEST_SHA384,
                    KeyProperties.DIGEST_SHA512
                )
                .setSignaturePaddings(
                    KeyProperties.SIGNATURE_PADDING_RSA_PKCS1,
                    KeyProperties.SIGNATURE_PADDING_RSA_PSS
                )
                .setEncryptionPaddings(
                    KeyProperties.ENCRYPTION_PADDING_NONE,
                    KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1
                )
                .setCertificateSubject(X500Principal("CN=TCL Controle"))
                .setCertificateSerialNumber(BigInteger.valueOf(System.currentTimeMillis()))
                .setCertificateNotBefore(now.time)
                .setCertificateNotAfter(end.time)
                .build()

            val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore")
            kpg.initialize(spec)
            kpg.generateKeyPair()
        }
        val privateKey = ks.getKey(KEY_ALIAS, null) as PrivateKey
        val cert = ks.getCertificate(KEY_ALIAS) as X509Certificate
        return privateKey to cert
    }

    private fun openTlsSocket(host: String, port: Int, serverCertOut: Array<X509Certificate?>): SSLSocket {
        val (privateKey, clientCert) = getOrCreateKeyMaterial()

        val keyManager = object : X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(KEY_ALIAS)
            override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = KEY_ALIAS
            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
            override fun getCertificateChain(alias: String?) = arrayOf(clientCert)
            override fun getPrivateKey(alias: String?) = privateKey
        }

        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (!chain.isNullOrEmpty()) {
                    serverCertOut[0] = chain[0]
                }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(arrayOf(keyManager), arrayOf<TrustManager>(trustManager), SecureRandom())

        val socket = sslContext.socketFactory.createSocket() as SSLSocket
        socket.connect(InetSocketAddress(host, port), 6000)
        socket.soTimeout = 20000
        socket.startHandshake()
        return socket
    }

    // === Etapa A: Conexão direta (ou cai para Pareamento PIN se TV recusar) ===

    fun connectOrPair(tv: DiscoveredTv, forcePair: Boolean = false) {
        if (forcePair) {
            startPairing(tv)
            return
        }
        connectRemote(tv, fallbackToPair = true)
    }

    private fun connectRemote(tv: DiscoveredTv, fallbackToPair: Boolean) {
        disconnect()
        currentTv = tv
        notifyStatus(null, false, "Conectando Wi-Fi em ${tv.name}...")

        ioExecutor.execute {
            try {
                val serverCertHolder = arrayOfNulls<X509Certificate>(1)
                val socket = openTlsSocket(tv.host, tv.port, serverCertHolder)
                socket.soTimeout = 0 // mantém conexão aberta recebendo pings
                remoteSocket = socket
                remoteOut = socket.outputStream
                val input = socket.inputStream

                var handshakeDone = false

                while (remoteSocket === socket && !socket.isClosed) {
                    val payload = readFramed(input)
                    val fields = ProtoReader.parseFields(payload)

                    // Campo 1: RemoteConfigure vindo da TV
                    if (fields.containsKey(1)) {
                        sendRemoteConfigure()
                    }
                    // Campo 2: RemoteSetActive vindo da TV
                    if (fields.containsKey(2)) {
                        sendRemoteSetActive()
                        if (!handshakeDone) {
                            handshakeDone = true
                            saveTv(tv)
                            notifyStatus(tv.name, true, "Conectado via Wi-Fi: ${tv.name}")
                        }
                    }
                    // Campo 8: RemotePingRequest -> responder imediatamente com Campo 9
                    fields[8]?.let { pingBytes ->
                        val pingVal = ProtoReader.readVarintField(pingBytes, 1) ?: 0
                        sendRemotePingResponse(pingVal)
                    }
                    // Campo 20/21: atualização de teclado IME da TV
                    fields[20]?.let { parseImeStatus(it, isShowRequest = false) }
                    fields[21]?.let { parseImeStatus(it, isShowRequest = true) }
                }
            } catch (e: Exception) {
                val wasConnected = isConnectedFlag
                closeRemoteSocket()
                if (!wasConnected && fallbackToPair) {
                    notifyStatus(null, false, "TV exige pareamento — solicitando PIN...")
                    startPairing(tv)
                } else {
                    notifyStatus(null, false, "Wi-Fi desconectado (${e.javaClass.simpleName})")
                }
            }
        }
    }

    // === Etapa B: Pareamento por código PIN na porta 6467 ===

    fun startPairing(tv: DiscoveredTv) {
        disconnect()
        cancelPairing()
        pairingTargetTv = tv
        notifyStatus(null, false, "Solicitando PIN na tela de ${tv.name}...")

        ioExecutor.execute {
            try {
                val serverCertHolder = arrayOfNulls<X509Certificate>(1)
                val socket = openTlsSocket(tv.host, PAIRING_PORT, serverCertHolder)
                pairingSocket = socket
                pairingServerCert = serverCertHolder[0]

                val out = socket.outputStream
                val input = socket.inputStream

                // 1. PairingRequest
                val reqPayload = ProtoWriter()
                    .writeString(1, "com.tclremote.hybrid")
                    .writeString(2, "TCL Controle")
                    .toByteArray()
                writeFramed(out, buildPairingEnvelope(10, reqPayload))
                val reqAck = ProtoReader.parseFields(readFramed(input))
                val reqStatus = reqAck[2]?.let { ProtoReader.decodeVarint(it) } ?: 0
                if (reqStatus != 200) throw IllegalStateException("TV recusou PairingRequest ($reqStatus)")

                // 2. PairingOption (HEX 6 dígitos, client = INPUT)
                val encoding = ProtoWriter().writeVarint(1, 3).writeVarint(2, 6).toByteArray()
                val optPayload = ProtoWriter()
                    .writeBytes(1, encoding)
                    .writeVarint(3, 1)
                    .toByteArray()
                writeFramed(out, buildPairingEnvelope(20, optPayload))
                readFramed(input) // PairingOption da TV

                // 3. PairingConfiguration
                val cfgPayload = ProtoWriter()
                    .writeBytes(1, encoding)
                    .writeVarint(2, 1)
                    .toByteArray()
                writeFramed(out, buildPairingEnvelope(30, cfgPayload))
                val cfgAck = ProtoReader.parseFields(readFramed(input))
                val cfgStatus = cfgAck[2]?.let { ProtoReader.decodeVarint(it) } ?: 0
                if (cfgStatus != 200) throw IllegalStateException("TV recusou Configuration ($cfgStatus)")

                // Neste momento o código de 6 caracteres aparece na TV!
                notifyStatus(null, false, "Digite o código exibido na TV TCL")
                mainHandler.post { onPinRequested(tv) }
            } catch (e: Exception) {
                cancelPairing()
                notifyStatus(null, false, "Falha ao parear Wi-Fi: ${e.localizedMessage ?: e.javaClass.simpleName}")
            }
        }
    }

    fun submitPairingPin(pinInput: String) {
        val cleanPin = pinInput.trim().uppercase().replace(" ", "").replace("-", "")
        if (!cleanPin.matches(Regex("^[0-9A-F]{6}$"))) {
            notifyStatus(null, false, "Digite os 6 caracteres hexadecimais exibidos na TV")
            return
        }

        val socket = pairingSocket
        val serverCert = pairingServerCert
        val tv = pairingTargetTv
        if (socket == null || socket.isClosed || serverCert == null || tv == null) {
            notifyStatus(null, false, "Sessão de pareamento expirou — toque em Buscar TV")
            return
        }

        ioExecutor.execute {
            try {
                val (_, clientCert) = getOrCreateKeyMaterial()
                val clientPub = clientCert.publicKey as RSAPublicKey
                val serverPub = serverCert.publicKey as RSAPublicKey

                val pinBytes = ByteArray(3) { i ->
                    cleanPin.substring(i * 2, i * 2 + 2).toInt(16).toByte()
                }

                val sha256 = MessageDigest.getInstance("SHA-256").apply {
                    update(unsignedBytes(clientPub.modulus))
                    update(unsignedBytes(clientPub.publicExponent))
                    update(unsignedBytes(serverPub.modulus))
                    update(unsignedBytes(serverPub.publicExponent))
                    update(pinBytes, 1, 2) // últimos 4 caracteres hex (2 bytes)
                }.digest()

                if (sha256[0] != pinBytes[0]) {
                    cancelPairing()
                    notifyStatus(null, false, "PIN incorreto — tente parear novamente")
                    return@execute
                }

                val secretPayload = ProtoWriter().writeBytes(1, sha256).toByteArray()
                writeFramed(socket.outputStream, buildPairingEnvelope(40, secretPayload))

                val ack = ProtoReader.parseFields(readFramed(socket.inputStream))
                val status = ack[2]?.let { ProtoReader.decodeVarint(it) } ?: 0
                cancelPairing()

                if (status == 200) {
                    saveTv(tv)
                    notifyStatus(null, false, "Pareado com sucesso! Conectando...")
                    connectRemote(tv, fallbackToPair = false)
                } else {
                    notifyStatus(null, false, "TV rejeitou o PIN (status $status)")
                }
            } catch (e: Exception) {
                cancelPairing()
                notifyStatus(null, false, "Erro ao validar PIN: ${e.localizedMessage ?: e.javaClass.simpleName}")
            }
        }
    }

    fun cancelPairing() {
        try { pairingSocket?.close() } catch (_: Exception) {}
        pairingSocket = null
        pairingServerCert = null
    }

    fun disconnect() {
        closeRemoteSocket()
        notifyStatus(null, false, "Wi-Fi desconectado")
    }

    fun release() {
        stopDiscovery()
        cancelPairing()
        closeRemoteSocket()
    }

    private fun closeRemoteSocket() {
        try { remoteSocket?.close() } catch (_: Exception) {}
        remoteSocket = null
        remoteOut = null
        isConnectedFlag = false
        imeCounter = -1
        fieldCounter = -1
    }

    // === Envio de comandos (Teclas, Apps e Texto) ===

    override fun sendKey(key: RemoteKey): String {
        if (!isConnectedFlag || remoteOut == null) {
            return "Conecte à TV TCL via Wi-Fi primeiro"
        }

        return when (key) {
            RemoteKey.NETFLIX -> sendAppLink("https://www.netflix.com/title", "Netflix")
            RemoteKey.GLOBOPLAY -> sendAppLink("https://globoplay.globo.com/", "Globoplay")
            RemoteKey.KEYBOARD -> "Use o teclado pop-up para digitar"
            else -> {
                val androidKeyCode = mapRemoteKeyToAndroidKeyCode(key)
                    ?: return "Tecla ${key.name} não mapeada"
                sendKeyCode(androidKeyCode)
                "Wi-Fi enviado: ${key.name}"
            }
        }
    }

    fun sendAppLink(url: String, label: String): String {
        if (!isConnectedFlag || remoteOut == null) return "Conecte à TV TCL via Wi-Fi primeiro"
        val appLinkMsg = ProtoWriter().writeString(1, url).toByteArray()
        val envelope = ProtoWriter().writeBytes(90, appLinkMsg).toByteArray()
        enqueueRemoteMessage(envelope)
        return "Abrindo $label na TV..."
    }

    fun sendText(rawText: String, pressEnterAtEnd: Boolean = false, openSearchFirst: Boolean = false): String {
        if (!isConnectedFlag || remoteOut == null) return "Conecte à TV TCL via Wi-Fi primeiro"

        val normalized = Normalizer.normalize(rawText, Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")

        writeExecutor.execute {
            try {
                if (openSearchFirst) {
                    writeKeyCodeNow(84) // KEYCODE_SEARCH
                    Thread.sleep(700)
                }

                // Se a TV informou campo IME ativo, tenta edição IME direta
                if (imeCounter >= 0 && fieldCounter >= 0) {
                    val imeObj = ProtoWriter()
                        .writeVarint(1, 0)
                        .writeVarint(2, 0)
                        .writeString(3, rawText)
                        .toByteArray()
                    val editInfo = ProtoWriter()
                        .writeVarint(1, 1)
                        .writeBytes(2, imeObj)
                        .toByteArray()
                    val batchEdit = ProtoWriter()
                        .writeVarint(1, imeCounter)
                        .writeVarint(2, fieldCounter)
                        .writeBytes(3, editInfo)
                        .toByteArray()
                    val envelope = ProtoWriter().writeBytes(22, batchEdit).toByteArray()
                    remoteOut?.let { writeFramed(it, envelope) }
                    Thread.sleep(120)
                } else {
                    // Fallback caractere a caractere via KeyCode
                    for (ch in normalized) {
                        val code = charToAndroidKeyCode(ch) ?: continue
                        writeKeyCodeNow(code)
                        Thread.sleep(55)
                    }
                }

                if (pressEnterAtEnd) {
                    Thread.sleep(80)
                    writeKeyCodeNow(66) // KEYCODE_ENTER
                }
            } catch (_: Exception) {
            }
        }
        return if (openSearchFirst) "Buscando na TV via Wi-Fi..." else "Texto enviado via Wi-Fi"
    }

    fun sendBackspace(): String {
        if (!isConnectedFlag || remoteOut == null) return "Conecte à TV TCL via Wi-Fi primeiro"
        sendKeyCode(67) // KEYCODE_DEL
        return "Wi-Fi enviado: Apagar"
    }

    private fun sendKeyCode(keyCode: Int) {
        val inject = ProtoWriter()
            .writeVarint(1, keyCode)
            .writeVarint(2, 3) // SHORT (pressionar + soltar)
            .toByteArray()
        val envelope = ProtoWriter().writeBytes(10, inject).toByteArray()
        enqueueRemoteMessage(envelope)
    }

    private fun writeKeyCodeNow(keyCode: Int) {
        val inject = ProtoWriter()
            .writeVarint(1, keyCode)
            .writeVarint(2, 3)
            .toByteArray()
        val envelope = ProtoWriter().writeBytes(10, inject).toByteArray()
        remoteOut?.let { writeFramed(it, envelope) }
    }

    private fun sendRemoteConfigure() {
        val deviceInfo = ProtoWriter()
            .writeString(1, Build.MODEL ?: "Android")
            .writeString(2, Build.MANUFACTURER ?: "TCLRemote")
            .writeVarint(3, 1)
            .writeString(4, "1")
            .writeString(5, "com.tclremote.hybrid")
            .writeString(6, "1.0")
            .toByteArray()

        val configure = ProtoWriter()
            .writeVarint(1, 622)
            .writeBytes(2, deviceInfo)
            .toByteArray()

        enqueueRemoteMessage(ProtoWriter().writeBytes(1, configure).toByteArray())
    }

    private fun sendRemoteSetActive() {
        val active = ProtoWriter().writeVarint(1, 622).toByteArray()
        enqueueRemoteMessage(ProtoWriter().writeBytes(2, active).toByteArray())
    }

    private fun sendRemotePingResponse(val1: Int) {
        val pong = ProtoWriter().writeVarint(1, val1).toByteArray()
        enqueueRemoteMessage(ProtoWriter().writeBytes(9, pong).toByteArray())
    }

    private fun parseImeStatus(bytes: ByteArray, isShowRequest: Boolean) {
        val outer = ProtoReader.parseFields(bytes)
        val statusField = if (isShowRequest) outer[1] else outer[2]
        statusField?.let { tfBytes ->
            val counter = ProtoReader.readVarintField(tfBytes, 1)
            if (counter != null) {
                fieldCounter = counter
                if (imeCounter < 0) imeCounter = 0
            }
        }
    }

    private fun enqueueRemoteMessage(payload: ByteArray) {
        writeExecutor.execute {
            try {
                val out = remoteOut ?: return@execute
                writeFramed(out, payload)
            } catch (_: Exception) {
                closeRemoteSocket()
                notifyStatus(null, false, "Conexão Wi-Fi perdida")
            }
        }
    }

    private fun mapRemoteKeyToAndroidKeyCode(key: RemoteKey): Int? = when (key) {
        RemoteKey.POWER -> 26       // KEYCODE_POWER
        RemoteKey.SETTINGS -> 176   // KEYCODE_SETTINGS
        RemoteKey.HOME -> 3         // KEYCODE_HOME
        RemoteKey.MENU -> 82        // KEYCODE_MENU
        RemoteKey.UP -> 19          // KEYCODE_DPAD_UP
        RemoteKey.DOWN -> 20        // KEYCODE_DPAD_DOWN
        RemoteKey.LEFT -> 21        // KEYCODE_DPAD_LEFT
        RemoteKey.RIGHT -> 22       // KEYCODE_DPAD_RIGHT
        RemoteKey.OK -> 23          // KEYCODE_DPAD_CENTER
        RemoteKey.BACK -> 4         // KEYCODE_BACK
        RemoteKey.INPUT -> 178      // KEYCODE_TV_INPUT
        RemoteKey.ASSISTANT -> 231  // KEYCODE_ASSIST
        RemoteKey.VOL_UP -> 24      // KEYCODE_VOLUME_UP
        RemoteKey.VOL_DOWN -> 25    // KEYCODE_VOLUME_DOWN
        RemoteKey.MUTE -> 164       // KEYCODE_VOLUME_MUTE
        RemoteKey.CH_UP -> 166      // KEYCODE_CHANNEL_UP
        RemoteKey.CH_DOWN -> 167    // KEYCODE_CHANNEL_DOWN
        else -> null
    }

    private fun charToAndroidKeyCode(ch: Char): Int? = when (ch.lowercaseChar()) {
        in 'a'..'z' -> 29 + (ch.lowercaseChar() - 'a')
        in '0'..'9' -> 7 + (ch - '0')
        ' ' -> 62
        '-' -> 69
        '.' -> 56
        ',' -> 55
        '/' -> 76
        '@' -> 77
        else -> null
    }

    private fun buildPairingEnvelope(fieldNum: Int, payload: ByteArray): ByteArray {
        return ProtoWriter()
            .writeVarint(1, 2)   // protocol_version = 2
            .writeVarint(2, 200) // STATUS_OK
            .writeBytes(fieldNum, payload)
            .toByteArray()
    }

    private fun unsignedBytes(value: BigInteger): ByteArray {
        val bytes = value.toByteArray()
        return if (bytes.size > 1 && bytes[0] == 0.toByte()) {
            bytes.copyOfRange(1, bytes.size)
        } else {
            bytes
        }
    }

    // === Framing Varint + Mini Encoder/Decoder Protobuf (sem libs externas) ===

    private fun writeFramed(out: OutputStream, payload: ByteArray) {
        synchronized(out) {
            val header = ProtoWriter.encodeRawVarint(payload.size)
            out.write(header)
            out.write(payload)
            out.flush()
        }
    }

    private fun readFramed(input: InputStream): ByteArray {
        var shift = 0
        var length = 0
        while (true) {
            val b = input.read()
            if (b == -1) throw EOFException("Socket fechado pela TV")
            length = length or ((b and 0x7F) shl shift)
            if ((b and 0x80) == 0) break
            shift += 7
        }
        val buf = ByteArray(length)
        var readTotal = 0
        while (readTotal < length) {
            val count = input.read(buf, readTotal, length - readTotal)
            if (count == -1) throw EOFException("Fim inesperado da mensagem")
            readTotal += count
        }
        return buf
    }
}

private class ProtoWriter {
    private val out = ByteArrayOutputStream()

    fun writeVarint(fieldNumber: Int, value: Int): ProtoWriter {
        writeRawVarint((fieldNumber shl 3) or 0)
        writeRawVarint(value)
        return this
    }

    fun writeString(fieldNumber: Int, value: String): ProtoWriter {
        return writeBytes(fieldNumber, value.toByteArray(Charsets.UTF_8))
    }

    fun writeBytes(fieldNumber: Int, bytes: ByteArray): ProtoWriter {
        writeRawVarint((fieldNumber shl 3) or 2)
        writeRawVarint(bytes.size)
        out.write(bytes)
        return this
    }

    private fun writeRawVarint(v: Int) {
        var value = v
        while ((value and 0x7F.inv()) != 0) {
            out.write((value and 0x7F) or 0x80)
            value = value ushr 7
        }
        out.write(value and 0x7F)
    }

    fun toByteArray(): ByteArray = out.toByteArray()

    companion object {
        fun encodeRawVarint(v: Int): ByteArray {
            val buf = ByteArrayOutputStream()
            var value = v
            while ((value and 0x7F.inv()) != 0) {
                buf.write((value and 0x7F) or 0x80)
                value = value ushr 7
            }
            buf.write(value and 0x7F)
            return buf.toByteArray()
        }
    }
}

private object ProtoReader {
    fun parseFields(data: ByteArray): Map<Int, ByteArray> {
        val result = mutableMapOf<Int, ByteArray>()
        var pos = 0
        while (pos < data.size) {
            val (tag, nextPos) = readVarint(data, pos)
            pos = nextPos
            val fieldNumber = tag ushr 3
            val wireType = tag and 0x07
            when (wireType) {
                0 -> {
                    val start = pos
                    val (_, afterVal) = readVarint(data, pos)
                    result[fieldNumber] = data.copyOfRange(start, afterVal)
                    pos = afterVal
                }
                1 -> pos += 8
                2 -> {
                    val (len, afterLen) = readVarint(data, pos)
                    pos = afterLen
                    if (pos + len <= data.size) {
                        result[fieldNumber] = data.copyOfRange(pos, pos + len)
                    }
                    pos += len
                }
                5 -> pos += 4
                else -> break
            }
        }
        return result
    }

    fun readVarintField(data: ByteArray, fieldNumber: Int): Int? {
        val raw = parseFields(data)[fieldNumber] ?: return null
        return decodeVarint(raw)
    }

    fun decodeVarint(raw: ByteArray): Int = readVarint(raw, 0).first

    private fun readVarint(data: ByteArray, start: Int): Pair<Int, Int> {
        var pos = start
        var shift = 0
        var value = 0
        while (pos < data.size) {
            val b = data[pos++].toInt() and 0xFF
            value = value or ((b and 0x7F) shl shift)
            if ((b and 0x80) == 0) break
            shift += 7
        }
        return value to pos
    }
}
