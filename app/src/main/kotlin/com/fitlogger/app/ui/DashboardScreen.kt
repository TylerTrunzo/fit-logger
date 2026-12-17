package com.fitlogger.app.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fitlogger.app.TripService
import com.fitlogger.app.data.RoomTripStore
import com.fitlogger.app.data.SummaryJson
import com.fitlogger.obd.record.RecorderStatus
import com.fitlogger.obd.record.TripSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

private fun loadLastTrip(context: Context): TripSummary? = runCatching {
    RoomTripStore.get(context).closedTrips().firstNotNullOfOrNull { r ->
        r.summaryJson?.let { runCatching { SummaryJson.decode(it) }.getOrNull() }
    }
}.getOrNull()

private val GREEN = Color(0xFF1B5E20)
private val RED = Color(0xFFB71C1C)
private val GREY = Color(0xFF424242)

/** The glanceable dashboard: status bar, this trip's fuel estimate, tank / distance / time, coolant / battery / CVT. */
@Composable
fun DashboardScreen(resumeTick: Int) {
    val context = LocalContext.current
    val state by TripService.status.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val imperial = remember(resumeTick) { Prefs.imperial(context) }
    val battery = remember { BatteryWatch() }
    var lastTrip by remember { mutableStateOf<TripSummary?>(null) }

    val recording = state.recorder as? RecorderStatus.Recording
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1000)
        }
    }
    LaunchedEffect(resumeTick, recording == null) {
        if (recording == null) lastTrip = withContext(Dispatchers.IO) { loadLastTrip(context) }
    }
    // Updated on every tick (now changes each second); reset whenever we are not recording.
    val batteryLow = if (recording != null && !state.paused) battery.update(recording.latest, now) else false.also { battery.reset() }
    val view = dashView(state.recorder, state.paused, now, imperial, batteryLow, lastTrip)

    DisposableEffect(Unit) {
        val window = context.findActivity()?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    val barColor = when (view.level) {
        DashLevel.OK -> GREEN
        DashLevel.ALERT -> RED
        DashLevel.OFFLINE -> GREY
    }
    Column(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
        Text(
            view.statusText,
            color = Color.White,
            fontSize = 32.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().background(barColor).padding(vertical = 14.dp, horizontal = 8.dp),
        )
        BoxWithConstraints(Modifier.fillMaxSize().padding(12.dp)) {
            if (maxWidth > maxHeight) {
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Column(Modifier.weight(1f).fillMaxSize(), verticalArrangement = Arrangement.Center) { Headline(view) }
                    Column(Modifier.weight(1f).fillMaxSize(), verticalArrangement = Arrangement.SpaceEvenly) {
                        Numbers(view)
                        Bottom(view)
                    }
                }
            } else {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceEvenly) {
                    Headline(view)
                    Numbers(view)
                    Bottom(view)
                }
            }
        }
    }
}

@Composable
private fun Headline(v: DashView) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(v.headline, color = Color.White, fontSize = 88.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        Text(v.headlineLabel, color = Color.White, fontSize = 20.sp)
    }
}

@Composable
private fun Numbers(v: DashView) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        Cell("Tank", v.tank, 40, Modifier.weight(1f))
        Cell("Distance", v.distance, 40, Modifier.weight(1f))
        Cell("Time", v.time, 40, Modifier.weight(1f))
    }
}

@Composable
private fun Bottom(v: DashView) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        Cell("Coolant", v.coolant, 24, Modifier.weight(1f))
        Cell("Battery", v.battery, 24, Modifier.weight(1f))
        Cell("CVT (unconfirmed)", v.cvt, 24, Modifier.weight(1f))
    }
}

@Composable
private fun Cell(label: String, value: String, sizeSp: Int, modifier: Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, color = Color.White, fontSize = sizeSp.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        Text(label, color = Color.White, fontSize = 14.sp, textAlign = TextAlign.Center)
    }
}
