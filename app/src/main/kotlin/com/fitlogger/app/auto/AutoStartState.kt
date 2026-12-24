package com.fitlogger.app.auto

import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import com.fitlogger.app.TripService
import com.fitlogger.app.data.RoomTripStore
import com.fitlogger.app.scan.ScanService
import com.fitlogger.obd.record.TripEvent
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Loads [AutoState], runs one trigger through [AutoStartPolicy] and saves the result, all under one lock, so the
 * short-lived receivers, the worker and [TripService] share one policy memory in SharedPreferences [PREFS].
 *
 * **Who owns the pause.** The pause lives in the keys [TripService] already uses: [TripService.PREF_PAUSED] and
 * [TripService.PREF_PAUSED_AT_MS] (epoch ms). TripService writes them on `ACTION_PAUSE` and removes them on any
 * START / PROBE / RESUME (logging `resumed`). The policy reads them as its `paused` / `pausedAtMs` on every load and
 * is the only other writer: when one of its own rules ends a pause (leaving the vehicle, the car's Bluetooth
 * disconnecting, 4 h passed) it removes the same keys, logs `resumed` with the rule, and refreshes
 * [TripService.status]. The rest of the policy state (probing, connected, last attempt) is a small JSON under
 * [PREF_STATE].
 *
 * **Connected / idle.** TripService calls [onConnected] when it has a link and [onIdle] when its session ends. Because
 * a killed process never calls [onIdle], every external trigger first checks the live [TripService.status] of this
 * process: if nothing runs there, a remembered probing / connected state is stale and is cleared. The same holds for
 * the `scanning` flag: [com.fitlogger.app.scan.ScanService] feeds [Trigger.ScanStarted] / [Trigger.ScanEnded], and a
 * remembered scan with no [ScanService.isRunning] in this process is ended first.
 */
object AutoStartState {
    const val PREFS = TripService.AUTO_PREFS
    /** JSON: probing, connected, lastAttemptMs, periodicNotBeforeMs, backoffStep, chargingHandled, scanning. */
    const val PREF_STATE = "policy_state"
    /** Why the last background start of TripService was refused (for the Live screen); removed after a start works. */
    const val PREF_LAST_BLOCK = "last_block"
    const val PREF_LAST_BLOCK_MS = "last_block_ms"
    /** When the last `note` event about a refused start was written (epoch ms); see [shouldNoteBlock]. */
    const val PREF_LAST_BLOCK_NOTE_MS = "last_block_note_ms"
    /** The last `auto_start` event written and when (epoch ms); see [shouldLogAutoStart]. */
    const val PREF_LAST_AUTO_LOG = "last_auto_log"
    const val PREF_LAST_AUTO_LOG_MS = "last_auto_log_ms"
    /** Address of the car's own Bluetooth (audio) device; empty or missing = the Bluetooth trigger is off. */
    const val PREF_CAR_BT_ADDRESS = "car_bt_address"

