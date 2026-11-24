package com.fitlogger.app.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.fitlogger.app.auto.carChoices
import com.fitlogger.app.auto.clearCarIfAdapter
import com.fitlogger.app.auto.registerAll

private fun notificationsGranted(c: Context) =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || hasPermission(c, Manifest.permission.POST_NOTIFICATIONS)

private fun batteryUnrestricted(c: Context) =
    c.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(c.packageName) == true

/** Reads what is granted or chosen right now. */
internal fun readSetupState(c: Context) = SetupState(
    bluetooth = hasPermission(c, Manifest.permission.BLUETOOTH_CONNECT),
    adapter = !Prefs.adapter(c).getString(Prefs.KEY_ADAPTER, null).isNullOrEmpty(),
    notifications = notificationsGranted(c),
    location = hasPermission(c, Manifest.permission.ACCESS_FINE_LOCATION),
    backgroundLocation = hasPermission(c, Manifest.permission.ACCESS_BACKGROUND_LOCATION),
    activity = hasPermission(c, Manifest.permission.ACTIVITY_RECOGNITION),
    battery = batteryUnrestricted(c),
    carBluetooth = !Prefs.car(c).getString(Prefs.KEY_CAR_BT, null).isNullOrEmpty(),
)

private fun openAppSettings(c: Context) =
    c.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", c.packageName, null)))

/**
 * One step at a time: a plain reason and one button. [resumeTick] changes whenever the activity resumes, so the
 * marks update after the user comes back from a system screen. [onFinished] is called by the last screen's button.
 */
@Composable
fun SetupScreen(resumeTick: Int, onFinished: () -> Unit) {
    val context = LocalContext.current
    var refresh by remember { mutableStateOf(0) }
    val state = remember(resumeTick, refresh) { readSetupState(context) }
    val steps = SetupStep.entries
    // Index of the step shown; steps.size means the summary. Starts at the first step not done.
    var index by rememberSaveable { mutableStateOf(firstStepToShow(readSetupState(context))?.ordinal ?: 0) }
    // Steps whose system dialog was answered with "no": the button then opens the app's settings page instead.
    var denied by remember { mutableStateOf(setOf<String>()) }

    fun afterPermission(step: SetupStep, granted: Boolean) {
        if (granted) {
            denied = denied - step.name
            if (step == SetupStep.ACTIVITY) registerAll(context) // start listening for driving right away
        } else {
            denied = denied + step.name
        }
        refresh++
    }

    val bluetoothL = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { afterPermission(SetupStep.BLUETOOTH, it) }
    val notifL = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { afterPermission(SetupStep.NOTIFICATIONS, it) }
    val locationL = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { afterPermission(SetupStep.LOCATION, it) }
    val backgroundL = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { afterPermission(SetupStep.BACKGROUND_LOCATION, it) }
    val activityL = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { afterPermission(SetupStep.ACTIVITY, it) }

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (index >= steps.size) {
            SummaryPage(state, onBack = { index = steps.size - 1 }, onFinished = onFinished)
            return@Column
        }
        val step = steps[index]
        val done = state.isDone(step)
        Text("Step ${index + 1} of ${steps.size}", style = MaterialTheme.typography.bodyMedium)
        Text((if (done) "✓ " else "") + step.title, style = MaterialTheme.typography.headlineMedium)
        Text(step.reason)
        if (step.name in denied && !done) {
            Text("Android said no. Open the app's settings and turn this on there.", color = MaterialTheme.colorScheme.error)
        }

        when {
            done -> {
                if (step == SetupStep.ADAPTER || step == SetupStep.CAR_BLUETOOTH) PickerFor(step, state.bluetooth) { refresh++ }
                Button(onClick = { index++ }, modifier = Modifier.fillMaxWidth()) { Text("Next") }
            }
            !state.available(step) -> {
                Text(
                    if (step == SetupStep.BACKGROUND_LOCATION) "Do the location step first." else "Allow Bluetooth first.",
                    color = MaterialTheme.colorScheme.error,
                )
                Button(onClick = { index-- }, modifier = Modifier.fillMaxWidth()) { Text("Back") }
            }
            step == SetupStep.ADAPTER || step == SetupStep.CAR_BLUETOOTH -> PickerFor(step, state.bluetooth) { refresh++ }
            step.name in denied -> Button(onClick = { openAppSettings(context) }, modifier = Modifier.fillMaxWidth()) { Text("Open app settings") }
            else -> Button(
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    when (step) {
                        SetupStep.BLUETOOTH -> bluetoothL.launch(Manifest.permission.BLUETOOTH_CONNECT)
                        SetupStep.NOTIFICATIONS -> notifL.launch(Manifest.permission.POST_NOTIFICATIONS)
                        SetupStep.LOCATION -> locationL.launch(Manifest.permission.ACCESS_FINE_LOCATION)
                        SetupStep.BACKGROUND_LOCATION -> backgroundL.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                        SetupStep.ACTIVITY -> activityL.launch(Manifest.permission.ACTIVITY_RECOGNITION)
                        SetupStep.BATTERY -> context.startActivity(
                            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")),
                        )
                        SetupStep.ADAPTER, SetupStep.CAR_BLUETOOTH -> Unit
                    }
                },
            ) { Text(step.button) }
        }

        if (!done) {
            TextButton(onClick = { index++ }, modifier = Modifier.fillMaxWidth()) { Text("Skip for now") }
        }
        if (index > 0) {
            OutlinedButton(onClick = { index-- }, modifier = Modifier.fillMaxWidth()) { Text("Back") }
        }
    }
}

