package com.fitlogger.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.fitlogger.app.auto.registerAll
import com.fitlogger.obd.CaptureStatus
import com.fitlogger.obd.DiscoveryReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

private const val PREFS = "fitlogger"
private const val PREF_DEVICE = "device_address"

private val LargeTypography = Typography(
    bodyLarge = TextStyle(fontSize = 20.sp, lineHeight = 28.sp),
    bodyMedium = TextStyle(fontSize = 18.sp, lineHeight = 26.sp),
    titleMedium = TextStyle(fontSize = 22.sp, lineHeight = 28.sp),
    labelLarge = TextStyle(fontSize = 20.sp),
)

class MainActivity : ComponentActivity() {
    private val resumeTick = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        registerAll(this) // hands-free start triggers; idempotent
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(), typography = LargeTypography) {
                Surface(Modifier.fillMaxSize()) {
                    CaptureScreen(resumeTick.intValue)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumeTick.intValue++
    }
}

private data class BondedDevice(val name: String, val address: String)

private sealed interface Bonded {
    data class Found(val devices: List<BondedDevice>) : Bonded
    data class Problem(val message: String) : Bonded
}

@SuppressLint("MissingPermission") // Only called once BLUETOOTH_CONNECT is verified granted.
private fun loadBonded(context: Context): Bonded {
    val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        ?: return Bonded.Problem("This phone has no Bluetooth adapter.")
    if (!adapter.isEnabled) return Bonded.Problem("Bluetooth is off. Turn it on, then come back.")
    return try {
        Bonded.Found(adapter.bondedDevices.map { BondedDevice(it.name ?: it.address, it.address) }.sortedBy { it.name })
    } catch (e: SecurityException) {
        Bonded.Problem("Bluetooth permission was revoked.")
    }
}

private fun hasPermission(context: Context, permission: String) =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

private fun captureDirs(context: Context): List<File> =
    LogExporter.capturesDir(context).listFiles { f -> f.isDirectory }.orEmpty().sortedByDescending { it.name }

private fun dirSize(dir: File): Long = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

private fun formatSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}