    private val lock = Any()
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "auto-start-io").apply { isDaemon = true } }

    fun onConnected(context: Context) {
        apply(context, Trigger.AdapterConnected)
    }

    /**
     * Reports the end of a session and carries out the decision (a probe after a lost link). Runs on the caller's
     * thread (main-thread safe), which TripService needs: the start must be issued before it calls `stopSelf`.
     * Returns whether a probe start was issued and accepted.
     */
    fun onIdle(context: Context, connected: Boolean, hadTrip: Boolean, linkLost: Boolean = false): Boolean =
        executeDecision(context.applicationContext, apply(context, Trigger.RecorderIdle(connected, hadTrip, linkLost)))

    /** Feeds [t] to the policy with the persisted state and saves the state it leaves. */
    fun apply(context: Context, t: Trigger): Decision {
        val ctx = context.applicationContext
        var log: TripEvent? = null
        val decision = synchronized(lock) { applyLocked(ctx, t) { log = it } }
        // Outside the lock: a slow database must not hold up the other triggers or TripService.
        log?.let { writeEvent(ctx, it) }
        return decision
    }

    private fun applyLocked(ctx: Context, t: Trigger, onLog: (TripEvent) -> Unit): Decision {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val before = load(prefs)
        val policy = AutoStartPolicy(System::currentTimeMillis, before)
        val external = t != Trigger.AdapterConnected && t !is Trigger.RecorderIdle
        if (external && (before.probing || before.connected) && TripService.isIdle()) policy.on(Trigger.RecorderIdle())
        // A killed scan never calls ScanEnded: a remembered scanning state with no scan in this process is stale.
        val scanTrigger = t == Trigger.ScanStarted || t is Trigger.ScanEnded
        if (!scanTrigger && before.scanning && !ScanService.isRunning()) policy.on(Trigger.ScanEnded())
        val decision = policy.on(t)
        save(ctx, prefs, before, policy.state, t)
        // Which trigger arrived and what it led to: without it an export cannot say why a start was caught late.
        autoStartLogDetail(t, decision, policy.state)?.let { autoStartEvent(prefs, it) }?.let(onLog)
        return decision
    }

    /** The `auto_start` event to write, or null when it repeats the last "ignored" line within the hour ([shouldLogAutoStart]). */
    private fun autoStartEvent(prefs: SharedPreferences, detail: String): TripEvent? {
        val now = System.currentTimeMillis()
        val prevMs = if (prefs.contains(PREF_LAST_AUTO_LOG_MS)) prefs.getLong(PREF_LAST_AUTO_LOG_MS, 0) else null
        if (!shouldLogAutoStart(detail, prefs.getString(PREF_LAST_AUTO_LOG, null), prevMs, now)) return null
        prefs.edit().putString(PREF_LAST_AUTO_LOG, detail).putLong(PREF_LAST_AUTO_LOG_MS, now).apply()
        return TripEvent(now, "auto_start", detail)
    }

    private fun load(prefs: SharedPreferences): AutoState {
        val json = runCatching { JSONObject(prefs.getString(PREF_STATE, null) ?: "{}") }.getOrElse { JSONObject() }
        return AutoState(
            probing = json.optBoolean("probing", false),
            connected = json.optBoolean("connected", false),
            lastAttemptMs = if (json.has("lastAttemptMs")) json.optLong("lastAttemptMs") else null,
            periodicNotBeforeMs = if (json.has("periodicNotBeforeMs")) json.optLong("periodicNotBeforeMs") else null,
            backoffStep = json.optInt("backoffStep", 0).coerceIn(0, AutoStartPolicy.BACKOFF_MS.lastIndex),
            chargingHandled = json.optBoolean("chargingHandled", false),
            scanning = json.optBoolean("scanning", false),
            paused = prefs.getBoolean(TripService.PREF_PAUSED, false),
            pausedAtMs = if (prefs.contains(TripService.PREF_PAUSED_AT_MS)) prefs.getLong(TripService.PREF_PAUSED_AT_MS, 0) else null,
        )
    }

    private fun save(ctx: Context, prefs: SharedPreferences, before: AutoState, after: AutoState, t: Trigger) {
        val json = JSONObject()
            .put("probing", after.probing)
            .put("connected", after.connected)
            .put("backoffStep", after.backoffStep)
            .put("chargingHandled", after.chargingHandled)
            .put("scanning", after.scanning)
        after.lastAttemptMs?.let { json.put("lastAttemptMs", it) }
        after.periodicNotBeforeMs?.let { json.put("periodicNotBeforeMs", it) }
        val edit = prefs.edit().putString(PREF_STATE, json.toString())
        val pauseEnded = before.paused && !after.paused
        when {
            after.paused && (!before.paused || after.pausedAtMs != before.pausedAtMs) -> edit
                .putBoolean(TripService.PREF_PAUSED, true)
                .putLong(TripService.PREF_PAUSED_AT_MS, after.pausedAtMs ?: System.currentTimeMillis())
            pauseEnded -> edit.remove(TripService.PREF_PAUSED).remove(TripService.PREF_PAUSED_AT_MS)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) edit.apply() else edit.commit()
        if (after.paused != before.paused) TripService.reloadPaused(ctx)
        if (pauseEnded && t != Trigger.Resume) {
            val why = when (t) {
                Trigger.InVehicleExit -> "auto: left the vehicle"
                Trigger.CarBtDisconnected -> "auto: car Bluetooth disconnected"
                else -> "auto: paused for 4 h"
            }
            writeEvent(ctx, TripEvent(System.currentTimeMillis(), "resumed", why))
        }
    }

    /**
     * Records why a background start of TripService was refused: always [PREF_LAST_BLOCK] / [PREF_LAST_BLOCK_MS], and
     * a `note` event (no trip) only when the reason changed or an hour passed since the last note ([shouldNoteBlock]),
     * so a standing refusal does not add an event every 15 min.
     */
    fun recordBlocked(context: Context, reason: String) {
        val ctx = context.applicationContext
        val now = System.currentTimeMillis()
        val note = synchronized(lock) {
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val prevNoteMs = if (prefs.contains(PREF_LAST_BLOCK_NOTE_MS)) prefs.getLong(PREF_LAST_BLOCK_NOTE_MS, 0) else null
            val note = shouldNoteBlock(prefs.getString(PREF_LAST_BLOCK, null), prevNoteMs, reason, now)
            val edit = prefs.edit().putString(PREF_LAST_BLOCK, reason).putLong(PREF_LAST_BLOCK_MS, now)
            if (note) edit.putLong(PREF_LAST_BLOCK_NOTE_MS, now)
            edit.apply()
            note
        }
        if (note) writeEvent(ctx, TripEvent(now, "note", "auto-start blocked: $reason"))
    }

    fun clearBlocked(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.contains(PREF_LAST_BLOCK)) {
            prefs.edit().remove(PREF_LAST_BLOCK).remove(PREF_LAST_BLOCK_MS).remove(PREF_LAST_BLOCK_NOTE_MS).apply()
        }
    }

    /** Room refuses the main thread: write there via [io], elsewhere (a receiver's goAsync thread, the worker) inline. */
    private fun writeEvent(ctx: Context, e: TripEvent) {
        val write = { runCatching { RoomTripStore.get(ctx).insertEvent(null, e) } }
        if (Looper.myLooper() == Looper.getMainLooper()) io.execute { write() } else write()
    }
}
