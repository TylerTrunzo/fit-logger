package com.fitlogger.app.ui

import android.content.Context
import android.content.Intent
import android.os.PowerManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.fitlogger.app.TripService
import com.fitlogger.app.liveControls
import com.fitlogger.app.auto.AutoStartState
import com.fitlogger.app.auto.CAR_CLEARED_NOTICE
import com.fitlogger.app.data.RoomTripStore
import com.fitlogger.obd.pids.DtcMeanings
import com.fitlogger.obd.pids.PidCatalog
import com.fitlogger.obd.record.RecorderStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.TimeZone

/** The six readings shown big, in this order. */
private val KEY_READINGS = listOf("speed", "rpm", "coolant_1", "stft_b1", "ltft_b1", "module_voltage")

private fun batteryOk(c: Context) =
    c.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(c.packageName) == true

@Composable
fun LiveScreen(resumeTick: Int, onFix: () -> Unit, onOpenLearningTest: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by TripService.status.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1000)
        }
    }
    val imperial = remember(resumeTick) { Prefs.imperial(context) }
    val block = remember(resumeTick, now / 5000) {
        Prefs.car(context).getString(AutoStartState.PREF_LAST_BLOCK, null)
    }
    var carNotice by remember { mutableStateOf(Prefs.app(context).getBoolean(Prefs.KEY_CAR_BT_CLEARED_NOTICE, false)) }
    val batteryMissing = remember(resumeTick) { !batteryOk(context) }

    val recorder = state.recorder
    val controls = liveControls(state, now)
    var confirmPause by remember { mutableStateOf(false) }

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (carNotice) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(CAR_CLEARED_NOTICE)
                    OutlinedButton(onClick = {
                        Prefs.app(context).edit().remove(Prefs.KEY_CAR_BT_CLEARED_NOTICE).apply()
                        carNotice = false
                    }) { Text("Dismiss") }
                }
            }
        }
        state.liveAlert?.let { Text(it, color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold) }
        Text(controls.status, fontSize = 30.sp, fontWeight = FontWeight.Bold)
        state.lastError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (controls.showStart) {
            Button(
                modifier = Modifier.fillMaxWidth(),
                onClick = { ContextCompat.startForegroundService(context, Intent(context, TripService::class.java).setAction(TripService.ACTION_START_NOW)) },
            ) { Text("Start logging now") }
        }
        if (controls.showStop) {
            // Ends only the search (never a recording or an open trip); hands-free triggers keep working.
            OutlinedButton(
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    context.startService(
                        Intent(context, TripService::class.java)
                            .setAction(TripService.ACTION_STOP)
                            .putExtra(TripService.EXTRA_ONLY_IF_PROBING, true),
                    )
                },
            ) { Text("Stop searching") }
        }

        if (block != null || batteryMissing) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (block != null) Text("Auto-start is blocked: $block", color = MaterialTheme.colorScheme.error)
                    if (batteryMissing) Text("Battery optimization is on: Android may stop logging in the background.")
                    OutlinedButton(onClick = onFix) { Text("Fix") }
                }
            }
        }

        val latest = (recorder as? RecorderStatus.Recording)?.latest.orEmpty()
        KEY_READINGS.chunked(2).forEach { pair ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                pair.forEach { key ->
                    Column(Modifier.weight(1f)) {
                        Text(PidCatalog.channel(key)?.label ?: key, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            latest[key]?.let { Units.display(key, it.first, imperial) } ?: "-",
                            fontSize = 38.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
        }

        val car = carRows(latest, now, imperial)
        Text("Car", style = MaterialTheme.typography.titleMedium)
        car.forEach { (label, text) ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(label, Modifier.weight(1f), fontSize = 16.sp)
                Text(text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }
        }

        val dtcs = (recorder as? RecorderStatus.Recording)?.dtcs.orEmpty()
        Text(if (dtcs.isEmpty()) "No trouble codes" else "Trouble codes:", fontSize = 22.sp)
        dtcs.forEach { Text(DtcMeanings.label(it), fontSize = 18.sp) }

        OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = onOpenLearningTest) { Text("Learning test") }

        // Odometer: owner-entered, never guessed.
        val unit = remember(resumeTick) { Prefs.odometerUnit(context) }
        var typed by remember { mutableStateOf("") }
        var message by remember { mutableStateOf<String?>(null) }
        Text("Odometer (type it in)", style = MaterialTheme.typography.titleMedium)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = typed,
                onValueChange = { typed = it; message = null },
                label = { Text("Reading ($unit)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f),
            )
            Button(onClick = {
                val km = odometerKm(typed, unit)
                if (km == null) {
                    message = "Type a number."
                    return@Button
                }
                val t = System.currentTimeMillis()
                val offset = TimeZone.getDefault().getOffset(t) / 60_000
                scope.launch {
                    message = try {
                        withContext(Dispatchers.IO) { RoomTripStore.get(context).addOdometer(t, offset, km, unit) }
                        typed = ""
                        "Saved."
                    } catch (e: Exception) {
                        "Could not save: ${e.message ?: e.javaClass.simpleName}"
                    }
                }
            }, modifier = Modifier.padding(top = 8.dp)) { Text("Save") }
        }
        message?.let { Text(it) }

        if (controls.showPause) {
            OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = { confirmPause = true }) { Text("Pause logging") }
        }

        if (latest.isNotEmpty()) {
            Text("All values", style = MaterialTheme.typography.titleMedium)
            latest.entries.sortedBy { it.key }.forEach { (key, v) ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(liveValueLabel(key), Modifier.weight(1f), fontSize = 16.sp)
                    Text(
                        Units.display(key, v.first, imperial) + "  (${((now - v.second) / 1000).coerceAtLeast(0)} s)",
                        fontSize = 16.sp,
                    )
                }
            }
        }
    }

    if (confirmPause) {
        AlertDialog(
            onDismissRequest = { confirmPause = false },
            text = { Text("Pause logging until you leave the car?") },
            confirmButton = {
                TextButton(onClick = {
                    confirmPause = false
                    ContextCompat.startForegroundService(context, Intent(context, TripService::class.java).setAction(TripService.ACTION_PAUSE))
                }) { Text("Pause") }
            },
            dismissButton = { TextButton(onClick = { confirmPause = false }) { Text("Cancel") } },
        )
    }
}
