package com.fitlogger.app.phone

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import com.fitlogger.app.gps.fixWallMs
import com.fitlogger.app.gps.shouldLogGpsError
import com.fitlogger.obd.record.PHONE_SOURCE
import com.fitlogger.obd.record.Sample
import kotlin.math.sqrt

/** The phone's motion and pressure sensors that are binned per second. */
enum class PhoneSensorKind { ACCEL, GYRO, LIN_ACCEL, PRESSURE }

/**
 * One raw sensor event in Android's units: m/s² (accelerometer, linear acceleration), rad/s (gyroscope) or hPa
 * (barometer, [x] only). [elapsedNanos] is `SensorEvent.timestamp` (the elapsedRealtimeNanos clock).
 */
data class PhoneSensorEvent(val kind: PhoneSensorKind, val elapsedNanos: Long, val x: Float, val y: Float = 0f, val z: Float = 0f)

/**
 * One battery/thermal read. [level]/[scale] as in ACTION_BATTERY_CHANGED, [tempTenthsC] in tenths of °C, [plugged]
 * the BATTERY_PLUGGED_* value (0 = on battery), [thermalStatus] PowerManager's 0-6 status. Null = not available.
 */
data class PhoneBatteryReading(
    val level: Int?,
    val scale: Int?,
    val tempTenthsC: Int?,
    val plugged: Int?,
    val thermalStatus: Int?,
)

private const val RAD_TO_DEG = 180.0 / Math.PI

/** Battery and thermal samples at [tMs]; values Android did not give are left out. */
fun batteryToSamples(tMs: Long, r: PhoneBatteryReading): List<Sample> = buildList {
    fun add(key: String, v: Double) = add(Sample(tMs, PHONE_SOURCE, key, v, null))
    if (r.level != null && r.scale != null && r.level >= 0 && r.scale > 0) add("phone_battery_pct", r.level * 100.0 / r.scale)
    r.tempTenthsC?.let { add("phone_battery_temp", it / 10.0) }
    r.plugged?.takeIf { it >= 0 }?.let { add("phone_charging", if (it != 0) 1.0 else 0.0) }
    r.thermalStatus?.takeIf { it in 0..6 }?.let { add("phone_thermal", it.toDouble()) }
}

/**
 * Turns raw sensor events into one set of samples per sensor per completed UTC second, stamped at the start of that
 * second: the mean of each axis for the accelerometer (m/s²) and gyroscope (rad/s → deg/s), the mean pressure
 * (hPa → kPa), and the largest vector magnitude for linear acceleration (m/s²). A second is complete when the same
 * sensor reports in a later second, or when any sensor reports two seconds later (so a sensor that goes quiet is not
 * held back). The second still open when recording stops is dropped. Events older than a sensor's open second, events
 * for a second already written and non-finite values are ignored. Not thread-safe: feed it from one thread.
 */
class PhoneSensorBinner {
    private class Bin(val second: Long) {
        var n = 0
        var sx = 0.0
        var sy = 0.0
        var sz = 0.0
        var maxMag = 0.0
    }

    private val open = HashMap<PhoneSensorKind, Bin>()

    /** The last second written per sensor: a late event for it (or earlier) is dropped, so no second is written twice. */
    private val lastEmitted = HashMap<PhoneSensorKind, Long>()

    /** Adds one event at wall time [wallMs]; returns the samples of every second this event completed. */
    fun add(kind: PhoneSensorKind, wallMs: Long, x: Float, y: Float = 0f, z: Float = 0f): List<Sample> {
        val out = ArrayList<Sample>()
        val second = Math.floorDiv(wallMs, 1000L)
        for (k in PhoneSensorKind.entries) {
            val b = open[k] ?: continue
            if ((k == kind && b.second < second) || b.second <= second - 2) {
                emit(k, b, out)
                open.remove(k)
                lastEmitted[k] = b.second
            }
        }
        val values = if (kind == PhoneSensorKind.PRESSURE) listOf(x) else listOf(x, y, z)
        val written = lastEmitted[kind]
        if (values.all { it.isFinite() } && (written == null || second > written)) {
            val b = open[kind]
            if (b == null || b.second == second) {
                (b ?: Bin(second).also { open[kind] = it }).apply {
                    n++
                    sx += x
                    sy += y
                    sz += z
                    maxMag = maxOf(maxMag, sqrt(x.toDouble() * x + y.toDouble() * y + z.toDouble() * z))
                }
            }
        }
        return out
    }

