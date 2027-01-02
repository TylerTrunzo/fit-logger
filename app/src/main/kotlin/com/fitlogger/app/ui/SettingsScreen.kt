package com.fitlogger.app.ui

import android.Manifest
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.fitlogger.app.auto.carChoices
import com.fitlogger.app.auto.clearCarIfAdapter
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.fitlogger.app.CaptureService
import com.fitlogger.app.TripService
import com.fitlogger.app.scan.ScanService
import com.fitlogger.app.weather.enqueueWeatherNow
import com.fitlogger.app.backup.BackupManager
import com.fitlogger.app.data.RoomTripStore
import com.fitlogger.app.export.ExportFiles
import com.fitlogger.obd.CaptureStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** The word the owner must type before everything is deleted. */
internal const val DELETE_WORD = "DELETE"

/** True when typed text confirms deletion (exact, case-sensitive, surrounding spaces ignored). */
internal fun deleteConfirmed(typed: String) = typed.trim() == DELETE_WORD

/**
 * Delete all data: removes `trips/transcripts/` (connection transcripts) and `scans/` (Honda scan transcripts) under
 * [filesDir]; both hold the VIN.
 */
internal fun deleteTranscripts(filesDir: File) {
    val dir = File(filesDir, "trips/transcripts")
    if (dir.exists() && !dir.deleteRecursively()) throw java.io.IOException("could not delete the connection transcripts")
    val scans = File(filesDir, "scans")
    if (scans.exists() && !scans.deleteRecursively()) throw java.io.IOException("could not delete the scan transcripts")
}

