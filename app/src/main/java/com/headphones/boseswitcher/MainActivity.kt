package com.headphones.boseswitcher

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.BluetoothConnected
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    BoseSwitcherScreen()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("MissingPermission")
@Composable
fun BoseSwitcherScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val requiredPermission = Manifest.permission.BLUETOOTH_CONNECT

    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, requiredPermission) ==
                    PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasPermission = granted
    }

    val bluetoothAdapter: BluetoothAdapter? = remember {
        context.getSystemService(BluetoothManager::class.java)?.adapter
    }

    val logs = remember { mutableStateListOf<String>() }
    fun addLog(msg: String) {
        android.util.Log.d("BoseSwitcher", msg)
        scope.launch {
            logs.add(0, msg)
            if (logs.size > 80) logs.removeAt(logs.lastIndex)
        }
    }

    val client = remember { BmapClient(context, ::addLog) }

    var bondedDevices by remember { mutableStateOf<List<BluetoothDevice>>(emptyList()) }
    var selectedDevice by remember { mutableStateOf<BluetoothDevice?>(null) }
    var pairedHosts by remember { mutableStateOf<List<PairedHost>>(emptyList()) }
    var isBusy by remember { mutableStateOf(false) }
    var isConnected by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf("Ready") }
    var showLogs by remember { mutableStateOf(false) }

    fun loadBondedDevices() {
        if (!hasPermission || bluetoothAdapter == null) return
        val devices = bluetoothAdapter.bondedDevices.orEmpty().sortedBy { it.name ?: it.address }
        bondedDevices = devices
        if (selectedDevice == null) {
            selectedDevice = devices.firstOrNull {
                val n = it.name.orEmpty()
                n.contains("Bose", ignoreCase = true) || n.contains("Headphone", ignoreCase = true)
            } ?: devices.firstOrNull()
        }
    }

    suspend fun ensureConnected(): Boolean {
        val dev = selectedDevice ?: return false
        if (!client.isConnected) {
            client.connect(dev)
            isConnected = true
        }
        return true
    }

    suspend fun connectAndRefresh() {
        val dev = selectedDevice ?: return
        isBusy = true
        statusMessage = "Connecting to ${dev.name ?: dev.address}..."
        try {
            ensureConnected()
            statusMessage = "Reading paired devices..."
            pairedHosts = client.listPairedDevices()
            statusMessage = "Connected (${pairedHosts.size} paired sources)"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            isConnected = false
            client.disconnect()
            statusMessage = "Error: ${e.message}"
            addLog("ERROR: ${e.message}")
        } finally {
            isBusy = false
        }
    }

    suspend fun switchToHost(target: PairedHost) {
        isBusy = true
        try {
            ensureConnected()
            val connectedOthers = pairedHosts.filter {
                it.isConnected && !it.isLocalHost && it.macAddress != target.macAddress
            }
            for (other in connectedOthers) {
                statusMessage = "Disconnecting ${other.name}..."
                client.disconnectHost(other.macBytes)
                delay(1500)
                ensureConnected()
            }

            statusMessage = "Connecting ${target.name}..."
            client.connectHost(target.macBytes)
            // Bluetooth Classic connection + RFCOMM settle takes ~3-4s
            delay(3500)
            ensureConnected()
            pairedHosts = client.listPairedDevices()
            statusMessage = "Switched to ${target.name}"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            statusMessage = "Switch failed: ${e.message}"
            addLog("Switch error: ${e.message}")
        } finally {
            isBusy = false
        }
    }

    suspend fun disconnectHost(target: PairedHost) {
        isBusy = true
        statusMessage = "Disconnecting ${target.name}..."
        try {
            ensureConnected()
            client.disconnectHost(target.macBytes)
            delay(1500)
            ensureConnected()
            pairedHosts = client.listPairedDevices()
            statusMessage = "Disconnected ${target.name}"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            statusMessage = "Disconnect failed: ${e.message}"
            addLog("Disconnect error: ${e.message}")
        } finally {
            isBusy = false
        }
    }

    LaunchedEffect(hasPermission) {
        if (hasPermission) {
            loadBondedDevices()
            if (selectedDevice != null) {
                connectAndRefresh()
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Bose Source Switcher") },
                actions = {
                    if (hasPermission && selectedDevice != null) {
                        IconButton(
                            onClick = { scope.launch { connectAndRefresh() } },
                            enabled = !isBusy
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = "Refresh")
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (!hasPermission) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer
                    )
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "Bluetooth permission required",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text("Grant Bluetooth Connect so the app can talk to your paired Bose headphones.")
                        Button(onClick = { permissionLauncher.launch(requiredPermission) }) {
                            Text("Grant Permission")
                        }
                    }
                }
                return@Scaffold
            }

            // Headphone selector
            var dropdownExpanded by remember { mutableStateOf(false) }
            ExposedDropdownMenuBox(
                expanded = dropdownExpanded,
                onExpandedChange = { dropdownExpanded = !dropdownExpanded }
            ) {
                OutlinedTextField(
                    value = selectedDevice?.let { "${it.name ?: "Unknown"} (${it.address})" } ?: "No bonded devices",
                    onValueChange = {},
                    readOnly = true,
                    label = { Text("Headphones") },
                    leadingIcon = { Icon(Icons.Default.Headphones, contentDescription = null) },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = dropdownExpanded) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                )
                ExposedDropdownMenu(
                    expanded = dropdownExpanded,
                    onDismissRequest = { dropdownExpanded = false }
                ) {
                    bondedDevices.forEach { dev ->
                        DropdownMenuItem(
                            text = { Text("${dev.name ?: "Unknown"} (${dev.address})") },
                            onClick = {
                                selectedDevice = dev
                                dropdownExpanded = false
                                client.disconnect()
                                isConnected = false
                                pairedHosts = emptyList()
                            }
                        )
                    }
                }
            }

            // Connection bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                AssistChip(
                    onClick = {},
                    label = { Text(statusMessage) },
                    leadingIcon = {
                        if (isBusy) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(
                                if (isConnected) Icons.Default.BluetoothConnected else Icons.Default.Bluetooth,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    },
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Button(
                    onClick = { scope.launch { connectAndRefresh() } },
                    enabled = !isBusy && selectedDevice != null
                ) {
                    Text(if (isConnected) "Refresh" else "Connect")
                }
            }

            // Paired sources list
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(pairedHosts, key = { it.macAddress }) { host ->
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = if (host.isConnected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            }
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = if (host.isLocalHost) Icons.Default.Smartphone else Icons.Default.Computer,
                                contentDescription = null,
                                modifier = Modifier.size(28.dp)
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = host.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = buildString {
                                        append(host.macAddress)
                                        append(" • ")
                                        append(if (host.isConnected) "Connected" else "Disconnected")
                                        if (host.isLocalHost) append(" (This Phone)")
                                    },
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            if (host.isConnected && !host.isLocalHost) {
                                OutlinedButton(
                                    onClick = { scope.launch { disconnectHost(host) } },
                                    enabled = !isBusy
                                ) {
                                    Text("Drop")
                                }
                            } else if (!host.isConnected) {
                                FilledTonalButton(
                                    onClick = { scope.launch { switchToHost(host) } },
                                    enabled = !isBusy
                                ) {
                                    Text("Switch")
                                }
                            }
                        }
                    }
                }
            }

            // Collapsible debug log
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = { showLogs = !showLogs }) {
                    Text(if (showLogs) "Hide BMAP Log" else "Show BMAP Log (${logs.size})")
                }
                if (showLogs && logs.isNotEmpty()) {
                    TextButton(onClick = { logs.clear() }) {
                        Text("Clear")
                    }
                }
            }

            AnimatedVisibility(visible = showLogs) {
                Surface(
                    tonalElevation = 2.dp,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(160.dp)
                ) {
                    LazyColumn(modifier = Modifier.padding(8.dp)) {
                        items(logs) { line ->
                            Text(
                                text = line,
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                }
            }
        }
    }
}
