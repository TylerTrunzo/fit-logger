package com.fitlogger.app.auto

import android.content.Context
import com.fitlogger.app.ui.Prefs

/*
 * The car-Bluetooth trigger must never be the OBD adapter itself: the adapter's link drops would then read as "the
 * car turned off" and cancel every Pause. Pure rules here; [clearCarIfAdapter] applies them to the stored setting.
 */

/** Notice shown once on the Live screen after [clearCarIfAdapter] turned the setting off. */
const val CAR_CLEARED_NOTICE =
    "The car Bluetooth setting pointed at the OBDLink, so it was turned off. Choose the car's own radio, or leave it off."

/** Whether [car] and [adapter] are the same device (case-insensitive); false when either is null or empty. */
fun carIsAdapter(adapter: String?, car: String?): Boolean =
    !adapter.isNullOrEmpty() && !car.isNullOrEmpty() && adapter.equals(car, ignoreCase = true)

/** The addresses the car picker may offer: [bonded] without the adapter. */
fun carChoices(bonded: List<String>, adapter: String?): List<String> =
    bonded.filterNot { carIsAdapter(adapter, it) }

/** Whether an ACL event for [device] should drive the car trigger: it is the stored [car] and not the [adapter]. */
fun acceptCarEvent(device: String, car: String?, adapter: String?): Boolean =
    !car.isNullOrEmpty() && device.equals(car, ignoreCase = true) && !carIsAdapter(adapter, device)

/**
 * One-time, idempotent clear: when the stored car address equals the adapter's, leaves the notice for the Live screen
 * and removes the car setting. Both writes are committed (synchronously) so no receiver can read the stale value
 * afterwards; the notice goes first so a crash in between only repeats the clear. Returns whether it cleared.
 * Blocking disk write: call from app start or service start, which are cheap and rare.
 */
fun clearCarIfAdapter(context: Context): Boolean {
    val ctx = context.applicationContext
    val car = Prefs.car(ctx)
    val stored = car.getString(Prefs.KEY_CAR_BT, null)
    if (!carIsAdapter(Prefs.adapter(ctx).getString(Prefs.KEY_ADAPTER, null), stored)) return false
    Prefs.app(ctx).edit().putBoolean(Prefs.KEY_CAR_BT_CLEARED_NOTICE, true).commit()
    car.edit().remove(Prefs.KEY_CAR_BT).commit()
    return true
}