/** The paired-device list for the adapter or car step; saves the choice under the same keys Settings uses. */
@Composable
private fun PickerFor(step: SetupStep, bluetoothGranted: Boolean, onChanged: () -> Unit) {
    val context = LocalContext.current
    val isAdapter = step == SetupStep.ADAPTER
    val prefs = if (isAdapter) Prefs.adapter(context) else Prefs.car(context)
    val key = if (isAdapter) Prefs.KEY_ADAPTER else Prefs.KEY_CAR_BT
    var selected by remember { mutableStateOf(prefs.getString(key, null)) }
    val bonded = remember(bluetoothGranted) { if (bluetoothGranted) loadBonded(context) else null }
    when (bonded) {
        is Bonded.Problem -> Text(bonded.message, color = MaterialTheme.colorScheme.error)
        is Bonded.Found -> if (bonded.devices.isEmpty()) {
            Text("No paired Bluetooth devices. Pair it in Android's Bluetooth settings first, then come back.", color = MaterialTheme.colorScheme.error)
        } else {
            val suggested = if (isAdapter) bonded.devices.firstOrNull { it.name.contains("OBDLink", ignoreCase = true) }?.address else null
            val adapterAddress = Prefs.adapter(context).getString(Prefs.KEY_ADAPTER, null)
            val choices = if (isAdapter) bonded.devices
            else bonded.devices.filter { it.address in carChoices(bonded.devices.map { d -> d.address }, adapterAddress) }
            DevicePicker(
                devices = choices,
                selected = selected ?: suggested,
                placeholder = if (isAdapter) "Choose adapter" else "Choose car device",
                onSelect = {
                    selected = it
                    prefs.edit().putString(key, it).apply()
                    if (isAdapter) clearCarIfAdapter(context)
                    onChanged()
                },
            )
            if (isAdapter && selected.isNullOrEmpty() && suggested != null) {
                Button(onClick = { selected = suggested; prefs.edit().putString(key, suggested).apply(); clearCarIfAdapter(context); onChanged() }, modifier = Modifier.fillMaxWidth()) {
                    Text("Use the OBDLink shown")
                }
            }
        }
        null -> Text("Allow Bluetooth first.", color = MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun SummaryPage(state: SetupState, onBack: () -> Unit, onFinished: () -> Unit) {
    val skipped = skippedSummary(state)
    Text("All set", style = MaterialTheme.typography.headlineMedium)
    if (skipped.isEmpty()) {
        Text("✓ Everything is allowed. Logging can start by itself when you drive.")
    } else {
        Text("These steps were skipped. You can finish them any time in Settings, under Setup and permissions.")
        skipped.forEach { (step, what) ->
            Column {
                Text(step.title, style = MaterialTheme.typography.titleMedium)
                Text("Won't work: $what")
            }
        }
    }
    Button(onClick = onFinished, modifier = Modifier.fillMaxWidth()) { Text("Finish") }
    OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("Back") }
}
