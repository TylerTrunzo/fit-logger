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
import androidx.activity.compose.BackHandler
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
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
import com.fitlogger.app.auto.clearCarIfAdapter
import com.fitlogger.app.auto.registerAll
import com.fitlogger.app.backup.scheduleBackups
import com.fitlogger.app.weather.scheduleWeather
import com.fitlogger.app.data.FitDatabase
import com.fitlogger.app.honda.GuidedTests
import com.fitlogger.app.ui.BackupsScreen
import com.fitlogger.app.ui.Bonded
import com.fitlogger.app.ui.ExportScreen
import com.fitlogger.app.ui.FillUpScreen
import com.fitlogger.app.ui.FillUpsScreen
import com.fitlogger.app.ui.LearningTestScreen
import com.fitlogger.app.ui.LiveScreen
import com.fitlogger.app.ui.TripsScreen
import com.fitlogger.app.ui.Prefs
import com.fitlogger.app.ui.ScanScreen
import com.fitlogger.app.ui.SettingsScreen
import com.fitlogger.app.ui.DashboardScreen
import com.fitlogger.app.ui.SetupScreen
import com.fitlogger.app.ui.hasPermission
import com.fitlogger.app.ui.loadBonded
import com.fitlogger.obd.CaptureStatus
import com.fitlogger.obd.DiscoveryReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

private val LargeTypography = Typography(
    bodyLarge = TextStyle(fontSize = 20.sp, lineHeight = 28.sp),
    bodyMedium = TextStyle(fontSize = 18.sp, lineHeight = 26.sp),
    titleMedium = TextStyle(fontSize = 22.sp, lineHeight = 28.sp),
    labelLarge = TextStyle(fontSize = 20.sp),
)

/** Top-level screens shown by [MainActivity]; Dashboard, Live, Trips and Settings are the bottom-navigation tabs. */
enum class Screen { Setup, Live, Trips, Settings, Diagnostic, Export, Backups, Scan, LearningTest, FillUps, FillUp, Dashboard }

class MainActivity : ComponentActivity() {
    private val resumeTick = mutableIntStateOf(0)

    /** Trip whose detail the after-trip notification asked to open; cleared once the Trips screen has opened it. */
    private val pendingTripId = mutableStateOf<Long?>(null)