    private fun emit(kind: PhoneSensorKind, b: Bin, out: MutableList<Sample>) {
        val t = b.second * 1000L
        fun add(key: String, v: Double) = out.add(Sample(t, PHONE_SOURCE, key, v, null))
        when (kind) {
            PhoneSensorKind.ACCEL -> {
                add("phone_accel_x", b.sx / b.n)
                add("phone_accel_y", b.sy / b.n)
                add("phone_accel_z", b.sz / b.n)
            }
            PhoneSensorKind.GYRO -> {
                add("phone_gyro_x", b.sx / b.n * RAD_TO_DEG)
                add("phone_gyro_y", b.sy / b.n * RAD_TO_DEG)
                add("phone_gyro_z", b.sz / b.n * RAD_TO_DEG)
            }
            PhoneSensorKind.LIN_ACCEL -> add("phone_lin_accel_max", b.maxMag)
            PhoneSensorKind.PRESSURE -> add("phone_pressure", b.sx / b.n / 10.0)
        }
    }
}

/** Seam between [PhoneSensors] and the platform so JVM tests can use a fake. Callbacks arrive on one background thread. */
interface PhoneSensorSource {
    fun start(onEvent: (PhoneSensorEvent) -> Unit, onBattery: (PhoneBatteryReading) -> Unit, onError: (Throwable) -> Unit)
    fun stop()
}

/** How often the battery and thermal status are read. */
const val PHONE_BATTERY_EVERY_MS = 15_000L

/**
 * Real [PhoneSensorSource]: accelerometer, gyroscope, linear acceleration and barometer at SENSOR_DELAY_GAME on a
 * dedicated HandlerThread (sensors the phone lacks are skipped), plus the sticky ACTION_BATTERY_CHANGED intent and
 * PowerManager's thermal status every [PHONE_BATTERY_EVERY_MS].
 */
class AndroidPhoneSensorSource(private val context: Context) : PhoneSensorSource {
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var listener: SensorEventListener? = null
    private var batteryTick: Runnable? = null

    /** Set by [stop] so a battery tick that is running never re-posts itself to a quitting looper. */
    @Volatile private var stopped = false

    private val kinds = mapOf(
        Sensor.TYPE_ACCELEROMETER to PhoneSensorKind.ACCEL,
        Sensor.TYPE_GYROSCOPE to PhoneSensorKind.GYRO,
        Sensor.TYPE_LINEAR_ACCELERATION to PhoneSensorKind.LIN_ACCEL,
        Sensor.TYPE_PRESSURE to PhoneSensorKind.PRESSURE,
    )

