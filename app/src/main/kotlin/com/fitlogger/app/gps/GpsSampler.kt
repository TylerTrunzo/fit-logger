package com.fitlogger.app.gps

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.HandlerThread
import android.os.SystemClock
import com.fitlogger.obd.record.Sample

/**
 * Plain-value GPS fix. [timeMs] is `Location.time` (GNSS/phone epoch ms, informational only); [elapsedRealtimeNanos]
 * is when the fix was taken on the monotonic clock (`Location.elapsedRealtimeNanos`), which is what samples are
 * stamped from ([fixWallMs]). Absent fields are null.
 */
data class GpsFix(
    val timeMs: Long,
    val lat: Double,
    val lon: Double,
    val altM: Double?,
    val speedMps: Float?,
    val bearingDeg: Float?,
    val accuracyM: Float?,
    val elapsedRealtimeNanos: Long,
)

/**
 * A fix's time on the trip's wall clock: [wallNowMs] (the recorder's monotonic-corrected clock) minus the fix's age
 * on the monotonic clock, so GPS samples line up with OBD samples whatever `Location.time` or the phone clock say.
 */
fun fixWallMs(wallNowMs: Long, nowElapsedNanos: Long, fixElapsedNanos: Long): Long =
    wallNowMs - Math.round((nowElapsedNanos - fixElapsedNanos) / 1e6)

/** Seam between [GpsSampler] and the platform so JVM tests can use a fake. Callbacks arrive on a background thread. */
interface LocationSource {
    fun start(listener: (GpsFix) -> Unit)
    fun stop()
}

fun locationToSamples(
    tMs: Long,
    lat: Double,
    lon: Double,
    altM: Double?,
    speedMps: Float?,
    bearingDeg: Float?,
    accuracyM: Float?,
): List<Sample> = buildList {
    add(Sample(tMs, "GPS", "gps_lat", lat, null))
    add(Sample(tMs, "GPS", "gps_lon", lon, null))
    altM?.let { add(Sample(tMs, "GPS", "gps_alt_m", it, null)) }
    speedMps?.let { add(Sample(tMs, "GPS", "gps_speed_kmh", it.toDouble() * 3.6, null)) }
    bearingDeg?.let { add(Sample(tMs, "GPS", "gps_bearing_deg", it.toDouble(), null)) }
    accuracyM?.let { add(Sample(tMs, "GPS", "gps_accuracy_m", it.toDouble(), null)) }
}

/** Real [LocationSource]: GPS_PROVIDER at 1000 ms on a dedicated HandlerThread (never the main looper). */
class AndroidLocationSource(private val context: Context) : LocationSource {
    private var thread: HandlerThread? = null
    private var listener: LocationListener? = null

    @Synchronized
    override fun start(listener: (GpsFix) -> Unit) {
        if (this.listener != null) return
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        val t = HandlerThread("gps-sampler").also { it.start() }
        val l = LocationListener { loc: Location ->
            listener(
                GpsFix(
                    timeMs = loc.time,
                    lat = loc.latitude,
                    lon = loc.longitude,
                    altM = if (loc.hasAltitude()) loc.altitude else null,
                    speedMps = if (loc.hasSpeed()) loc.speed else null,
                    bearingDeg = if (loc.hasBearing()) loc.bearing else null,
                    accuracyM = if (loc.hasAccuracy()) loc.accuracy else null,
                    elapsedRealtimeNanos = loc.elapsedRealtimeNanos,
                ),
            )
        }
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, l, t.looper)
        } catch (_: SecurityException) {
            t.quitSafely()
            return
        } catch (_: IllegalArgumentException) { // no GPS provider on this device
            t.quitSafely()
            return
        }
        thread = t
        this.listener = l
    }

    @Synchronized
    override fun stop() {
        val l = listener ?: return
        (context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager)?.removeUpdates(l)
        thread?.quitSafely()
        thread = null
        listener = null
    }
}

/** Minimum gap between two logged GPS errors within one trip. */
const val GPS_ERROR_MIN_GAP_MS = 3_600_000L

/** Whether a GPS listener error is written as an event: the first of a trip, then at most one an hour. */
fun shouldLogGpsError(lastLoggedMs: Long?, nowMs: Long, firstThisTrip: Boolean): Boolean =
    firstThisTrip || lastLoggedMs == null || nowMs - lastLoggedMs >= GPS_ERROR_MIN_GAP_MS

/**
 * [wallNow] is the trip's wall clock (epoch ms) and [elapsedNanos] the monotonic clock the fixes are timed on.
 * Nothing thrown while handling a fix (including by [onSamples], which writes to the database) escapes the listener:
 * it is passed to [onError] (first per [start], then at most one an hour) and GPS keeps running. [onError] runs on the
 * GPS thread and must not block; anything it throws is swallowed.
 */
class GpsSampler(
    private val source: LocationSource,
    private val wallNow: () -> Long,
    private val elapsedNanos: () -> Long,
    private val onSamples: (List<Sample>) -> Unit,
    private val onError: (Throwable) -> Unit,
) {
    constructor(context: Context, wallNow: () -> Long, onSamples: (List<Sample>) -> Unit, onError: (Throwable) -> Unit) :
        this(AndroidLocationSource(context.applicationContext), wallNow, SystemClock::elapsedRealtimeNanos, onSamples, onError)

    private var started = false
    private var lastErrorLoggedMs: Long? = null
    private var errorLoggedThisTrip = false

    @Synchronized
    fun start() {
        if (started) return
        started = true
        lastErrorLoggedMs = null
        errorLoggedThisTrip = false
        source.start { f ->
            try {
                val tMs = fixWallMs(wallNow(), elapsedNanos(), f.elapsedRealtimeNanos)
                onSamples(locationToSamples(tMs, f.lat, f.lon, f.altM, f.speedMps, f.bearingDeg, f.accuracyM))
            } catch (t: Throwable) {
                reportError(t)
            }
        }
    }

    @Synchronized
    fun stop() {
        if (!started) return
        started = false
        source.stop()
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
            // The listener must never throw back into the platform.
        }
    }
}
