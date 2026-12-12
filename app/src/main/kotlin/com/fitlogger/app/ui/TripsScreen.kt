package com.fitlogger.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.fitlogger.app.data.ClosedTripRow
import com.fitlogger.app.data.RoomTripStore
import com.fitlogger.app.data.SummaryJson
import com.fitlogger.app.data.TripCloser
import com.fitlogger.app.data.SummaryRefresher
import com.fitlogger.app.data.WeatherEntity
import com.fitlogger.obd.export.WorkbookSheets
import com.fitlogger.obd.fuel.TankEconomy
import com.fitlogger.obd.fuel.TankResult
import com.fitlogger.obd.record.TripSummarizer
import com.fitlogger.obd.record.TripSummary
import com.fitlogger.obd.warn.Warning
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Local date and time at the trip's own stored UTC offset, never the phone's current zone. */
internal fun tripLocalTime(epochMs: Long, utcOffsetMin: Int): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        .format(Date(epochMs + utcOffsetMin * 60_000L))

private const val NOTE_DEBOUNCE_MS = 1_000L

private class TripItem(val row: ClosedTripRow, val summary: TripSummary?)

private fun loadTrips(context: android.content.Context): List<TripItem> =
    RoomTripStore.get(context).closedTrips().map { r ->
        TripItem(r, r.summaryJson?.let { runCatching { SummaryJson.decode(it) }.getOrNull() })
    }

/** Note saves run one at a time, off the main thread, and outlive the screen so leaving it never loses text. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
private val noteSaves = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

@Composable
fun TripsScreen(
    resumeTick: Int,
    onExport: () -> Unit,
    onLogFillUp: () -> Unit,
    onOpenFillUps: () -> Unit,
    onRestore: () -> Unit,
    /** A trip whose detail to open as soon as the list has loaded (from the after-trip notification), or null. */
    openTripId: Long? = null,
    onOpenTripHandled: () -> Unit = {},
) {
    val context = LocalContext.current
    val imperial = remember(resumeTick) { Prefs.imperial(context) }
    var trips by remember { mutableStateOf<List<TripItem>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var open by remember { mutableStateOf<TripItem?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }

    // Old trip summaries are recalculated in the background at app start; the list reloads when that ends.
    val refreshProgress by SummaryRefresher.sharedProgress.collectAsState()
    val refreshing = refreshProgress != null

    LaunchedEffect(resumeTick, refreshing) {
        try {
            trips = withContext(Dispatchers.IO) { loadTrips(context) }
        } catch (e: Exception) {
            error = "Could not load trips: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    LaunchedEffect(trips, openTripId) {
        val id = openTripId ?: return@LaunchedEffect
        val list = trips ?: return@LaunchedEffect
        // The list may predate the trip (it ended after the list loaded): resolve reloads once before giving up.
        val result = try {
            withContext(Dispatchers.IO) { resolveTripRequest(list, id, { it.row.id }) { loadTrips(context) } }
        } catch (e: Exception) {
            notice = "Could not open that trip: ${e.message ?: e.javaClass.simpleName}"
            onOpenTripHandled()
            return@LaunchedEffect
        }
        onOpenTripHandled()
        when (result) {
            is TripRequestResult.Open -> { notice = null; open = result.item }
            is TripRequestResult.Missing -> notice = "That trip could not be found."
        }
        if (result.list !== list) trips = result.list
    }

    open?.let { item ->
        BackHandler { open = null }
        SummaryTable(item, imperial) { open = null }
        return
    }

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Trips", style = MaterialTheme.typography.headlineMedium)
        Button(onClick = onExport, modifier = Modifier.fillMaxWidth()) { Text("Export") }
        Button(onClick = onLogFillUp, modifier = Modifier.fillMaxWidth()) { Text("Log fill-up") }
        Button(onClick = onOpenFillUps, modifier = Modifier.fillMaxWidth()) { Text("Fill-ups") }
        refreshProgress?.let { (done, total) -> Text("Updating trip summaries… $done of $total") }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        notice?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val list = trips
        when {
            list == null && error == null -> Text("Loading...")
            list != null && list.isEmpty() -> {
                Text("No finished trips yet.")
                // First run (or after Delete all data): offer to bring the history back from a backup.
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Had Fit Logger before? Your trips can come back from a backup.")
                        Button(onClick = onRestore, modifier = Modifier.fillMaxWidth()) { Text("Restore from backup") }
                    }
                }
            }
            list != null -> list.forEach { item -> TripRowCard(item, imperial) { open = item } }
        }
    }
}

