package com.fitlogger.app.ui

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.activity.compose.BackHandler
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.fitlogger.app.data.RoomTripStore
import com.fitlogger.obd.fuel.FillUp
import java.util.Calendar
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Log a fill-up ([editId] null) or change / delete an existing one. [onDone] returns to the list. */
@Composable
fun FillUpScreen(editId: Long?, onDone: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val usGallons = remember { Prefs.imperial(context) }
    val odoUnit = remember { Prefs.odometerUnit(context) }
    val editing = editId != null
    BackHandler { onDone() }

    // Typed values survive rotation and process death; `loaded` says the fields already hold the stored fill-up (or the
    // owner's edits of it), so a reload never overwrites them.
    var loaded by rememberSaveable { mutableStateOf(!editing) }
    var original by remember { mutableStateOf<FillUp?>(null) }
    var amount by rememberSaveable { mutableStateOf("") }
    var price by rememberSaveable { mutableStateOf("") }
    var full by rememberSaveable { mutableStateOf(true) }
    var note by rememberSaveable { mutableStateOf("") }
    var tMs by rememberSaveable { mutableStateOf(System.currentTimeMillis()) }
    var offsetMin by rememberSaveable { mutableStateOf(TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60_000) }
    var typedOdo by rememberSaveable { mutableStateOf("") }
    var carReading by remember { mutableStateOf<Pair<Long, Double>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var askDelete by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(editId) {
        if (editId == null) return@LaunchedEffect
        try {
            val f = withContext(Dispatchers.IO) { RoomTripStore.get(context).fillUps().firstOrNull { it.id == editId } }
            if (f == null) {
                error = "That fill-up could not be found."
            } else {
                original = f
                if (!loaded) {
                amount = fmt(if (usGallons) f.litres / L_PER_GAL else f.litres)
                price = f.totalPrice?.let { String.format(java.util.Locale.US, "%.2f", it) } ?: ""
                full = f.full
                note = f.note ?: ""
                tMs = f.tMs
                offsetMin = f.utcOffsetMin
                if (f.odometerSource == "typed") {
                    f.odometerKm?.let { km -> typedOdo = String.format(java.util.Locale.US, "%.0f", if (odoUnit == Prefs.ODOMETER_MI) km / 1.609344 else km) }
                }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = "Could not load the fill-up: ${e.message ?: e.javaClass.simpleName}"
        }
        loaded = true
    }

    // Look up the dashboard odometer for the chosen time (new fill-up, or an edit whose time was changed).
    // Cleared first so a reading found for an earlier time is never shown or saved; Save waits for the lookup.
    val timeChanged = editing && original != null && tMs != original?.tMs
    var lookingUp by remember { mutableStateOf(false) }
    val lookupSeq = remember { IntArray(1) }
    LaunchedEffect(tMs, editing, loaded, timeChanged) {
        carReading = null
        val mine = ++lookupSeq[0]
        // Only the newest lookup may change the flag, so a cancelled one can never clear a newer one's wait.
        if (!loaded || (editing && !timeChanged)) {
            lookingUp = false
            return@LaunchedEffect
        }
        lookingUp = true
        try {
            carReading = try {
                withContext(Dispatchers.IO) { RoomTripStore.get(context).latestCarOdometer(tMs, AUTO_ODOMETER_MAX_AGE_MS) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        } finally {
            if (lookupSeq[0] == mine) lookingUp = false
        }
    }

    fun pickDate() {
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = tMs + offsetMin * 60_000L }
        DatePickerDialog(context, { _, y, m, d ->
            c.set(y, m, d)
            tMs = c.timeInMillis - offsetMin * 60_000L
        }, c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH)).show()
    }

    fun pickTime() {
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = tMs + offsetMin * 60_000L }
        TimePickerDialog(context, { _, h, min ->
            c.set(Calendar.HOUR_OF_DAY, h)
            c.set(Calendar.MINUTE, min)
            c.set(Calendar.SECOND, 0)
            c.set(Calendar.MILLISECOND, 0)
            tMs = c.timeInMillis - offsetMin * 60_000L
        }, c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), true).show()
    }

    fun save() {
        val litres = parseAmountLitres(amount, usGallons)
        if (litres == null) {
            error = "Enter how much fuel you put in, more than 0 and up to 100 litres (${if (usGallons) "about 26 gallons" else "100 L"})."
            return
        }
        val p = parsePrice(price)
        if (price.isNotBlank() && p == null) {
            error = "The price is not a number. Leave it blank if you do not want to record it."
            return
        }
        val keepStored = if (editing && !timeChanged && original?.odometerSource == "car") original?.odometerKm else null
        val typedKm = if (keepStored == null && carReading == null && typedOdo.isNotBlank()) odometerKm(typedOdo, odoUnit) else null
        if (keepStored == null && carReading == null && typedOdo.isNotBlank() && typedKm == null) {
            error = "The odometer reading is not a number I can use. Leave it blank to skip it."
            return
        }
        val (odoKm, source) = chooseOdometer(keepStored, carReading, typedKm)
        val fill = FillUp(
            id = editId ?: 0L,
            tMs = tMs,
            utcOffsetMin = offsetMin,
            litres = litres,
            totalPrice = p,
            full = full,
            odometerKm = odoKm,
            odometerSource = source,
            note = note.trim().ifEmpty { null },
        )
        error = null
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val store = RoomTripStore.get(context)
                    if (editing) store.updateFillUp(fill) else store.addFillUp(fill)
                }
                onDone()
            } catch (e: Exception) {
                error = "Could not save: ${e.message ?: e.javaClass.simpleName}"
                busy = false
            }
        }
    }

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(if (editing) "Edit fill-up" else "Log fill-up", style = MaterialTheme.typography.headlineMedium)
        if (!loaded) {
            Text("Loading...")
        } else {
            OutlinedTextField(
                value = amount,
                onValueChange = { amount = it; error = null },
                label = { Text(if (usGallons) "Fuel put in (US gallons)" else "Fuel put in (litres)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = price,
                onValueChange = { price = it; error = null },
                label = { Text("Total price (optional)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Filled to full", Modifier.weight(1f))
                Switch(checked = full, onCheckedChange = { full = it })
            }
            Text("Switch this off for a partial fill. Real economy is worked out between two fill-ups that were both filled to full.")
            Text("Date and time", style = MaterialTheme.typography.titleMedium)
            Text(tripLocalTime(tMs, offsetMin))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { pickDate() }) { Text("Change date") }
                OutlinedButton(onClick = { pickTime() }) { Text("Change time") }
            }
            Text("Odometer", style = MaterialTheme.typography.titleMedium)
            val shownCar = if (editing && !timeChanged) {
                original?.takeIf { it.odometerSource == "car" }?.odometerKm?.let { "${odometerText(it, odoUnit)}, read from the car" }
            } else {
                odometerLine(carReading, System.currentTimeMillis().coerceAtLeast(tMs))
            }
            if (shownCar != null) {
                Text(shownCar)
            } else {
                Text("The car's odometer was not read recently. Type it in, or leave it blank.")
                OutlinedTextField(
                    value = typedOdo,
                    onValueChange = { typedOdo = it; error = null },
                    label = { Text("Odometer ($odoUnit, optional)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            OutlinedTextField(
                value = note,
                onValueChange = { note = it },
                label = { Text("Note (optional)") },
                modifier = Modifier.fillMaxWidth(),
            )
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Button(onClick = { save() }, enabled = !busy && !lookingUp && (!editing || original != null), modifier = Modifier.fillMaxWidth()) { Text("Save") }
            if (editing) {
                OutlinedButton(onClick = { askDelete = true }, enabled = !busy && original != null, modifier = Modifier.fillMaxWidth()) { Text("Delete") }
            }
            OutlinedButton(onClick = onDone, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
        }
    }

    if (askDelete) {
        AlertDialog(
            onDismissRequest = { askDelete = false },
            title = { Text("Delete this fill-up?") },
            text = { Text("It will be removed, and the economy figures around it will be worked out again.") },
            confirmButton = {
                TextButton(onClick = {
                    askDelete = false
                    busy = true
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { RoomTripStore.get(context).deleteFillUp(editId!!) }
                            onDone()
                        } catch (e: Exception) {
                            error = "Could not delete: ${e.message ?: e.javaClass.simpleName}"
                            busy = false
                        }
                    }
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { askDelete = false }) { Text("Keep it") } },
        )
    }
}
