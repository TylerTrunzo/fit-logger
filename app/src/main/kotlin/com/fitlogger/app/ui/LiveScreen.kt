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
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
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
import com.fitlogger.app.auto.AutoStartState
import com.fitlogger.app.data.RoomTripStore
import com.fitlogger.obd.pids.PidCatalog
import com.fitlogger.obd.record.RecorderStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.TimeZone

private const val KM_PER_MI = 1.609344

/** The six readings shown big, in this order. */
private val KEY_READINGS = listOf("speed", "rpm", "coolant_1", "stft_b1", "ltft_b1", "module_voltage")

/** Kilometres for a typed odometer value in [unit] ("km" or "mi"); null when [text] is not a positive number. */
internal fun odometerKm(text: String, unit: String): Double? {
    val v = text.trim().replace(',', '.').toDoubleOrNull() ?: return null
    if (!v.isFinite() || v < 0) return null
    return if (unit == Prefs.ODOMETER_MI) v * KM_PER_MI else v
}

private fun batteryOk(c: Context) =
    c.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(c.packageName) == true

@Composable
fun LiveScreen(resumeTick: Int, onFix: () -> Unit) {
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
    val batteryMissing = remember(resumeTick) { !batteryOk(context) }

    val recorder = state.recorder
    val statusText = when {
        state.paused -> "Paused"
        recorder is RecorderStatus.Recording ->
            "Recording ${Units.duration(((now - recorder.startedMs) / 1000.0).coerceAtLeast(0.0))}, " +
                String.format(Locale.US, "%.1f values/s", recorder.valuesPerSec)
        recorder is RecorderStatus.Waiting -> "Waiting for engine"
        recorder is RecorderStatus.Connecting || state.probing -> "Looking for adapter"
        recorder is RecorderStatus.Ended -> "Ended: ${recorder.reason}"
        else -> "Not logging"
    }
    val active = !state.paused && (state.probing || (recorder != null && recorder !is RecorderStatus.Ended))

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(statusText, fontSize = 30.sp, fontWeight = FontWeight.Bold)
        state.lastError?.let { Text(it, color = MaterialTheme.colorScheme.error) }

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

        val dtcs = (recorder as? RecorderStatus.Recording)?.dtcs.orEmpty()
        Text(if (dtcs.isEmpty()) "No trouble codes" else "Trouble codes: " + dtcs.joinToString(", "), fontSize = 22.sp)

        if (active) {
            Button(
                modifier = Modifier.fillMaxWidth(),
                onClick = { ContextCompat.startForegroundService(context, Intent(context, TripService::class.java).setAction(TripService.ACTION_PAUSE)) },
            ) { Text("Pause logging") }
        } else {
            Button(
                modifier = Modifier.fillMaxWidth(),
                onClick = { ContextCompat.startForegroundService(context, Intent(context, TripService::class.java).setAction(TripService.ACTION_START_NOW)) },
            ) { Text("Start logging now") }
        }

        // Odometer: owner-entered, never guessed.
        val unit = remember(resumeTick) { Prefs.odometerUnit(context) }
        var typed by remember { mutableStateOf("") }
        var message by remember { mutableStateOf<String?>(null) }
        Text("Odometer now", style = MaterialTheme.typography.titleMedium)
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

        if (latest.isNotEmpty()) {
            Text("All values", style = MaterialTheme.typography.titleMedium)
            latest.entries.sortedBy { it.key }.forEach { (key, v) ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(PidCatalog.channel(key)?.label ?: key, Modifier.weight(1f), fontSize = 16.sp)
                    Text(
                        Units.display(key, v.first, imperial) + "  (${((now - v.second) / 1000).coerceAtLeast(0)} s)",
                        fontSize = 16.sp,
                    )
                }
            }
        }
    }
}
