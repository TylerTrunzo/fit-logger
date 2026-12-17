package com.fitlogger.obd.fuel

/** One fill-up. [odometerSource] is `car` (read from the dashboard), `typed` (owner entered) or `none`. */
data class FillUp(
    val id: Long,
    val tMs: Long,
    val utcOffsetMin: Int,
    val litres: Double,
    val totalPrice: Double?,
    val full: Boolean,
    val odometerKm: Double?,
    val odometerSource: String,
    val note: String?,
)

sealed interface TankResult {
    /** The tank the trip belongs to is closed by a later full fill; [lPer100km] is null when it cannot be worked out. */
    data class Closed(val lPer100km: Double?) : TankResult

    /** The trip is after the last full fill: its tank is still open. */
    data object Waiting : TankResult

    /** No full fill before the trip. */
    data object NoFillUps : TankResult
}

/** Real full-to-full economy. Null rather than wrong whenever an input is missing. */
object TankEconomy {
    const val MIN_TANK_KM = 50.0

    private fun sorted(fills: List<FillUp>) = fills.sortedWith(compareBy({ it.tMs }, { it.id }))

    /** Fill-up id to L/100 km for each full fill that has an earlier full fill; every other id maps to null. */
    fun economies(fills: List<FillUp>): Map<Long, Double?> {
        val out = LinkedHashMap<Long, Double?>()
        var prevFull: FillUp? = null
        var litres = 0.0
        for (f in sorted(fills)) {
            out[f.id] = null
            val prev = prevFull
            if (prev != null) litres += f.litres
            if (!f.full) continue
            if (prev != null) {
                val a = prev.odometerKm
                val b = f.odometerKm
                if (a != null && b != null && b - a >= MIN_TANK_KM) out[f.id] = litres / (b - a) * 100.0
            }
            prevFull = f
            litres = 0.0
        }
        return out
    }

    /** The tank interval is (last full fill at or before the trip start, first full fill after it]. */
    fun tankFor(tripStartMs: Long, fills: List<FillUp>): TankResult {
        val s = sorted(fills).filter { it.full }
        if (s.none { it.tMs <= tripStartMs }) return TankResult.NoFillUps
        val closing = s.firstOrNull { it.tMs > tripStartMs } ?: return TankResult.Waiting
        return TankResult.Closed(economies(fills)[closing.id])
    }
}
