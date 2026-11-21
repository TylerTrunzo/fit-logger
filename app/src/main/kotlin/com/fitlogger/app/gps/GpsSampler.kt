package com.fitlogger.app.gps

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.HandlerThread
import com.fitlogger.obd.record.Sample

/** Plain-value GPS fix; [timeMs] is the fix's own time (`Location.time`, epoch ms). Absent fields are null. */
data class GpsFix(
    val timeMs: Long,
    val lat: Double,
    val lon: Double,
    val altM: Double?,
    val speedMps: Float?,
    val bearingDeg: Float?,
    val accuracyM: Float?,
)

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

class GpsSampler(private val source: LocationSource, private val onSamples: (List<Sample>) -> Unit) {
    constructor(context: Context, onSamples: (List<Sample>) -> Unit) :
        this(AndroidLocationSource(context.applicationContext), onSamples)

    private var started = false

    @Synchronized
    fun start() {
        if (started) return
        started = true
        source.start { f ->
            onSamples(locationToSamples(f.timeMs, f.lat, f.lon, f.altM, f.speedMps, f.bearingDeg, f.accuracyM))
        }
    }

    @Synchronized
    fun stop() {
        if (!started) return
        started = false
        source.stop()
    }
}