@Composable
private fun TripRowCard(item: TripItem, imperial: Boolean, onClick: () -> Unit) {
    val r = item.row
    val n = item.summary?.numbers.orEmpty()
    val dur = n["duration_s"] ?: ((r.endMs - r.startMs) / 1000.0)
    val flags = buildList {
        if ((n["dtc_count"] ?: 0.0) > 0) add("DTC")
        if (r.shortTrip) add("short")
        if (r.closeReason == TripCloser.REASON) add("interrupted")
    }
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(tripLocalTime(r.startMs, r.utcOffsetMin), fontSize = 20.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(Units.duration(dur))
                (n["trip_distance_km"] ?: n["distance_km"])?.let { Text(Units.display("trip_distance_km", it, imperial)) }
                n["economy_est_l_per_100km"]?.let { Text(Units.display("economy_est_l_per_100km", it, imperial) + " (est.)") }
            }
            if (flags.isNotEmpty()) Text(flags.joinToString(" | "), color = MaterialTheme.colorScheme.error)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SummaryTable(item: TripItem, imperial: Boolean, onBack: () -> Unit) {
    var doc by remember { mutableStateOf<Pair<String, String>?>(null) }
    val context = LocalContext.current
    val warnings by produceState<List<Warning>?>(null, item.row.id) {
        value = withContext(Dispatchers.IO) { runCatching { RoomTripStore.get(context).warnings(item.row.id) }.getOrNull() }
    }
    val imperialUnits = imperial
    // Fill-ups and typed odometer readings are blocking DB reads: load them off the main thread.
    val tankAndOdo by produceState<Result<Pair<TankResult, Pair<Double?, Double?>>>?>(null, item.row.id) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val store = RoomTripStore.get(context)
                TankEconomy.tankFor(item.row.startMs, store.fillUps()) to
                    WorkbookSheets.odometerFor(item.row.startMs, item.row.endMs, store.odometer())
            }
        }
    }
    val tripId = item.row.id
    val scope = rememberCoroutineScope()
    val weather by produceState<List<WeatherEntity>?>(null, tripId) {
        value = withContext(Dispatchers.IO) { runCatching { RoomTripStore.get(context).weather(tripId) }.getOrNull() }
    }
    var tags by remember(tripId) { mutableStateOf<Set<String>?>(null) }
    val draft = remember(tripId) { NoteDraft("") }
    var noteText by remember(tripId) { mutableStateOf<String?>(null) }
    var noteSaved by remember(tripId) { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(tripId) {
        withContext(Dispatchers.IO) {
            runCatching { RoomTripStore.get(context).let { it.tags(tripId) to (it.note(tripId) ?: "") } }.getOrNull()
        }?.let { (t, n) -> tags = t; draft.reset(n); noteText = n }
    }
    // Notes save by themselves: about 1 s after the last keystroke, and at once when this detail is left or the app
    // goes to the background (Android may kill it there before the 1 s passes).
    val appContext = context.applicationContext
    val flushNote = {
        draft.pending()?.let { text ->
            noteSaves.launch { runCatching { RoomTripStore.get(appContext).setNote(tripId, text, System.currentTimeMillis()) } }
        }
    }
    LaunchedEffect(noteText) {
        if (noteText == null || draft.pending() == null) return@LaunchedEffect
        delay(NOTE_DEBOUNCE_MS)
        val text = draft.pending() ?: return@LaunchedEffect
        val failure = withContext(noteSaves.coroutineContext) {
            runCatching { RoomTripStore.get(appContext).setNote(tripId, text, System.currentTimeMillis()) }.exceptionOrNull()
        }
        if (failure == null) {
            draft.markSaved(text)
            noteSaved = draft.pending() == null
            saveError = null
        } else {
            saveError = "Could not save the note: ${failure.message ?: failure.javaClass.simpleName}"
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(tripId, lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) flushNote() }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            flushNote()
        }
    }
    doc?.let { (key, text) ->
        AlertDialog(
            onDismissRequest = { doc = null },
            confirmButton = { TextButton(onClick = { doc = null }) { Text("Close") } },
            title = { Text(key) },
            text = { Text(text) },
        )
    }
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Button(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("Back to trips") }
        Text(tripLocalTime(item.row.startMs, item.row.utcOffsetMin), style = MaterialTheme.typography.titleMedium)
        TripHeaderCard(
            headerRows(
                item.summary,
                tankAndOdo?.getOrNull()?.first ?: TankResult.NoFillUps,
                tankAndOdo?.getOrNull()?.second ?: (null to null),
                imperial,
                warnings?.size,
                loadFailed = tankAndOdo?.isFailure == true,
            ),
        )
        Text("Tags", style = MaterialTheme.typography.titleSmall)
        val currentTags = tags
        if (currentTags == null) {
            Text("Could not load tags.", fontSize = 15.sp)
        } else {
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TRIP_TAGS.forEach { tag ->
                    FilterChip(
                        selected = tag in currentTags,
                        onClick = {
                            val next = if (tag in currentTags) currentTags - tag else currentTags + tag
                            tags = next
                            scope.launch {
                                saveError = withContext(Dispatchers.IO) {
                                    runCatching { RoomTripStore.get(context).setTags(tripId, next) }
                                        .exceptionOrNull()?.let { "Could not save tags: ${it.message ?: it.javaClass.simpleName}" }
                                }
                            }
                        },
                        label = { Text(tag, fontSize = 16.sp) },
                    )
                }
            }
        }
        Text("Note", style = MaterialTheme.typography.titleSmall)
        val currentNote = noteText
        if (currentNote == null) {
            Text("Could not load the note.", fontSize = 15.sp)
        } else {
            OutlinedTextField(
                value = currentNote,
                onValueChange = { draft.edit(it); noteSaved = false; noteText = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("Your note about this trip (saved automatically)") },
            )
            if (noteSaved) Text("Saved", fontSize = 14.sp)
        }
        saveError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Text("Weather (from Open-Meteo, not measured by the car)", style = MaterialTheme.typography.titleSmall)
        if (weather == null) {
            Text("Could not load weather.", fontSize = 15.sp)
        } else {
            listOf("start" to "Start", "end" to "End").forEach { (which, label) ->
                Text("$label: ${weatherLine(weather.orEmpty().firstOrNull { it.which == which }, imperialUnits)}", fontSize = 15.sp)
            }
        }
        Text("Warnings", style = MaterialTheme.typography.titleSmall)
        when {
            warnings == null -> Text("Could not load warnings.", fontSize = 15.sp)
            warnings.orEmpty().isEmpty() -> Text("No warnings", fontSize = 15.sp)
            else -> warnings.orEmpty().forEach { w ->
                Text((if (w.live) "Live: " else "") + w.detail, fontSize = 15.sp, color = MaterialTheme.colorScheme.error)
            }
        }
        Text("All numbers", style = MaterialTheme.typography.titleSmall)
        Text("Press and hold a row to see how it is computed.", fontSize = 14.sp)
        val s = item.summary
        if (s == null) {
            Text("No summary was stored for this trip.")
        } else {
            TripSummarizer.columnDocs.forEach { (key, docText) ->
                val value = if (key in s.numbers) s.numbers[key]?.let { Units.display(key, it, imperial) } else s.texts[key]
                Row(
                    Modifier.fillMaxWidth().combinedClickable(onClick = {}, onLongClick = { doc = key to docText }).padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(summaryKeyLabel(key), Modifier.weight(1f), fontSize = 15.sp)
                    Text(value ?: "-", Modifier.weight(1f), fontSize = 15.sp)
                }
            }
        }
    }
}

/** Row label in the "All numbers" list: CVT fluid temperature is never proven, so its rows say so. */
internal fun summaryKeyLabel(key: String): String =
    if (key.startsWith("cvt_fluid_temp")) "$key (unconfirmed)" else key