@Composable
private fun CaptureScreen(resumeTick: Int) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val status by CaptureService.status.collectAsState()

    var btGranted by remember { mutableStateOf(hasPermission(context, Manifest.permission.BLUETOOTH_CONNECT)) }
    var asked by rememberSaveable { mutableStateOf(false) }
    var autoRequested by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        btGranted = hasPermission(context, Manifest.permission.BLUETOOTH_CONNECT)
        asked = true
    }
    val permissions = arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.POST_NOTIFICATIONS)
    LaunchedEffect(Unit) {
        if (autoRequested) return@LaunchedEffect
        autoRequested = true
        if (!btGranted || !hasPermission(context, Manifest.permission.POST_NOTIFICATIONS)) launcher.launch(permissions)
    }
    // Re-check after returning from system settings.
    LaunchedEffect(resumeTick) { btGranted = hasPermission(context, Manifest.permission.BLUETOOTH_CONNECT) }
    val permanentlyDenied = asked && !btGranted &&
        (context as? Activity)?.shouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_CONNECT) == false

    // Bonded devices, reloaded on resume (the user may have paired or toggled Bluetooth).
    val bonded = remember(btGranted, resumeTick) { if (btGranted) loadBonded(context) else null }
    val prefs = remember { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    var selected by remember { mutableStateOf(prefs.getString(PREF_DEVICE, null)) }
    val devices = (bonded as? Bonded.Found)?.devices.orEmpty()
    val chosen = devices.firstOrNull { it.address == selected }
        ?: devices.firstOrNull { it.name.contains("OBDLink", ignoreCase = true) }
    var menuOpen by remember { mutableStateOf(false) }

    // Past captures and the VIN/ECU info for this capture.
    val running = status is CaptureStatus.Initializing || status is CaptureStatus.Discovered || status is CaptureStatus.Polling
    var captures by remember { mutableStateOf(emptyList<Pair<String, Long>>()) }
    LaunchedEffect(status is CaptureStatus.Ended, resumeTick) {
        captures = withContext(Dispatchers.IO) { captureDirs(context).map { it.name to dirSize(it) } }
    }
    val report by CaptureService.discovery.collectAsState()

    var sharing by remember { mutableStateOf(false) }
    var shareError by remember { mutableStateOf<String?>(null) }
    var saveMessage by remember { mutableStateOf<String?>(null) }
    var viewing by rememberSaveable { mutableStateOf<String?>(null) }

    viewing?.let { name ->
        LogViewer(File(LogExporter.capturesDir(context), name), resumeTick, onClose = { viewing = null })
        return
    }

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Fit Logger", style = MaterialTheme.typography.headlineMedium)

        if (!btGranted) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Bluetooth permission is needed to list and connect to the OBDLink adapter.")
                    if (permanentlyDenied) {
                        Text("It was denied permanently. Enable \"Nearby devices\" in the app settings.")
                        Button(onClick = {
                            context.startActivity(
                                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
                            )
                        }) { Text("Open app settings") }
                    } else {
                        Button(onClick = { launcher.launch(permissions) }) { Text("Grant permission") }
                    }
                }
            }
        } else {
            when (bonded) {
                is Bonded.Problem -> Text(bonded.message, color = MaterialTheme.colorScheme.error)
                is Bonded.Found -> if (devices.isEmpty()) {
                    Text("No paired Bluetooth devices. Pair the OBDLink MX+ in Android settings first.", color = MaterialTheme.colorScheme.error)
                } else {
                    Text("Adapter", style = MaterialTheme.typography.titleMedium)
                    Box {
                    OutlinedButton(onClick = { menuOpen = true }, enabled = !running, modifier = Modifier.fillMaxWidth()) {
                        Text(chosen?.let { "${it.name} (${it.address})" } ?: "Choose a device")
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        devices.forEach { d ->
                            DropdownMenuItem(
                                text = { Text("${d.name} (${d.address})") },
                                onClick = {
                                    selected = d.address
                                    prefs.edit().putString(PREF_DEVICE, d.address).apply()
                                    menuOpen = false
                                },
                            )
                        }
                    }
                    }
                }
                null -> Unit
            }
        }

        if (running) {
            Button(
                onClick = { context.startService(Intent(context, CaptureService::class.java).setAction(CaptureService.ACTION_STOP)) },
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Stop capture") }
        } else {
            Button(
                enabled = btGranted && chosen != null,
                onClick = {
                    val addr = chosen?.address ?: return@Button
                    if (!hasPermission(context, Manifest.permission.BLUETOOTH_CONNECT)) {
                        btGranted = false
                        return@Button
                    }
                    ContextCompat.startForegroundService(
                        context,
                        Intent(context, CaptureService::class.java)
                            .setAction(CaptureService.ACTION_START)
                            .putExtra(CaptureService.EXTRA_DEVICE_ADDRESS, addr),
                    )
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Start capture") }
        }

        StatusCard(status, report)

        Text("Past captures", style = MaterialTheme.typography.titleMedium)
        if (captures.isEmpty()) {
            Text("No captures yet.")
        } else {
            Text("Tap a capture to view its log.", style = MaterialTheme.typography.bodyMedium)
            captures.forEach { (name, size) ->
                Row(
                    Modifier.fillMaxWidth().clickable { viewing = name }.padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(name)
                    Text(formatSize(size))
                }
            }
        }

        OutlinedButton(
            enabled = captures.isNotEmpty() && !sharing,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                sharing = true
                saveMessage = null
                scope.launch {
                    saveMessage = try {
                        "Saved to " + withContext(Dispatchers.IO) { LogExporter.saveToDownloads(context) }
                    } catch (e: Exception) {
                        "Could not save: ${e.message ?: e.javaClass.simpleName}"
                    } finally {
                        sharing = false
                    }
                }
            },
        ) { Text("Save logs to Downloads") }
        saveMessage?.let { Text(it) }

        Button(
            enabled = captures.isNotEmpty() && !sharing,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                sharing = true
                shareError = null
                scope.launch {
                    try {
                        val zip = withContext(Dispatchers.IO) { LogExporter.zipCaptures(context) }
                        val uri = FileProvider.getUriForFile(context, "com.fitlogger.app.files", zip)
                        val send = Intent(Intent.ACTION_SEND)
                            .setType("application/zip")
                            .putExtra(Intent.EXTRA_STREAM, uri)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        context.startActivity(Intent.createChooser(send, "Share logs"))
                    } catch (e: Exception) {
                        shareError = "Could not share logs: ${e.message ?: e.javaClass.simpleName}"
                    } finally {
                        sharing = false
                    }
                }
            },
        ) { Text(if (sharing) "Preparing..." else "Share logs") }
        shareError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

/** Full-screen, read-only view of one capture's transcript, small monospace text so it can be photographed. */
@Composable
private fun LogViewer(dir: File, refresh: Int, onClose: () -> Unit) {
    var lines by remember { mutableStateOf(listOf("Loading...")) }
    LaunchedEffect(dir, refresh) { lines = withContext(Dispatchers.IO) { TranscriptText.tail(dir) } }
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text("Back") }
        Text(dir.name, style = MaterialTheme.typography.titleMedium)
        SelectionContainer {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                lines.forEach { Text(it, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 15.sp) }
            }
        }
    }
}

@Composable
private fun StatusCard(status: CaptureStatus?, report: DiscoveryReport?) {
    val state = when (status) {
        null -> "Idle"
        is CaptureStatus.Initializing -> "Connecting"
        is CaptureStatus.Discovered -> "Discovered"
        is CaptureStatus.Polling -> "Capturing"
        is CaptureStatus.Ended -> "Ended: ${status.reason}"
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Status: $state", style = MaterialTheme.typography.titleMedium)
            if (status is CaptureStatus.Polling) {
                Text("Requests: ${status.requests}")
                Text("Rate: ${String.format(Locale.US, "%.1f", status.requestsPerSec)} req/s")
                status.lastError?.let { Text("Last error: $it", color = MaterialTheme.colorScheme.error) }
            }
            report?.let {
                Text("VIN: ${it.vin ?: "not reported"}")
                Text("ECUs: ${it.ecus.size}")
            }
        }
    }
}
