package com.fitlogger.app.ui

import android.content.Context
import android.content.SharedPreferences
import com.fitlogger.app.TripService
import com.fitlogger.app.auto.AutoStartState

/** Every SharedPreferences file and key the screens use, in one place (Tasks 11 and 14 reuse the display ones). */
object Prefs {
    /** Adapter choice: the same file and key the Phase 0 screen and [TripService] already use. */
    const val ADAPTER_FILE = TripService.ADAPTER_PREFS
    const val KEY_ADAPTER = TripService.PREF_DEVICE
    /**
     * String, in [ADAPTER_FILE]: name of the [com.fitlogger.app.SocketMethod] that last connected (tried first; only
     * the order changes, so a stale value after choosing another adapter costs at most one extra socket).
     */
    const val KEY_LAST_SOCKET_METHOD = "last_socket_method"

    /** Car Bluetooth device: written here, read by the auto-start receivers. Empty or missing = off. */
    const val CAR_FILE = AutoStartState.PREFS
    const val KEY_CAR_BT = AutoStartState.PREF_CAR_BT_ADDRESS

    /** Display settings. */
    const val DISPLAY_FILE = "display"
    /** Boolean, default true: screens show miles, mph, Fahrenheit... Stored data and exports stay metric. */
    const val KEY_IMPERIAL = "imperial"
    const val DEFAULT_IMPERIAL = true
    /** "km" (default) or "mi": the unit the owner types odometer readings in. */
    const val KEY_ODOMETER_UNIT = "odometer_unit"
    const val ODOMETER_KM = "km"
    const val ODOMETER_MI = "mi"

    /** App state. */
    const val APP_FILE = "app_state"
    /** Boolean: the first-run setup was finished or skipped through. */
    const val KEY_SETUP_DONE = "setup_done"
    /** Long, epoch ms UTC: when the last successful backup's snapshot was taken (missing = never). */
    const val KEY_LAST_BACKUP_MS = "last_backup_ms"
    /** String: a one-time message after startup recovered from a failed restore (shown once, then removed). */
    const val KEY_RESTORE_RECOVERY = "restore_recovery_message"
    /** String: a one-time message after SQLite reported the database corrupt and it was set aside (shown once). */
    const val KEY_DB_DAMAGED = "db_damaged_message"
    /**
     * Boolean: a damaged database could not be moved aside and is still at the live path. The next start retries the
     * move before Room opens the file; dismissing the message does not clear it (only a successful move or a restore).
     */
    const val KEY_DB_DAMAGED_IN_PLACE = "db_damaged_in_place"

    /** Boolean: the car Bluetooth setting was cleared because it was the adapter; the Live screen shows it once. */
    const val KEY_CAR_BT_CLEARED_NOTICE = "car_bt_cleared_notice"

    /** Boolean, default true: look up each trip's weather (rounded location and date go to Open-Meteo, on Wi-Fi). */
    const val KEY_WEATHER_ON = "weather_on"
    const val DEFAULT_WEATHER_ON = true

    /** Boolean, default true: looking for the adapter for 3 min when the phone starts charging away from Wi-Fi. */
    const val KEY_CHARGING_START = "charging_start"
    const val DEFAULT_CHARGING_START = true

    /** Boolean, default true: read the Honda data blocks during trips (applies from the next connection). */
    const val KEY_HONDA_LEARNING = "honda_learning"
    const val DEFAULT_HONDA_LEARNING = true
    /** Boolean, default true: record the phone's own sensors during trips (applies from the next connection). */
    const val KEY_PHONE_SENSORS = "phone_sensors"
    const val DEFAULT_PHONE_SENSORS = true
    /** Boolean, default true: read the adapter voltage back-to-back while waiting for the engine (applies from the next connection). */
    const val KEY_CRANK_WATCH = "crank_watch"
    const val DEFAULT_CRANK_WATCH = true
    /**
     * Boolean, default false: ask the adapter for a known number of reply lines so it answers sooner (applies from
     * the next connection). Off until the owner turns it on: it has not been tried on the car.
     */
    const val KEY_QUICK_REPLIES = "quick_replies"
    const val DEFAULT_QUICK_REPLIES = false
    /** String: JSON of each Honda block's remembered class (a scheduling hint kept between trips). */
    const val KEY_HONDA_CLASSES = "honda_block_classes"

    fun adapter(c: Context): SharedPreferences = c.getSharedPreferences(ADAPTER_FILE, Context.MODE_PRIVATE)
    fun car(c: Context): SharedPreferences = c.getSharedPreferences(CAR_FILE, Context.MODE_PRIVATE)
    fun display(c: Context): SharedPreferences = c.getSharedPreferences(DISPLAY_FILE, Context.MODE_PRIVATE)
    fun app(c: Context): SharedPreferences = c.getSharedPreferences(APP_FILE, Context.MODE_PRIVATE)

    fun imperial(c: Context): Boolean = display(c).getBoolean(KEY_IMPERIAL, DEFAULT_IMPERIAL)
    fun odometerUnit(c: Context): String = display(c).getString(KEY_ODOMETER_UNIT, ODOMETER_KM) ?: ODOMETER_KM
    fun weatherOn(c: Context): Boolean = app(c).getBoolean(KEY_WEATHER_ON, DEFAULT_WEATHER_ON)
    fun chargingStart(c: Context): Boolean = app(c).getBoolean(KEY_CHARGING_START, DEFAULT_CHARGING_START)
    fun hondaLearning(c: Context): Boolean = app(c).getBoolean(KEY_HONDA_LEARNING, DEFAULT_HONDA_LEARNING)
    fun phoneSensors(c: Context): Boolean = app(c).getBoolean(KEY_PHONE_SENSORS, DEFAULT_PHONE_SENSORS)
    fun crankWatch(c: Context): Boolean = app(c).getBoolean(KEY_CRANK_WATCH, DEFAULT_CRANK_WATCH)
    fun quickReplies(c: Context): Boolean = app(c).getBoolean(KEY_QUICK_REPLIES, DEFAULT_QUICK_REPLIES)
    fun setupDone(c: Context): Boolean = app(c).getBoolean(KEY_SETUP_DONE, false)
    fun lastBackupMs(c: Context): Long? = app(c).getLong(KEY_LAST_BACKUP_MS, -1).takeIf { it >= 0 }
}