    companion object {
        /** Trip id sent by the after-trip notification's "Tag this trip" action: opens that trip's detail with its tags. */
        const val EXTRA_TAG_TRIP_ID = "tagTripId"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        clearCarIfAdapter(this) // before any receiver can act on a car address that is the adapter
        registerAll(this) // hands-free start triggers; idempotent
        scheduleBackups(this) // daily automatic backup; idempotent
        scheduleWeather(this) // daily weather backfill on Wi-Fi; idempotent
        com.fitlogger.app.data.SummaryRefresher.start(this) // recalculates old trip summaries once; ignored while running
        // The setup walkthrough on first run, otherwise the Dashboard.
        readTagTripId(intent)
        val start = when {
            pendingTripId.value != null -> Screen.Trips
            Prefs.setupDone(this) -> Screen.Dashboard
            else -> Screen.Setup
        }
        setContent {
            var screen by rememberSaveable { mutableStateOf(start) }
            // A new notification tap while the app is open: go to the Trips tab (its detail opens from pendingTripId).
            LaunchedEffect(pendingTripId.value) { if (pendingTripId.value != null) screen = Screen.Trips }
            // Backups opens from Settings or from the empty Trips list; back returns there.
            var backupsFrom by rememberSaveable { mutableStateOf(Screen.Settings) }
            // The learning test opens from Live or from Settings; back returns there.
            var learningFrom by rememberSaveable { mutableStateOf(Screen.Live) }
            // The system back button leaves the sub-screens instead of closing the app.
            BackHandler(enabled = screen == Screen.Diagnostic || screen == Screen.Scan || (screen == Screen.Setup && Prefs.setupDone(this))) {
                screen = Screen.Settings
            }
            BackHandler(enabled = screen == Screen.Export || screen == Screen.FillUps) { screen = Screen.Trips }
            // Fill-up form: -1 means a new fill-up; it returns to the list, or to Trips when opened from the Trips button.
            var fillUpId by rememberSaveable { mutableStateOf(-1L) }
            var fillUpFromList by rememberSaveable { mutableStateOf(false) }
            BackHandler(enabled = screen == Screen.Backups) { screen = backupsFrom }
            // While the learning test runs, its screen asks before stopping it.
            val guided by GuidedTests.controller.view.collectAsState()
            BackHandler(enabled = screen == Screen.LearningTest && !guided.running) { screen = learningFrom }
            // Opening the database first finishes or undoes an interrupted restore; say so once if it had to.
            // A damaged database that was set aside is announced the same way (title, text, prefs key).
            var recovery by remember { mutableStateOf<Triple<String, String, String>?>(null) }
            LaunchedEffect(Unit) {
                val prefs = Prefs.app(this@MainActivity)
                val damaged = { prefs.getString(Prefs.KEY_DB_DAMAGED, null)?.let { Triple("Database damaged", it, Prefs.KEY_DB_DAMAGED) } }
                // Read before any database access: if the database cannot be used, the owner still learns why.
                recovery = withContext(Dispatchers.IO) { damaged() }
                recovery = withContext(Dispatchers.IO) {
                    runCatching { FitDatabase.get(this@MainActivity).openHelper.writableDatabase }
                    prefs.getString(Prefs.KEY_RESTORE_RECOVERY, null)?.let { Triple("Restore not finished", it, Prefs.KEY_RESTORE_RECOVERY) }
                        ?: damaged()
                }
            }
            MaterialTheme(colorScheme = darkColorScheme(), typography = LargeTypography) {
                recovery?.let { (title, text, key) ->
                    val dismiss = {
                        Prefs.app(this).edit().remove(key).apply()
                        recovery = Prefs.app(this).getString(Prefs.KEY_DB_DAMAGED, null)
                            ?.takeIf { key != Prefs.KEY_DB_DAMAGED }?.let { Triple("Database damaged", it, Prefs.KEY_DB_DAMAGED) }
                    }
                    AlertDialog(
                        onDismissRequest = dismiss,
                        confirmButton = { TextButton(onClick = dismiss) { Text("OK") } },
                        title = { Text(title) },
                        text = { Text(text) },
                    )
                }
                val tabs = listOf(Screen.Dashboard to "Dashboard", Screen.Live to "Live", Screen.Trips to "Trips", Screen.Settings to "Settings")
                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    bottomBar = {
                        if (tabs.any { it.first == screen }) {
                            NavigationBar {
                                tabs.forEach { (tab, label) ->
                                    NavigationBarItem(
                                        selected = screen == tab,
                                        onClick = { screen = tab },
                                        icon = {},
                                        label = { Text(label, fontSize = 18.sp) },
                                        alwaysShowLabel = true,
                                    )
                                }
                            }
                        }
                    },
                ) { padding ->
                    Surface(Modifier.fillMaxSize().padding(padding)) {
                        when (screen) {
                            Screen.Setup -> SetupScreen(resumeTick.intValue) {
                                Prefs.app(this).edit().putBoolean(Prefs.KEY_SETUP_DONE, true).apply()
                                screen = Screen.Dashboard
                            }
                            Screen.Dashboard -> DashboardScreen(resumeTick.intValue)
                            Screen.Live -> LiveScreen(
                                resumeTick.intValue,
                                onFix = { screen = Screen.Setup },
                                onOpenLearningTest = { learningFrom = Screen.Live; screen = Screen.LearningTest },
                            )
                            Screen.Trips -> TripsScreen(
                                resumeTick.intValue,
                                onExport = { screen = Screen.Export },
                                onLogFillUp = { fillUpId = -1L; fillUpFromList = false; screen = Screen.FillUp },
                                onOpenFillUps = { screen = Screen.FillUps },
                                onRestore = { backupsFrom = Screen.Trips; screen = Screen.Backups },
                                openTripId = pendingTripId.value,
                                onOpenTripHandled = { pendingTripId.value = null },
                            )
                            Screen.Settings -> SettingsScreen(
                                resumeTick.intValue,
                                onOpenSetup = { screen = Screen.Setup },
                                onOpenDiagnostic = { screen = Screen.Diagnostic },
                                onOpenBackups = { backupsFrom = Screen.Settings; screen = Screen.Backups },
                                onOpenScan = { screen = Screen.Scan },
                                onOpenLearningTest = { learningFrom = Screen.Settings; screen = Screen.LearningTest },
                            )
                            Screen.Backups -> BackupsScreen(resumeTick.intValue, onBack = { screen = backupsFrom })
                            Screen.FillUps -> FillUpsScreen(
                                resumeTick.intValue,
                                onAdd = { fillUpId = -1L; fillUpFromList = true; screen = Screen.FillUp },
                                onEdit = { fillUpId = it; fillUpFromList = true; screen = Screen.FillUp },
                                onBack = { screen = Screen.Trips },
                            )
                            Screen.FillUp -> FillUpScreen(
                                editId = fillUpId.takeIf { it >= 0 },
                                onDone = { screen = if (fillUpFromList) Screen.FillUps else Screen.Trips },
                            )
                            Screen.Export -> ExportScreen(onBack = { screen = Screen.Trips })
                            Screen.Diagnostic -> CaptureScreen(resumeTick.intValue) { screen = Screen.Settings }
                            Screen.Scan -> ScanScreen(resumeTick.intValue) { screen = Screen.Settings }
                            Screen.LearningTest -> LearningTestScreen(onBack = { screen = learningFrom })
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        readTagTripId(intent)
    }

    private fun readTagTripId(intent: Intent?) {
        val id = intent?.getLongExtra(EXTRA_TAG_TRIP_ID, -1L) ?: -1L
        if (id > 0) pendingTripId.value = id
        intent?.removeExtra(EXTRA_TAG_TRIP_ID)
    }

    override fun onResume() {
        super.onResume()
        resumeTick.intValue++
    }
}

private fun captureDirs(context: Context): List<File> =
    LogExporter.capturesDir(context).listFiles { f -> f.isDirectory }.orEmpty().sortedByDescending { it.name }

private fun dirSize(dir: File): Long = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

private fun formatSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}

@Composable
private fun CaptureScreen(resumeTick: Int, onBack: () -> Unit) {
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
    val selected = remember(resumeTick) { Prefs.adapter(context).getString(Prefs.KEY_ADAPTER, null) }
    val devices = (bonded as? Bonded.Found)?.devices.orEmpty()
    val chosen = devices.firstOrNull { it.address == selected }
        ?: devices.firstOrNull { it.name.contains("OBDLink", ignoreCase = true) }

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
        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("Back to Settings") }
        Text("Diagnostic capture", style = MaterialTheme.typography.headlineMedium)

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
                    Text(chosen?.let { "${it.name} (${it.address})" } ?: "None chosen. Pick one in Settings.")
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