@Composable
fun SettingsScreen(
    resumeTick: Int,
    onOpenSetup: () -> Unit,
    onOpenDiagnostic: () -> Unit,
    onOpenBackups: () -> Unit,
    onOpenScan: () -> Unit,
    onOpenLearningTest: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tripStatus by TripService.status.collectAsState()
    val capture by CaptureService.status.collectAsState()
    val scanning by ScanService.running.collectAsState()
    // tripStatus is read so this recomposes when the service changes state.
    val busy = tripStatus.let { !TripService.isIdle() } || scanning ||
        capture is CaptureStatus.Initializing || capture is CaptureStatus.Discovered || capture is CaptureStatus.Polling

    val btGranted = remember(resumeTick) { hasPermission(context, Manifest.permission.BLUETOOTH_CONNECT) }
    val bonded = remember(btGranted, resumeTick) { if (btGranted) loadBonded(context) else null }
    var adapter by remember(resumeTick) { mutableStateOf(Prefs.adapter(context).getString(Prefs.KEY_ADAPTER, null)) }
    var car by remember(resumeTick) { mutableStateOf(Prefs.car(context).getString(Prefs.KEY_CAR_BT, null)) }
    var imperial by remember { mutableStateOf(Prefs.imperial(context)) }
    var odometer by remember { mutableStateOf(Prefs.odometerUnit(context)) }
    var chargingStart by remember { mutableStateOf(Prefs.chargingStart(context)) }
    var weatherOn by remember { mutableStateOf(Prefs.weatherOn(context)) }
    var hondaLearning by remember { mutableStateOf(Prefs.hondaLearning(context)) }
    var phoneSensors by remember { mutableStateOf(Prefs.phoneSensors(context)) }
    var crankWatch by remember { mutableStateOf(Prefs.crankWatch(context)) }
    var quickReplies by remember { mutableStateOf(Prefs.quickReplies(context)) }

    var typed by remember { mutableStateOf("") }
    var alsoBackups by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineMedium)

        Text("Adapter", style = MaterialTheme.typography.titleMedium)
        when {
            !btGranted -> Text("Bluetooth is not allowed yet. Use \"Setup and permissions\" below.", color = MaterialTheme.colorScheme.error)
            bonded is Bonded.Problem -> Text(bonded.message, color = MaterialTheme.colorScheme.error)
            bonded is Bonded.Found && bonded.devices.isEmpty() ->
                Text("No paired Bluetooth devices. Pair the OBDLink MX+ in Android settings first.", color = MaterialTheme.colorScheme.error)
            bonded is Bonded.Found -> {
                DevicePicker(
                    devices = bonded.devices,
                    selected = adapter,
                    placeholder = "Choose a device",
                    enabled = !busy,
                    onSelect = {
                        adapter = it
                        Prefs.adapter(context).edit().putString(Prefs.KEY_ADAPTER, it).apply()
                        if (clearCarIfAdapter(context)) car = null
                    },
                )
                if (busy) Text("Stop logging or the Honda scan before changing the adapter.", style = MaterialTheme.typography.bodyMedium)
            }
        }

        Text("Car Bluetooth (optional)", style = MaterialTheme.typography.titleMedium)
        Text("Logging starts when the phone connects to this device. Leave it empty to turn that off.", style = MaterialTheme.typography.bodyMedium)
        if (bonded is Bonded.Found) {
            DevicePicker(
                devices = bonded.devices.filter { it.address in carChoices(bonded.devices.map { d -> d.address }, adapter) },
                selected = car,
                placeholder = "None",
                noneLabel = "None",
                onSelect = { car = it; Prefs.car(context).edit().putString(Prefs.KEY_CAR_BT, it).apply() },
            )
        }

        HorizontalDivider()
        Text("Display", style = MaterialTheme.typography.titleMedium)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(if (imperial) "Miles, mph, °F" else "Kilometres, km/h, °C", Modifier.weight(1f))
            Switch(checked = imperial, onCheckedChange = {
                imperial = it
                Prefs.display(context).edit().putBoolean(Prefs.KEY_IMPERIAL, it).apply()
            })
        }
        Text("Saved data and exports always stay metric.", style = MaterialTheme.typography.bodyMedium)

        Text("Start when plugged in", style = MaterialTheme.typography.titleMedium)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(if (chargingStart) "Start when plugged in is on" else "Start when plugged in is off", Modifier.weight(1f))
            Switch(checked = chargingStart, onCheckedChange = {
                chargingStart = it
                Prefs.app(context).edit().putBoolean(Prefs.KEY_CHARGING_START, it).apply()
            })
        }
        Text(
            "Looks for the OBDLink for 3 minutes when the phone starts charging away from Wi-Fi.",
            style = MaterialTheme.typography.bodyMedium,
        )

        Text("Weather", style = MaterialTheme.typography.titleMedium)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(if (weatherOn) "Weather lookup is on" else "Weather lookup is off", Modifier.weight(1f))
            Switch(checked = weatherOn, onCheckedChange = {
                weatherOn = it
                Prefs.app(context).edit().putBoolean(Prefs.KEY_WEATHER_ON, it).apply()
                if (it) enqueueWeatherNow(context)
            })
        }
        Text(
            "Sends each trip's date and location rounded to about 1 km to Open-Meteo, a free weather service, when on Wi-Fi.",
            style = MaterialTheme.typography.bodyMedium,
        )

        Text("Honda readings (CVT, wheel speeds)", style = MaterialTheme.typography.titleMedium)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(if (hondaLearning) "Honda readings are on" else "Honda readings are off", Modifier.weight(1f))
            Switch(checked = hondaLearning, onCheckedChange = {
                hondaLearning = it
                Prefs.app(context).edit().putBoolean(Prefs.KEY_HONDA_LEARNING, it).apply()
            })
        }
        Text(
            "Records the car's Honda data blocks on every drive so they can be decoded. Standard readings update about half as often while this is on. The car's own odometer is read on every trip even when this switch is off.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Text("Applies from the next connection.", style = MaterialTheme.typography.bodyMedium)
        OutlinedButton(onClick = onOpenLearningTest, modifier = Modifier.fillMaxWidth()) { Text("Learning test") }
        Text("A guided 15-minute test while parked, so the decoder has exact moments to match.", style = MaterialTheme.typography.bodyMedium)

        Text("Phone sensors", style = MaterialTheme.typography.titleMedium)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(if (phoneSensors) "Phone sensors are on" else "Phone sensors are off", Modifier.weight(1f))
            Switch(checked = phoneSensors, onCheckedChange = {
                phoneSensors = it
                Prefs.app(context).edit().putBoolean(Prefs.KEY_PHONE_SENSORS, it).apply()
            })
        }
        Text(
            "Records the phone's motion sensors, barometer, battery and temperature during trips.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Text("Applies from the next connection.", style = MaterialTheme.typography.bodyMedium)

        Text("Battery voltage at start", style = MaterialTheme.typography.titleMedium)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(if (crankWatch) "Battery voltage at start is on" else "Battery voltage at start is off", Modifier.weight(1f))
            Switch(checked = crankWatch, onCheckedChange = {
                crankWatch = it
                Prefs.app(context).edit().putBoolean(Prefs.KEY_CRANK_WATCH, it).apply()
            })
        }
        Text(
            "While waiting for the engine, reads the battery voltage many times a second to catch the dip while the engine cranks. Turn it off if trips start late or are missed.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Text("Applies from the next connection.", style = MaterialTheme.typography.bodyMedium)

        Text("Faster recording (trial)", style = MaterialTheme.typography.titleMedium)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(if (quickReplies) "Faster recording is on" else "Faster recording is off", Modifier.weight(1f))
            Switch(checked = quickReplies, onCheckedChange = {
                quickReplies = it
                Prefs.app(context).edit().putBoolean(Prefs.KEY_QUICK_REPLIES, it).apply()
            })
        }
        Text(
            "Tells the adapter how many lines each answer has, so it stops waiting once it has them. Readings should come about twice as often. " +
                "The app asks the car for exactly the same things as before. Not yet tried on this car: an answer that comes back incomplete is thrown away, " +
                "never stored. If that keeps happening, or the adapter does not accept it, the app goes back to the normal way by itself for the rest of the drive. " +
                "The export's Events sheet says what happened.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Text("Applies from the next connection.", style = MaterialTheme.typography.bodyMedium)

        Text("Odometer entry unit", style = MaterialTheme.typography.titleMedium)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            listOf(Prefs.ODOMETER_KM to "Kilometres", Prefs.ODOMETER_MI to "Miles").forEach { (value, label) ->
                val onClick = { odometer = value; Prefs.display(context).edit().putString(Prefs.KEY_ODOMETER_UNIT, value).apply() }
                if (odometer == value) Button(onClick = onClick, modifier = Modifier.weight(1f)) { Text("✓ $label") }
                else OutlinedButton(onClick = onClick, modifier = Modifier.weight(1f)) { Text(label) }
            }
        }

        HorizontalDivider()
        Button(onClick = onOpenBackups, modifier = Modifier.fillMaxWidth()) { Text("Backups") }
        Button(onClick = onOpenSetup, modifier = Modifier.fillMaxWidth()) { Text("Setup and permissions") }
        OutlinedButton(onClick = onOpenScan, modifier = Modifier.fillMaxWidth()) { Text("Honda scan") }
        OutlinedButton(onClick = onOpenDiagnostic, modifier = Modifier.fillMaxWidth()) { Text("Diagnostic capture") }

        HorizontalDivider()
        Text("Delete all data", style = MaterialTheme.typography.titleMedium)
        Text(
            "Removes every trip and reading from this phone, the connection transcripts (they include the car's VIN), " +
                "the safety copies kept by a restore and any damaged database set aside. This cannot be undone.",
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = alsoBackups, onCheckedChange = { alsoBackups = it })
            Text("Also delete backups in ${ExportFiles.BACKUP_DIR}", style = MaterialTheme.typography.bodyMedium)
        }
        OutlinedTextField(
            value = typed,
            onValueChange = { typed = it },
            label = { Text("Type $DELETE_WORD to confirm") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            enabled = deleteConfirmed(typed) && !deleting,
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                if (busy) {
                    message = "Stop logging or the Honda scan first"
                    return@Button
                }
                deleting = true
                message = null
                scope.launch {
                    message = try {
                        val removed = withContext(Dispatchers.IO) {
                            RoomTripStore.get(context).clearAll()
                            // The restore safety copies hold full old history: they go with the data.
                            BackupManager.get(context).deleteSafetyCopies()
                            // Discovery transcripts hold the VIN and the car's raw replies.
                            deleteTranscripts(context.filesDir)
                            if (alsoBackups) BackupManager.get(context).deleteAll() else null
                        }
                        typed = ""
                        "All data deleted." + (removed?.let { " $it backup(s) deleted." } ?: "")
                    } catch (e: Exception) {
                        "Could not delete: ${e.message ?: e.javaClass.simpleName}"
                    } finally {
                        deleting = false
                    }
                }
            },
        ) { Text(if (deleting) "Deleting..." else "Delete all data") }
        message?.let { Text(it, color = if (it.startsWith("All")) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error) }
    }
}
