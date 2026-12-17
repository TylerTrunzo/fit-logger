package com.fitlogger.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fitlogger.app.data.RoomTripStore
import com.fitlogger.obd.fuel.FillUp
import com.fitlogger.obd.fuel.TankEconomy
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private class FillUpRows(val fills: List<FillUp>, val economy: Map<Long, Double?>)

/** All fill-ups, newest first, with the real full-to-full economy of each. Tap one to edit it. */
@Composable
fun FillUpsScreen(resumeTick: Int, onAdd: () -> Unit, onEdit: (Long) -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    val imperial = remember(resumeTick) { Prefs.imperial(context) }
    val odoUnit = remember(resumeTick) { Prefs.odometerUnit(context) }
    var rows by remember { mutableStateOf<FillUpRows?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(resumeTick) {
        try {
            rows = withContext(Dispatchers.IO) {
                val fills = RoomTripStore.get(context).fillUps()
                FillUpRows(fills.sortedWith(compareByDescending<FillUp> { it.tMs }.thenByDescending { it.id }), TankEconomy.economies(fills))
            }
        } catch (e: Exception) {
            error = "Could not load fill-ups: ${e.message ?: e.javaClass.simpleName}"
        }
    }
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Fill-ups", style = MaterialTheme.typography.headlineMedium)
        Button(onClick = onAdd, modifier = Modifier.fillMaxWidth()) { Text("Log fill-up") }
        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("Back to trips") }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val r = rows
        when {
            r == null && error == null -> Text("Loading...")
            r != null && r.fills.isEmpty() -> Text("No fill-ups yet. Log one each time you fill up; fill the tank to full each time for a real economy figure.")
            r != null -> r.fills.forEach { f ->
                Card(Modifier.fillMaxWidth().clickable { onEdit(f.id) }) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(tripLocalTime(f.tMs, f.utcOffsetMin), fontSize = 20.sp)
                        val amount = if (imperial) "${fmt(f.litres / L_PER_GAL)} gal" else "${fmt(f.litres)} L"
                        Text(amount + if (f.full) " - filled to full" else " - partial fill")
                        Text("Odometer: " + (f.odometerKm?.let { odometerText(it, odoUnit) } ?: "not recorded"))
                        val eco = r.economy[f.id]
                        Text("Economy: " + (eco?.let { Units.display("economy_est_l_per_100km", it, imperial) } ?: "—"))
                        f.totalPrice?.let { Text("Price: " + String.format(Locale.US, "%.2f", it)) }
                    }
                }
            }
        }
    }
}

internal const val L_PER_GAL = 3.785411784

internal fun fmt(v: Double): String = String.format(Locale.US, "%.2f", v)

/** [km] as "139,427 km" or "86,640 mi" in the owner's odometer unit. */
internal fun odometerText(km: Double, unit: String): String {
    val v = if (unit == Prefs.ODOMETER_MI) km / 1.609344 else km
    return String.format(Locale.US, "%,d %s", Math.round(v), unit)
}
