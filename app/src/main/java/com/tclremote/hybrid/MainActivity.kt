package com.tclremote.hybrid

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Login
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tclremote.hybrid.protocol.*

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                TclRemoteScreen()
            }
        }
    }
}

private val BgScreen = Color(0xFF0E0E10)
private val RemoteBody = Color(0xFF1E1E22)
private val KeySurface = Color(0xFF2D2D33)
private val KeyBorder = Color(0xFF3E3E46)
private val AccentBlue = Color(0xFF3B82F6)
private val ConnectedGreen = Color(0xFF22C55E)

@SuppressLint("MissingPermission")
@Composable
fun TclRemoteScreen() {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current

    var selectedMode by remember { mutableStateOf(ConnectionMode.WIFI) }
    var statusText by remember { mutableStateOf("Toque em Buscar TV para conectar via Wi-Fi") }

    // Estados Bluetooth
    var connectedBtName by remember { mutableStateOf<String?>(null) }
    var showBtPicker by remember { mutableStateOf(false) }
    var bondedDevices by remember { mutableStateOf<List<BluetoothDevice>>(emptyList()) }

    // Estados Wi-Fi
    var connectedWifiName by remember { mutableStateOf<String?>(null) }
    var isWifiConnected by remember { mutableStateOf(false) }
    var discoveredTvs by remember { mutableStateOf<List<DiscoveredTv>>(emptyList()) }
    var showWifiPicker by remember { mutableStateOf(false) }
    var manualIp by remember { mutableStateOf("") }
    var pinDialogTv by remember { mutableStateOf<DiscoveredTv?>(null) }
    var pinInput by remember { mutableStateOf("") }

    // Teclado pop-up (funciona no Wi-Fi e no Bluetooth)
    var showKeyboardDialog by remember { mutableStateOf(false) }
    var textToSend by remember { mutableStateOf("") }

    val irDriver = remember { IrRemoteDriver(context) }

    val btDriver = remember {
        BluetoothHidDriver(context) { deviceName, msg ->
            connectedBtName = deviceName
            if (selectedMode == ConnectionMode.BLUETOOTH) statusText = msg
        }
    }

    val wifiDriver = remember {
        WifiRemoteDriver(
            context = context,
            onStatusChange = { tvName, connected, msg ->
                connectedWifiName = tvName
                isWifiConnected = connected
                if (selectedMode == ConnectionMode.WIFI) statusText = msg
            },
            onPinRequested = { tv ->
                pinInput = ""
                pinDialogTv = tv
            },
            onDevicesUpdated = { list ->
                discoveredTvs = list
            }
        )
    }

    val drivers = remember {
        mapOf(
            ConnectionMode.WIFI to wifiDriver,
            ConnectionMode.BLUETOOTH to btDriver,
            ConnectionMode.IR to irDriver
        )
    }

    val btPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.all { it }) {
            btDriver.startService()
        } else {
            statusText = "Permissão Bluetooth negada"
        }
    }

    val discoverableLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        statusText = "Celular visível — adicione nas configurações da TV TCL"
    }

    fun ensureBluetoothReady(onReady: () -> Unit = {}) {
        if (!btDriver.hasPermissions() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            btPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_ADVERTISE,
                    Manifest.permission.BLUETOOTH_SCAN
                )
            )
            return
        }
        btDriver.startService()
        onReady()
    }

    // Auto-reconexão Wi-Fi se já houver TV salva; inicializa BT ao trocar para aba BT
    LaunchedEffect(selectedMode) {
        when (selectedMode) {
            ConnectionMode.WIFI -> {
                if (!wifiDriver.isConnected()) {
                    val saved = wifiDriver.getSavedTv()
                    if (saved != null) {
                        wifiDriver.connectOrPair(saved, forcePair = false)
                    } else {
                        statusText = "Toque em Buscar TV para conectar via Wi-Fi"
                    }
                }
            }
            ConnectionMode.BLUETOOTH -> ensureBluetoothReady()
            ConnectionMode.IR -> {
                statusText = if (irDriver.isHardwareAvailable()) {
                    "Modo IR ativo — aponte para a TV TCL"
                } else {
                    "Este celular não possui emissor IR"
                }
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            btDriver.release()
            wifiDriver.release()
        }
    }

    fun press(key: RemoteKey) {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)

        // Abre o teclado pop-up no modo Wi-Fi ou Bluetooth
        if (key == RemoteKey.KEYBOARD && (selectedMode == ConnectionMode.WIFI || selectedMode == ConnectionMode.BLUETOOTH)) {
            showKeyboardDialog = true
            return
        }

        // Apoio híbrido inteligente: se apertar Power no BT ou Wi-Fi desconectado e o celular tiver IR, liga via IR
        if (key == RemoteKey.POWER && irDriver.isHardwareAvailable()) {
            val isDisconnectedBt = selectedMode == ConnectionMode.BLUETOOTH && !btDriver.isConnected()
            val isDisconnectedWifi = selectedMode == ConnectionMode.WIFI && !wifiDriver.isConnected()
            if (isDisconnectedBt || isDisconnectedWifi) {
                irDriver.sendKey(RemoteKey.POWER)
                statusText = "TV desconectada → Power enviado via IR"
                return
            }
        }

        statusText = drivers[selectedMode]?.sendKey(key) ?: "Modo indisponível"
    }

    val isCurrentModeConnected = when (selectedMode) {
        ConnectionMode.WIFI -> isWifiConnected
        ConnectionMode.BLUETOOTH -> connectedBtName != null
        ConnectionMode.IR -> irDriver.isHardwareAvailable()
    }

    Scaffold(
        containerColor = BgScreen,
        bottomBar = {
            ModeSelectorBar(
                selectedMode = selectedMode,
                drivers = drivers,
                onSelect = { mode ->
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    selectedMode = mode
                    statusText = when (mode) {
                        ConnectionMode.WIFI ->
                            if (isWifiConnected) "Conectado via Wi-Fi: ${connectedWifiName ?: "TV"}"
                            else "Modo Wi-Fi ativo"
                        ConnectionMode.BLUETOOTH ->
                            if (connectedBtName != null) "Conectado via Bluetooth: $connectedBtName"
                            else "Modo Bluetooth ativo"
                        ConnectionMode.IR ->
                            if (irDriver.isHardwareAvailable()) "Modo IR ativo"
                            else "IR indisponível neste aparelho"
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Barra de status no topo
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(bottom = 8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (isCurrentModeConnected) ConnectedGreen else Color(0xFFF59E0B))
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = statusText,
                    color = Color(0xFFD4D4D8),
                    fontSize = 12.sp
                )
            }

            // Barra de ação rápida do modo Wi-Fi
            if (selectedMode == ConnectionMode.WIFI) {
                Row(
                    modifier = Modifier
                        .widthIn(max = 320.dp)
                        .fillMaxWidth()
                        .padding(bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            wifiDriver.startDiscovery()
                            showWifiPicker = true
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(vertical = 8.dp)
                    ) {
                        Icon(Icons.Rounded.WifiFind, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Buscar TV", fontSize = 12.sp)
                    }

                    Button(
                        onClick = {
                            if (isWifiConnected) {
                                wifiDriver.disconnect()
                            } else {
                                val saved = wifiDriver.getSavedTv()
                                if (saved != null) {
                                    wifiDriver.connectOrPair(saved, forcePair = false)
                                } else {
                                    wifiDriver.startDiscovery()
                                    showWifiPicker = true
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isWifiConnected) Color(0xFFDC2626) else AccentBlue
                        ),
                        contentPadding = PaddingValues(vertical = 8.dp)
                    ) {
                        Icon(
                            if (isWifiConnected) Icons.Rounded.Close else Icons.Rounded.Link,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(if (isWifiConnected) "Desconectar" else "Reconectar", fontSize = 12.sp)
                    }
                }
            }

            // Barra de ação rápida do modo Bluetooth
            if (selectedMode == ConnectionMode.BLUETOOTH) {
                Row(
                    modifier = Modifier
                        .widthIn(max = 320.dp)
                        .fillMaxWidth()
                        .padding(bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            ensureBluetoothReady {
                                val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
                                    putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120)
                                }
                                discoverableLauncher.launch(intent)
                            }
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(vertical = 8.dp)
                    ) {
                        Icon(Icons.Rounded.BluetoothSearching, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Parear", fontSize = 12.sp)
                    }

                    Button(
                        onClick = {
                            if (connectedBtName != null) {
                                btDriver.disconnect()
                            } else {
                                ensureBluetoothReady {
                                    bondedDevices = btDriver.getBondedDevices()
                                    showBtPicker = true
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (connectedBtName != null) Color(0xFFDC2626) else AccentBlue
                        ),
                        contentPadding = PaddingValues(vertical = 8.dp)
                    ) {
                        Icon(
                            if (connectedBtName != null) Icons.Rounded.Close else Icons.Rounded.Link,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(if (connectedBtName != null) "Desconectar" else "Conectar TV", fontSize = 12.sp)
                    }
                }
            }

            // Corpo do controle TCL
            Column(
                modifier = Modifier
                    .widthIn(max = 320.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(36.dp))
                    .background(RemoteBody)
                    .border(1.dp, Color(0xFF323238), RoundedCornerShape(36.dp))
                    .padding(horizontal = 20.dp, vertical = 22.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    RemoteIconButton(
                        icon = Icons.Rounded.PowerSettingsNew,
                        tint = Color(0xFFEF4444),
                        onClick = { press(RemoteKey.POWER) }
                    )
                    RemoteIconButton(
                        icon = Icons.Rounded.Settings,
                        onClick = { press(RemoteKey.SETTINGS) }
                    )
                }

                Box(
                    modifier = Modifier
                        .padding(vertical = 8.dp)
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF0A0A0C))
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    RemoteIconButton(Icons.Rounded.Home) { press(RemoteKey.HOME) }
                    RemoteIconButton(Icons.Rounded.KeyboardArrowUp) { press(RemoteKey.UP) }
                    RemoteIconButton(Icons.Rounded.Menu) { press(RemoteKey.MENU) }
                }

                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    RemoteIconButton(Icons.Rounded.KeyboardArrowLeft) { press(RemoteKey.LEFT) }
                    RemoteTextButton("OK", fontWeight = FontWeight.Bold) { press(RemoteKey.OK) }
                    RemoteIconButton(Icons.Rounded.KeyboardArrowRight) { press(RemoteKey.RIGHT) }
                }

                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    RemoteIconButton(Icons.AutoMirrored.Rounded.ArrowBack) { press(RemoteKey.BACK) }
                    RemoteIconButton(Icons.Rounded.KeyboardArrowDown) { press(RemoteKey.DOWN) }
                    RemoteIconButton(Icons.AutoMirrored.Rounded.Login) { press(RemoteKey.INPUT) }
                }

                Spacer(Modifier.height(22.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        RemoteIconButton(
                            icon = Icons.Rounded.Mic,
                            tint = Color(0xFF60A5FA),
                            onClick = { press(RemoteKey.ASSISTANT) }
                        )
                        Spacer(Modifier.height(12.dp))
                        RemoteIconButton(Icons.Rounded.Keyboard) { press(RemoteKey.KEYBOARD) }
                        Row(
                            modifier = Modifier.padding(top = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            ColorDot(Color(0xFFEF4444))
                            ColorDot(Color(0xFF22C55E))
                            ColorDot(Color(0xFFEAB308))
                            ColorDot(Color(0xFF3B82F6))
                        }
                    }

                    Column(
                        modifier = Modifier
                            .width(68.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(KeySurface)
                            .border(1.dp, KeyBorder, RoundedCornerShape(14.dp)),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp)
                                .clickable { press(RemoteKey.VOL_UP) },
                            contentAlignment = Alignment.Center
                        ) {
                            Text("+", color = Color.White, fontSize = 24.sp)
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(36.dp)
                                .clickable { press(RemoteKey.MUTE) },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.VolumeOff,
                                contentDescription = "Mudo",
                                tint = Color(0xFFD4D4D8),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp)
                                .clickable { press(RemoteKey.VOL_DOWN) },
                            contentAlignment = Alignment.Center
                        ) {
                            Text("−", color = Color.White, fontSize = 24.sp)
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        RemoteTextButton("CH+") { press(RemoteKey.CH_UP) }
                        RemoteTextButton("CH−") { press(RemoteKey.CH_DOWN) }
                    }
                }

                Spacer(Modifier.height(20.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .clip(RoundedCornerShape(10.dp))
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .background(Color.White)
                            .clickable { press(RemoteKey.NETFLIX) },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "NETFLIX",
                            color = Color(0xFFE50914),
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 15.sp,
                            letterSpacing = 0.5.sp
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .background(Color(0xFFFB0234))
                            .clickable { press(RemoteKey.GLOBOPLAY) },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "globoplay",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp
                        )
                    }
                }

                Spacer(Modifier.height(24.dp))
            }
        }
    }

    // === Diálogo 1: Selecionar TV Wi-Fi (mDNS + IP Manual) ===
    if (showWifiPicker) {
        AlertDialog(
            onDismissRequest = {
                wifiDriver.stopDiscovery()
                showWifiPicker = false
            },
            title = { Text("Conectar TV via Wi-Fi") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (discoveredTvs.isEmpty()) {
                        Text(
                            "Procurando TVs Android TV / TCL na mesma rede Wi-Fi...",
                            fontSize = 13.sp,
                            color = Color(0xFFA1A1AA)
                        )
                    } else {
                        LazyColumn(modifier = Modifier.heightIn(max = 180.dp)) {
                            items(discoveredTvs) { tv ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable {
                                            wifiDriver.stopDiscovery()
                                            showWifiPicker = false
                                            wifiDriver.connectOrPair(tv, forcePair = false)
                                        }
                                        .padding(vertical = 10.dp, horizontal = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(Icons.Rounded.Tv, contentDescription = null, tint = AccentBlue)
                                    Spacer(Modifier.width(12.dp))
                                    Column {
                                        Text(tv.name, fontWeight = FontWeight.SemiBold)
                                        Text(tv.host, fontSize = 11.sp, color = Color(0xFFA1A1AA))
                                    }
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = Color(0xFF323238))
                    Text("Ou digite o IP da TV manualmente:", fontSize = 12.sp, color = Color(0xFFA1A1AA))
                    OutlinedTextField(
                        value = manualIp,
                        onValueChange = { manualIp = it },
                        placeholder = { Text("Ex.: 192.168.1.50") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                val ip = manualIp.trim()
                                if (ip.isNotEmpty()) {
                                    wifiDriver.stopDiscovery()
                                    showWifiPicker = false
                                    wifiDriver.connectOrPair(DiscoveredTv("TV TCL ($ip)", ip), forcePair = false)
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Conectar IP", fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = {
                                val ip = manualIp.trim()
                                val target = if (ip.isNotEmpty()) DiscoveredTv("TV TCL ($ip)", ip)
                                else discoveredTvs.firstOrNull()
                                if (target != null) {
                                    wifiDriver.stopDiscovery()
                                    showWifiPicker = false
                                    wifiDriver.connectOrPair(target, forcePair = true)
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Forçar PIN", fontSize = 12.sp)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        wifiDriver.stopDiscovery()
                        showWifiPicker = false
                    }
                ) { Text("Fechar") }
            }
        )
    }

    // === Diálogo 2: Inserir código PIN de 6 dígitos exibido na TV ===
    pinDialogTv?.let { tv ->
        AlertDialog(
            onDismissRequest = {
                wifiDriver.cancelPairing()
                pinDialogTv = null
            },
            title = { Text("Código na tela da TV") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "Digite o código de 6 letras/números exibido na tela da ${tv.name}:",
                        fontSize = 13.sp
                    )
                    OutlinedTextField(
                        value = pinInput,
                        onValueChange = { if (it.length <= 6) pinInput = it.uppercase() },
                        placeholder = { Text("Ex.: A1B2C3") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val code = pinInput
                        pinDialogTv = null
                        wifiDriver.submitPairingPin(code)
                    }
                ) { Text("Parear") }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        wifiDriver.cancelPairing()
                        pinDialogTv = null
                    }
                ) { Text("Cancelar") }
            }
        )
    }

    // === Diálogo 3: Escolher TV pareada no Bluetooth ===
    if (showBtPicker) {
        AlertDialog(
            onDismissRequest = { showBtPicker = false },
            title = { Text("Selecionar TV TCL (Bluetooth)") },
            text = {
                if (bondedDevices.isEmpty()) {
                    Text("Nenhum dispositivo pareado encontrado. Pareie a TV nas configurações Bluetooth do celular e volte aqui.")
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 260.dp)) {
                        items(bondedDevices) { device ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable {
                                        showBtPicker = false
                                        btDriver.connectTo(device)
                                    }
                                    .padding(vertical = 12.dp, horizontal = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Rounded.Tv, contentDescription = null, tint = AccentBlue)
                                Spacer(Modifier.width(12.dp))
                                Column {
                                    Text(device.name ?: "Dispositivo sem nome", fontWeight = FontWeight.SemiBold)
                                    Text(device.address, fontSize = 11.sp, color = Color(0xFFA1A1AA))
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showBtPicker = false }) { Text("Fechar") }
            }
        )
    }

    // === Diálogo 4: Teclado / Busca (Wi-Fi e Bluetooth) ===
    if (showKeyboardDialog) {
        AlertDialog(
            onDismissRequest = { showKeyboardDialog = false },
            title = { Text("Digitar / Buscar na TV") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Use 'Buscar na TV' para abrir a pesquisa ou 'Digitar' quando já houver um campo aberto (YouTube/Netflix).",
                        fontSize = 12.sp,
                        color = Color(0xFFA1A1AA)
                    )
                    OutlinedTextField(
                        value = textToSend,
                        onValueChange = { textToSend = it },
                        placeholder = { Text("Digite sua busca...") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                statusText = if (selectedMode == ConnectionMode.WIFI) {
                                    wifiDriver.sendBackspace()
                                } else {
                                    btDriver.sendBackspace()
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Apagar", fontSize = 12.sp)
                        }
                        Button(
                            onClick = {
                                if (textToSend.isNotBlank()) {
                                    statusText = if (selectedMode == ConnectionMode.WIFI) {
                                        wifiDriver.sendText(textToSend, pressEnterAtEnd = true, openSearchFirst = true)
                                    } else {
                                        btDriver.sendText(textToSend, pressEnterAtEnd = true, openSearchFirst = true)
                                    }
                                    textToSend = ""
                                    showKeyboardDialog = false
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Buscar na TV", fontSize = 12.sp)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (textToSend.isNotBlank()) {
                            statusText = if (selectedMode == ConnectionMode.WIFI) {
                                wifiDriver.sendText(textToSend, pressEnterAtEnd = true, openSearchFirst = false)
                            } else {
                                btDriver.sendText(textToSend, pressEnterAtEnd = true, openSearchFirst = false)
                            }
                            textToSend = ""
                        }
                        showKeyboardDialog = false
                    }
                ) { Text("Digitar + OK") }
            },
            dismissButton = {
                TextButton(onClick = { showKeyboardDialog = false }) { Text("Fechar") }
            }
        )
    }
}

@Composable
private fun ModeSelectorBar(
    selectedMode: ConnectionMode,
    drivers: Map<ConnectionMode, RemoteDriver>,
    onSelect: (ConnectionMode) -> Unit
) {
    Surface(
        color = Color(0xFF16161A),
        tonalElevation = 8.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFF232329))
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            ConnectionMode.entries.forEach { mode ->
                val isSelected = mode == selectedMode
                val available = drivers[mode]?.isHardwareAvailable() == true
                val icon = when (mode) {
                    ConnectionMode.WIFI -> Icons.Rounded.Wifi
                    ConnectionMode.BLUETOOTH -> Icons.Rounded.Bluetooth
                    ConnectionMode.IR -> Icons.Rounded.SettingsRemote
                }

                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (isSelected) AccentBlue else Color.Transparent)
                        .clickable { onSelect(mode) }
                        .padding(vertical = 10.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = mode.label,
                        tint = when {
                            isSelected -> Color.White
                            available -> Color(0xFFD4D4D8)
                            else -> Color(0xFF6B7280)
                        },
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = mode.label,
                        color = when {
                            isSelected -> Color.White
                            available -> Color(0xFFD4D4D8)
                            else -> Color(0xFF6B7280)
                        },
                        fontSize = 13.sp,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                    )
                }
            }
        }
    }
}

@Composable
private fun RemoteIconButton(
    icon: ImageVector,
    tint: Color = Color.White,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(width = 68.dp, height = 50.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(KeySurface)
            .border(1.dp, KeyBorder, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(24.dp))
    }
}

@Composable
private fun RemoteTextButton(
    text: String,
    fontWeight: FontWeight = FontWeight.SemiBold,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(width = 68.dp, height = 50.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(KeySurface)
            .border(1.dp, KeyBorder, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(text = text, color = Color.White, fontSize = 16.sp, fontWeight = fontWeight)
    }
}

@Composable
private fun ColorDot(color: Color) {
    Box(
        modifier = Modifier
            .size(5.dp)
            .clip(CircleShape)
            .background(color)
    )
}