    @Synchronized
    override fun start(onEvent: (PhoneSensorEvent) -> Unit, onBattery: (PhoneBatteryReading) -> Unit, onError: (Throwable) -> Unit) {
        if (thread != null) return
        stopped = false
        val t = HandlerThread("phone-sensors").also { it.start() }
        val h = Handler(t.looper)
        thread = t
        handler = h
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        if (sm != null) {
            val l = object : SensorEventListener {
                override fun onSensorChanged(e: SensorEvent) {
                    try {
                        val kind = kinds[e.sensor.type] ?: return
                        val v = e.values
                        onEvent(
                            PhoneSensorEvent(
                                kind, e.timestamp, v[0],
                                if (v.size > 1) v[1] else 0f,
                                if (v.size > 2) v[2] else 0f,
                            ),
                        )
                    } catch (x: Throwable) {
                        onError(x)
                    }
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }
            listener = l
            for (type in kinds.keys) {
                try {
                    val s = sm.getDefaultSensor(type) ?: continue
                    if (!sm.registerListener(l, s, SensorManager.SENSOR_DELAY_GAME, h)) {
                        onError(IllegalStateException("could not register phone sensor ${s.name} (type $type)"))
                    }
                } catch (x: Exception) {
                    onError(x)
                }
            }
        }
        val tick = object : Runnable {
            override fun run() {
                try {
                    onBattery(readBattery())
                } catch (x: Throwable) {
                    onError(x)
                }
                if (!stopped) h.postDelayed(this, PHONE_BATTERY_EVERY_MS)
            }
        }
        batteryTick = tick
        h.post(tick)
    }

    private fun readBattery(): PhoneBatteryReading {
        val i: Intent? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        fun extra(name: String): Int? = i?.getIntExtra(name, Int.MIN_VALUE)?.takeIf { it != Int.MIN_VALUE }
        // currentThermalStatus needs API 29; minSdk is 31, so it is always there.
        val thermal = (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.currentThermalStatus
        return PhoneBatteryReading(
            level = extra(BatteryManager.EXTRA_LEVEL),
            scale = extra(BatteryManager.EXTRA_SCALE),
            tempTenthsC = extra(BatteryManager.EXTRA_TEMPERATURE),
            plugged = extra(BatteryManager.EXTRA_PLUGGED),
            thermalStatus = thermal,
        )
    }

    @Synchronized
    override fun stop() {
        val t = thread ?: return
        stopped = true
        listener?.let { l -> runCatching { (context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager)?.unregisterListener(l) } }
        batteryTick?.let { handler?.removeCallbacks(it) }
        t.quitSafely()
        thread = null
        handler = null
        listener = null
        batteryTick = null
    }
}

/**
 * Records the phone's own sensors as PHONE samples while started. [wallNow] is the trip's wall clock (epoch ms) and
 * [elapsedNanos] the monotonic clock sensor events are timed on, so phone samples line up with OBD samples. Nothing
 * thrown while handling an event (including by [onSamples], which writes to the database) escapes: it goes to
 * [onError] (first per [start], then at most one an hour, the same rule as GPS errors) and recording carries on.
 * [onError] runs on the sensor thread and must not block; anything it throws is swallowed. [start] and [stop] are
 * idempotent.
 */
class PhoneSensors(
    private val source: PhoneSensorSource,
    private val wallNow: () -> Long,
    private val elapsedNanos: () -> Long,
    private val onSamples: (List<Sample>) -> Unit,
    private val onError: (Throwable) -> Unit,
) {
    constructor(context: Context, wallNow: () -> Long, onSamples: (List<Sample>) -> Unit, onError: (Throwable) -> Unit) :
        this(AndroidPhoneSensorSource(context.applicationContext), wallNow, SystemClock::elapsedRealtimeNanos, onSamples, onError)

    private var started = false

    /** Bumped by every [start] and [stop]: callbacks of an earlier start see a stale value and do nothing. */
    @Volatile private var generation = 0L
    private var lastErrorLoggedMs: Long? = null
    private var errorLoggedThisTrip = false

    @Synchronized
    fun start() {
        if (started) return
        started = true
        lastErrorLoggedMs = null
        errorLoggedThisTrip = false
        val binner = PhoneSensorBinner() // a fresh one per start: a stopped trip's open second is dropped
        val gen = ++generation
        try {
            source.start(
                { e ->
                    if (gen != generation) return@start
                    try {
                        val wallMs = fixWallMs(wallNow(), elapsedNanos(), e.elapsedNanos)
                        val out = binner.add(e.kind, wallMs, e.x, e.y, e.z)
                        if (out.isNotEmpty()) onSamples(out)
                    } catch (t: Throwable) {
                        reportError(t)
                    }
                },
                { r ->
                    if (gen != generation) return@start
                    try {
                        val out = batteryToSamples(wallNow(), r)
                        if (out.isNotEmpty()) onSamples(out)
                    } catch (t: Throwable) {
                        reportError(t)
                    }
                },
                { t -> if (gen == generation) reportError(t) },
            )
        } catch (t: Throwable) {
            reportError(t)
        }
    }

    @Synchronized
    fun stop() {
        if (!started) return
        started = false
        generation++
        try {
            source.stop()
        } catch (t: Throwable) {
            reportError(t)
        }
    }

    private fun reportError(t: Throwable) {
        try {
            val nowMs = elapsedNanos() / 1_000_000L
            val log = synchronized(this) {
                shouldLogGpsError(lastErrorLoggedMs, nowMs, !errorLoggedThisTrip).also {
                    if (it) {
                        lastErrorLoggedMs = nowMs
                        errorLoggedThisTrip = true
                    }
                }
            }
            if (log) onError(t)
        } catch (_: Throwable) {
            // A sensor callback must never throw back into the platform.
        }
    }
}
