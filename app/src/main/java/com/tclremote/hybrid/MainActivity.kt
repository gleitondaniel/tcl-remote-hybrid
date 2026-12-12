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

    var selectedMode by remember { mutableStateOf(ConnectionMode.BLUETOOTH) }
    var statusText by remember { mutableStateOf("Selecione Bluetooth, IR ou Wi-Fi") }
    var connectedBtName by remember { mutableStateOf<String?>(null) }

    var showDevicePicker by remember { mutableStateOf(false) }
    var bondedDevices by remember { mutableStateOf<List<BluetoothDevice>>(emptyList()) }
    var showKeyboardDialog by remember { mutableStateOf(false) }
    var textToSend by remember { mutableStateOf("") }

    val btDriver = remember {
        BluetoothHidDriver(context) { deviceName, msg ->
            connectedBtName = deviceName
            statusText = msg
        }
    }

    val drivers = remember {
        mapOf(
            ConnectionMode.WIFI to WifiRemoteDriver(context),
            ConnectionMode.BLUETOOTH to btDriver,
            ConnectionMode.IR to IrRemoteDriver(context)
        )
    }

    val btPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val allGranted = grants.values.all { it }
        if (allGranted) {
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

    LaunchedEffect(selectedMode) {
        if (selectedMode == ConnectionMode.BLUETOOTH) {
            ensureBluetoothReady()
        }
    }

    DisposableEffect(Unit) {
        onDispose { btDriver.release() }
    }

    fun press(key: RemoteKey) {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        if (selectedMode == ConnectionMode.BLUETOOTH && key == RemoteKey.KEYBOARD) {
            showKeyboardDialog = true
            return
        }
        statusText = drivers[selectedMode]?.sendKey(key) ?: "Modo indisponível"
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
                    val available = drivers[mode]?.isHardwareAvailable() == true
                    statusText = when {
                        !available -> "${mode.label} indisponível neste aparelho"
                        mode == ConnectionMode.BLUETOOTH && connectedBtName != null ->
                            "Conectado via Bluetooth: $connectedBtName"
                        else -> "Modo ${mode.label} ativo"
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
            // Status no topo
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(bottom = 8.dp)
            ) {
                if (selectedMode == ConnectionMode.BLUETOOTH) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(if (connectedBtName != null) ConnectedGreen else Color(0xFFF59E0B))
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    text = statusText,
                    color = Color(0xFFD4D4D8),
                    fontSize = 12.sp
                )
            }

            // Controles rápidos de conexão quando estiver no modo Bluetooth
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
                                    showDevicePicker = true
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
                        Text(
                            if (connectedBtName != null) "Desconectar" else "Conectar TV",
                            fontSize = 12.sp
                        )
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

    // Diálogo para escolher a TV TCL já pareada
    if (showDevicePicker) {
        AlertDialog(
            onDismissRequest = { showDevicePicker = false },
            title = { Text("Selecionar TV TCL") },
            text = {
                if (bondedDevices.isEmpty()) {
                    Text("Nenhum dispositivo pareado encontrado. Toque em 'Parear' e procure este celular nas configurações Bluetooth da TV TCL.")
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 260.dp)) {
                        items(bondedDevices) { device ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable {
                                        showDevicePicker = false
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
                TextButton(onClick = { showDevicePicker = false }) { Text("Fechar") }
            }
        )
    }

    // Diálogo de teclado real para enviar texto via Bluetooth HID
    if (showKeyboardDialog) {
        AlertDialog(
            onDismissRequest = { showKeyboardDialog = false },
            title = { Text("Digitar na TV") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = textToSend,
                        onValueChange = { textToSend = it },
                        placeholder = { Text("Digite sua busca...") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { statusText = btDriver.sendBackspace() },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Apagar")
                        }
                        Button(
                            onClick = {
                                if (textToSend.isNotBlank()) {
                                    statusText = btDriver.sendText(textToSend, pressEnterAtEnd = true)
                                    textToSend = ""
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Enviar + OK")
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (textToSend.isNotBlank()) {
                            statusText = btDriver.sendText(textToSend, pressEnterAtEnd = false)
                            textToSend = ""
                        }
                        showKeyboardDialog = false
                    }
                ) { Text("Enviar") }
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
