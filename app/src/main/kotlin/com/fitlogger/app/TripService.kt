package com.fitlogger.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.fitlogger.app.auto.AutoStartState
import com.fitlogger.app.auto.noteNotChargingIfUnplugged
import com.fitlogger.app.backup.StorageLevel
import com.fitlogger.app.backup.phoneStorage
import com.fitlogger.app.data.FitDatabase
import com.fitlogger.app.data.RoomRecordSink
import com.fitlogger.app.data.RoomTripStore
import com.fitlogger.app.data.TripCloser
import com.fitlogger.app.gps.GpsSampler
import com.fitlogger.app.honda.PrefsBlockClassStore
import com.fitlogger.app.phone.PhoneSensors
import com.fitlogger.app.scan.ScanService
import com.fitlogger.app.ui.Prefs
import com.fitlogger.app.warn.LiveWarnings
import com.fitlogger.app.warn.Notifications
import com.fitlogger.app.warn.WarningService
import com.fitlogger.app.weather.enqueueWeatherNow
import com.fitlogger.obd.CaptureStatus
import com.fitlogger.obd.DiscoveryReport
import com.fitlogger.obd.JsonlTranscriptSink
import com.fitlogger.obd.TranscriptEntry
import com.fitlogger.obd.TranscriptSink
import com.fitlogger.obd.record.PollStat
import com.fitlogger.obd.record.RecordSink
import com.fitlogger.obd.record.RecorderConfig
import com.fitlogger.obd.record.RecorderStatus
import com.fitlogger.obd.record.TripEvent
import com.fitlogger.obd.record.TripRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Foreground service that finds the adapter, runs [TripRecorder] while connected and stores everything through
 * [RoomRecordSink]. One session (one coroutine job) per start: probe → connection(s) → stop. Commands arrive on the
 * main thread and are the only writers of [session]; the session job runs on [Dispatchers.IO] and tells the main thread
 * when it is done. A new session always waits for the previous one (also of an earlier service instance) to unwind.
 */
class TripService : Service() {
    private enum class Phase { PROBING, CONNECTED, RECONNECTING }

    /** One start-to-stop run. Fields written on the main thread are read by the job: hence volatile. */
    private class Session(
        val run: Long,
        val window: ProbeWindow,
        /** For the `adapter_found` event: when the search was asked for (elapsed realtime) and what kind it was. */
        val startedAtMs: Long,
        windowMs: Long,
        manual: Boolean,
    ) {
        /** The longest window asked for so far, and whether any start was manual: a later start may extend the search. */
        @Volatile var windowMs = windowMs
        @Volatile var manual = manual
        lateinit var job: Job
        /** For the `session_ended` event: the stop that ended the post-trip watch, and how the last recorder ended. */
        @Volatile var watchEnded = false
        @Volatile var recorderReason: String? = null
        @Volatile var phase = Phase.PROBING
        /** Set by PAUSE / STOP (or an error) before cancelling; the reason any open trip is ended with. */
        @Volatile var endReason: String? = null
        @Volatile var cancelling = false
        /** Set when the job starts unwinding; a START after that gets a new session. */
        @Volatile var done = false
        /** START_NOW during probing: attempt now instead of waiting for the next interval. */
        val kick = Channel<Unit>(Channel.CONFLATED)
        /** The session had a link to the adapter at some point (feeds the quiet hour / back-off). */
        @Volatile var connected = false
        /** Some connection of the session recorded a trip (a post-trip watch counts). */
        @Volatile var hadTrip = false
        /** The link dropped mid-trip and the reconnect window passed: the trip was closed as lost. */
        @Volatile var linkLost = false
        /** A trip is open in the database (set when it starts, cleared when it ends; a link loss leaves it open). */
        @Volatile var tripOpen = false
        /** Writes a `learning_marker` on the open trip (false when none is open); set while the session's sink lives. */
        @Volatile var marker: ((String) -> Boolean)? = null
        /** The post-trip-watch stop and a trip start: whichever comes first wins (never a trip opened and closed at once). */
        val watchEnd = WatchEndGate()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private val store by lazy { RoomTripStore.get(this) }

    // Main thread only.
    private var session: Session? = null
    private var lastStartId = 0
    private var destroyed = false
    /** Elapsed-realtime ms when a session ended with a lost link, for the follow-up search's note; main thread only. */
    private var adapterLostAtMs: Long? = null
    /** Foreground service type mask in effect, or null while not in the foreground. */
    private var foregroundMask: Int? = null

    @Volatile private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var lastNotified: NotificationContent? = null
    @Volatile private var lastNotifiedAt = 0L

    private lateinit var tapIntent: PendingIntent
    private lateinit var startNowIntent: PendingIntent
    private lateinit var pauseIntent: PendingIntent
    private lateinit var stopSearchIntent: PendingIntent

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL_ID, "Trip logging", NotificationManager.IMPORTANCE_LOW))
        Notifications.ensureChannels(this)
        com.fitlogger.app.auto.clearCarIfAdapter(this) // never trust a car address that is the adapter
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        tapIntent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        startNowIntent = PendingIntent.getForegroundService(
            this, 1, Intent(this, TripService::class.java).setAction(ACTION_START_NOW), flags,
        )
        pauseIntent = PendingIntent.getForegroundService(
            this, 2, Intent(this, TripService::class.java).setAction(ACTION_PAUSE), flags,
        )
        stopSearchIntent = PendingIntent.getForegroundService(
            this, 3,
            Intent(this, TripService::class.java).setAction(ACTION_STOP).putExtra(EXTRA_ONLY_IF_PROBING, true),
            flags,
        )
        val paused = autoPrefs().getBoolean(PREF_PAUSED, false)
        _status.update { it.copy(paused = paused) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        // Sent with startService from the open app (never startForegroundService): no foreground promise to keep, and
        // the notification is left as it is.
        if (intent?.action == ACTION_MARK) {
            mark(intent.getStringExtra(EXTRA_MARK_DETAIL))
            if (session == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        // startForegroundService promised a startForeground call: make it before anything can return early.
        val foreground = enterForeground()
        when (intent?.action) {
            ACTION_PROBE -> if (foreground) {
                start(intent.getLongExtra(EXTRA_WINDOW_MS, 0), intent.getLongExtra(EXTRA_INTERVAL_MS, DEFAULT_INTERVAL_MS))
            }
            ACTION_START_NOW -> if (foreground) start(MANUAL_WINDOW_MS, MANUAL_INTERVAL_MS, manual = true)
            ACTION_PAUSE -> pause()
            ACTION_RESUME -> resume()
            ACTION_STOP -> stop(
                intent.getBooleanExtra(EXTRA_ONLY_IF_PROBING, false),
                intent.getBooleanExtra(EXTRA_ONLY_IF_WAITING, false),
            )
        }
        if (session == null) {
            if (_status.value.paused && intent?.action == ACTION_PAUSE) showFinalNotification("Paused") else removeNotification()
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    // ---- commands (main thread) ----

    /** [manual]: a manual Start, which attempts at once and begins a fresh fast phase in a running probe window. */
    private fun start(windowMs: Long, intervalMs: Long, manual: Boolean = false) {
        // A damaged database (or a restore swap) refuses every use in this process: no session, no crash, no restart.
        FitDatabase.unusableReason()?.let { refuseUnusableDatabase(it); return }
        clearPause()
        if (CaptureService.status.value.let { it != null && it !is CaptureStatus.Ended }) {
            setError("diagnostic capture is running")
            return
        }
        if (ScanService.isRunning()) {
            setError("Honda scan is running")
            return
        }
        val now = SystemClock.elapsedRealtime()
        val current = session
        if (current != null && !current.cancelling && !current.done) {
            when (current.phase) {
                Phase.PROBING -> if (current.window.extend(now, windowMs, intervalMs, restartFastPhase = manual)) {
                    current.windowMs = maxOf(current.windowMs, windowMs)
                    if (manual) current.manual = true
                    if (manual) current.kick.trySend(Unit)
                    return
                }
                // Connected (or reconnecting): already doing what a start asks for.
                Phase.CONNECTED, Phase.RECONNECTING -> return
            }
            // The probe window closed just now: this start gets a session of its own.
        }
        val run = currentRun.incrementAndGet()
        val s = Session(run, ProbeWindow(now, windowMs, intervalMs), now, windowMs, manual)
        session = s
        // The follow-up search right after a lost link says so (until it connects); any other start clears it.
        val lostAt = adapterLostAtMs
        adapterLostAtMs = null
        val lostNote = if (lostAt != null && now - lostAt <= ADAPTER_LOST_NOTE_MS) ADAPTER_LOST_NOTE else null
        _status.update { it.copy(recorder = null, probing = true, lastError = lostNote, attempt = 0, attemptError = null) }
        notifyState()
        val previous = lastJob
        s.job = scope.launch { runSession(s, previous) }
        lastJob = s.job
        s.job.invokeOnCompletion { main.post { onSessionFinished(s) } }
    }

    private fun pause() {
        val now = System.currentTimeMillis()
        autoPrefs().edit().putBoolean(PREF_PAUSED, true).putLong(PREF_PAUSED_AT_MS, now).apply()
        _status.update { it.copy(paused = true) }
        val s = session
        if (s != null) {
            s.endReason = PAUSED
            s.cancelling = true
            s.job.cancel()
        } else {
            writeEvent(TripEvent(now, PAUSED, ""))
        }
    }

    private fun resume() {
        clearPause()
        notifyState()
    }

    private fun clearPause() {
        val prefs = autoPrefs()
        if (!prefs.getBoolean(PREF_PAUSED, false)) return
        prefs.edit().remove(PREF_PAUSED).remove(PREF_PAUSED_AT_MS).apply()
        _status.update { it.copy(paused = false) }
        writeEvent(TripEvent(System.currentTimeMillis(), "resumed", ""))
    }

    /** Until when (elapsedRealtime) a Learning test counts as running: see [mark]. Read on the recorder's thread. */
    @Volatile private var learningTestUntil = 0L

    /**
     * Guided test marker: written as a `learning_marker` event on the open trip, in the order the marks arrive. Refused
     * (counted in [ServiceState.markRefusals], nothing written) when no trip is open.
     */
    private fun mark(detail: String?) {
        if (detail.isNullOrBlank()) return
        // A Learning test is running: read the dashboard's blocks often until no marker has come for two minutes.
        learningTestUntil = SystemClock.elapsedRealtime() + LEARNING_TEST_BOOST_MS
        val writer = session?.marker ?: return refuseMark(detail)
        scope.launch(markDispatcher) {
            val written = try {
                writer(detail)
            } catch (e: Exception) {
                Log.e(TAG, "learning marker not written", e)
                false
            }
            if (!written) refuseMark(detail)
        }
    }

    private fun refuseMark(detail: String) {
        Log.w(TAG, "learning marker refused (no open trip): $detail")
        _status.update { it.copy(markRefusals = it.markRefusals + 1) }
    }

    private fun stop(onlyIfProbing: Boolean, onlyIfWaiting: Boolean) {
        val s = session ?: return
        if (onlyIfProbing && s.phase != Phase.PROBING) return
        // The recorder (on IO) may be opening a trip right now: the gate lets only one of the two happen.
        if (onlyIfWaiting && !(shouldStopForWatchEnd(_status.value.recorder, s.tripOpen) && s.watchEnd.tryEndWatch())) return
        if (onlyIfWaiting && s.endReason == null) s.watchEnded = true
        if (s.endReason == null) s.endReason = STOPPED
        s.cancelling = true
        s.job.cancel()
    }

    private fun onSessionFinished(s: Session) {
        if (destroyed || session !== s) return // superseded by a newer START, or the instance is gone
        session = null
        if (s.linkLost) adapterLostAtMs = SystemClock.elapsedRealtime()
        // Before stopSelf: the follow-up search (after a lost link) is a start queued behind lastStartId, so it keeps the service.
        val followUp = reportIdle(s)
        // A follow-up search keeps the foreground notification: removing it would drop the service from the foreground
        // and the queued start would re-enter it with masks recomputed from the background (possibly without location).
        // Refused or not asked for: the notification goes as before.
        if (!followUp) {
            if (s.endReason == PAUSED) showFinalNotification("Paused") else removeNotification()
        }
        // Only stops when no command arrived after the last one handled; a queued START keeps the service.
        stopSelf(lastStartId)
    }

    /** Tells the policy how the session went, then re-arms the charging start if the phone is not charging. */
    private fun reportIdle(s: Session): Boolean {
        val followUp = runCatching {
            AutoStartState.onIdle(applicationContext, s.connected, s.hadTrip, s.linkLost && !destroyed && s.endReason == null)
        }.getOrDefault(false)
        runCatching { noteNotChargingIfUnplugged(applicationContext) }
        return followUp
    }

    // ---- session (IO) ----

    /** Records a start refused because the database may not be used (shown on the Live screen like other refusals). */
    private fun refuseUnusableDatabase(reason: String, run: Long? = null) {
        setError(reason, run)
        runCatching { AutoStartState.recordBlocked(applicationContext, "database unusable: $reason") }
    }

    private suspend fun runSession(s: Session, previous: Job?) {
        // The first use in a fresh process opens the database, which can refuse (a damaged file still in place).
        val st = try {
            store
        } catch (e: Exception) {
            Log.w(TAG, "session refused: database unusable", e)
            refuseUnusableDatabase(e.message ?: "database unusable", s.run)
            return
        }
        var wall = newWallClock()
        val warnings = WarningService(st)
        val sink = RoomRecordSink(st, { wall.now() }, { ZoneId.systemDefault() }, appVersion(), onTripClosed = { id, endMs ->
            enqueueWeatherNow(applicationContext) // derived data on Wi-Fi: never affects the closed trip (fails quietly)
            try {
                Notifications.afterTrip(applicationContext, id, warnings.afterTrip(id, endMs))
            } catch (e: Exception) {
                Log.e(TAG, "after-trip warnings failed for trip $id", e)
            }
        })
        val recSink = ServiceSink(sink, s) { tripId, tMs -> checkStorage(st, tripId, tMs) }
        // Stamped on the current connection's wall clock, like the recorder's own events.
        s.marker = { detail -> sink.eventOnOpenTrip(TripEvent(wall.now(), LEARNING_MARKER, detail)) }
        // Fixes are stamped on the same wall clock as the OBD samples (read at each fix: it is renewed per connection).
        val gps = GpsSampler(this, { wall.now() }, { sink.gpsSamples(it) }) { logGpsError(sink, wall.now(), it) }
        // Phone readings, on the same wall clock; the sink drops them while no trip is open.
        val phone = PhoneSensors(this, { wall.now() }, { sink.phoneSamples(it) }) {
            logGpsError(sink, wall.now(), it, PHONE_SENSOR_ERROR)
        }
        var transport: BluetoothSppTransport? = null
        var carriedStats: List<PollStat> = emptyList()
        // Per session, keyed by trip: a reconnect that continues a trip must not raise its alerts again.
        val liveWarnings = LiveWarnings(st)
        var holdsWakeLock = false
        try {
            // A stopped session may still be unwinding (BluetoothSocket.connect is not cancellable); never overlap it.
            previous?.join()
            acquireWakeLock()
            holdsWakeLock = true
            closeInterruptedOnce()
            val device = adapterDevice(s) ?: return
            var t: BluetoothSppTransport = probe(s, device) ?: run {
                setError("adapter not found", s.run)
                return
            }
            runCatching {
                val detail = adapterFoundDetail(_status.value.attempt, SystemClock.elapsedRealtime() - s.startedAtMs, s.windowMs, s.manual)
                sink.event(TripEvent(wall.now(), ADAPTER_FOUND, detail))
            }
            while (true) {
                transport = t
                s.phase = Phase.CONNECTED
                s.connected = true
                publish(s.run) { if (it.lastError == ADAPTER_LOST_NOTE) it.copy(lastError = null) else it }
                runCatching { AutoStartState.onConnected(applicationContext) }
                wall = newWallClock()
                acquireWakeLock() // renews the timeout for each connection
                val ended = runConnection(s, t, recSink, sink, gps, phone, wall, liveWarnings)
                t.close()
                transport = null
                carriedStats = ended?.stats.orEmpty()
                s.recorderReason = ended?.reason
                if ((ended?.tripsThisConnection ?: 0) > 0) s.hadTrip = true
                if (ended?.reason != LINK_LOST || sink.openTripStartMs() == null) break
                val lossMs = wall.now()
                val tripId = sink.openTripId()
                sink.event(TripEvent(lossMs, LINK_LOST, "retrying for ${RECONNECT_WINDOW_MS / 1000} s"))
                s.phase = Phase.RECONNECTING
                publish(s.run) { it.copy(probing = true) }
                t = reconnect(s, device) ?: run {
                    val endMs = tripId?.let { store.lastSampleMs(it) } ?: lossMs
                    sink.tripEnded(endMs, LINK_LOST, carriedStats)
                    s.linkLost = true
                    null
                } ?: break
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (s.endReason == null) s.endReason = "error"
            setError("error: ${e.message ?: e.javaClass.simpleName}", s.run)
        } finally {
            s.done = true
            s.marker = null
            withContext(NonCancellable) {
                runCatching { gps.stop() }
                runCatching { phone.stop() }
                runCatching { transport?.close() }
                val reason = s.endReason ?: STOPPED
                runCatching {
                    if (reason == PAUSED) recSink.logPaused(wall.now())
                    // E.g. cancelled while waiting for the engine after a reconnect: the recorder left the trip open.
                    if (sink.openTripStartMs() != null) sink.tripEnded(wall.now(), reason, carriedStats)
                }
                // After any open trip is closed, so the event belongs to no trip. Only for sessions that had a link.
                if (s.connected) runCatching {
                    sink.event(TripEvent(wall.now(), SESSION_ENDED, sessionEndDetail(s.endReason, s.watchEnded, s.recorderReason, s.hadTrip)))
                }
                runCatching { sink.close() }
                if (holdsWakeLock) releaseWakeLock() // not while a previous session it waited for still runs
                publish(s.run) {
                    val r = it.recorder
                    it.copy(
                        probing = false,
                        recorder = if (r == null || r is RecorderStatus.Ended) r else RecorderStatus.Ended(reason),
                        // The follow-up search is over (timeout or cancelled): its note must not outlive it.
                        lastError = if (it.lastError == ADAPTER_LOST_NOTE) null else it.lastError,
                    )
                }
            }
        }
    }

    /**
     * Low-storage warning for the trip just started, on its own IO coroutine: the recorder never waits for it. Called
     * once per trip (a reconnect continues the trip without starting it again).
     */
    private fun checkStorage(st: RoomTripStore, tripId: Long, tMs: Long) {
        val app = applicationContext
        eventScope.launch {
            warnIfStorageLow(
                tMs,
                { phoneStorage(app) },
                { level, message -> Notifications.lowStorage(app, level == StorageLevel.CRITICAL, message) },
                { st.insertEvent(tripId, it) },
            )
        }
    }

    /**
     * Writes a `gps_error` (or [type], e.g. `phone_sensor_error`) event off the sensor thread (a database write may wait
     * on the sink's lock); failures here are swallowed so a GPS or phone sensor problem can never take the service down.
     * Rate-limited by [GpsSampler] / [PhoneSensors] (rare), so a short-lived thread per event is enough.
     */
    private fun logGpsError(sink: RoomRecordSink, tMs: Long, t: Throwable, type: String = "gps_error") {
        val detail = "${t.javaClass.name}: ${t.message ?: ""}".trim()
        runCatching {
            Thread({ runCatching { sink.event(TripEvent(tMs, type, detail)) } }, "$type-log").start()
        }
    }

    /** Runs one recorder over [t] until its flow completes; returns its Ended status (null if it had none). */
    private suspend fun runConnection(
        s: Session,
        t: BluetoothSppTransport,
        recSink: ServiceSink,
        sink: RoomRecordSink,
        gps: GpsSampler,
        phone: PhoneSensors,
        wall: WallClock,
        liveWarnings: LiveWarnings,
    ): RecorderStatus.Ended? = coroutineScope {
        val ticker = launch {
            while (isActive) {
                delay(FLUSH_TICK_MS)
                sink.flushIfDue()
            }
        }
        val transcript = openTranscript(wall) ?: NoTranscript
        var ended: RecorderStatus.Ended? = null
        var gpsOn = false
        try {
            // Read once per connection: a change in Settings applies from the next connection.
            val config = RecorderConfig(
                learning = Prefs.hondaLearning(this@TripService),
                crankWatch = Prefs.crankWatch(this@TripService),
                quickReplies = Prefs.quickReplies(this@TripService),
                clusterBoost = { SystemClock.elapsedRealtime() < learningTestUntil },
            )
            val phoneOn = Prefs.phoneSensors(this@TripService)
            TripRecorder.run(
                t, recSink, transcript, wall::now, store.lastDistanceSinceClearKm(), config, PrefsBlockClassStore(this@TripService), liveKeeper,
            ).collect { st ->
                if (st is RecorderStatus.Recording) {
                    if (!gpsOn) {
                        // A new trip (or a continued one) on this connection: renew the wake lock's 10 h timeout.
                        acquireWakeLock()
                        // GpsSampler counts itself started even when permission was missing: restart it each trip.
                        gps.stop()
                        gps.start()
                        if (phoneOn) phone.start()
                        gpsOn = true
                    }
                } else if (gpsOn) {
                    gps.stop()
                    phone.stop()
                    gpsOn = false
                }
                if (st is RecorderStatus.Ended) ended = st
                val alertLine = if (st is RecorderStatus.Recording) liveAlertLine(liveWarnings, sink, st, wall.now()) else null
                publish(s.run) { it.copy(recorder = st, probing = false, liveAlert = alertLine) }
            }
        } finally {
            ticker.cancel()
            gps.stop()
            phone.stop()
            runCatching { transcript.close() }
        }
        ended
    }

    /**
     * Evaluates the live alerts for this reading, posts each new one and returns the text of the alerts raised on the
     * trip so far (null when none). Failures are logged: an alert problem must never stop the recording.
     */
    private fun liveAlertLine(live: LiveWarnings, sink: RoomRecordSink, st: RecorderStatus.Recording, nowMs: Long): String? {
        try {
            val tripId = sink.openTripId() ?: return null
            for (w in live.onRecording(tripId, st.latest, nowMs)) Notifications.liveAlert(applicationContext, tripId, w)
            return live.active.takeIf { it.isNotEmpty() }?.joinToString(" | ") { com.fitlogger.app.warn.liveAlertText(it) }
        } catch (e: Exception) {
            Log.e(TAG, "live alerts failed", e)
            return null
        }
    }

    /** Looks for the adapter within the session's probe window (a manual Start kicks an attempt at once). */
    private suspend fun probe(s: Session, device: BluetoothDevice): BluetoothSppTransport? =
        attempts(s, device, s.window, firstNow = true, kick = s.kick)

    /** After a link loss: an attempt 1 s after the previous one ended, for 30 s. */
    private suspend fun reconnect(s: Session, device: BluetoothDevice): BluetoothSppTransport? {
        val window = ProbeWindow(SystemClock.elapsedRealtime(), RECONNECT_WINDOW_MS, RECONNECT_INTERVAL_MS)
        return attempts(s, device, window, firstNow = false, kick = null)
    }

    /**
     * Connection attempts as [window] schedules them, one at a time (an attempt can take seconds: the next one waits
     * for it to end), until one connects (returned) or the window closes (null). Publishes the attempt count of this
     * window and the reason the last one failed. [firstNow]: the first attempt starts at once, else after one gap.
     */
    private suspend fun attempts(
        s: Session,
        device: BluetoothDevice,
        window: ProbeWindow,
        firstNow: Boolean,
        kick: Channel<Unit>?,
    ): BluetoothSppTransport? {
        publish(s.run) { it.copy(attempt = 0, attemptError = null) }
        var lastEnd: Long? = if (firstNow) null else SystemClock.elapsedRealtime()
        var n = 0
        while (true) {
            if (lastEnd != null) {
                val wait = window.nextDelay(SystemClock.elapsedRealtime(), lastEnd) ?: return null
                if (wait > 0) {
                    if (kick != null) withTimeoutOrNull(wait) { kick.receive() } else delay(wait)
                }
            }
            n++
            publish(s.run) { it.copy(attempt = n) }
            val result = tryConnect(device)
            lastEnd = SystemClock.elapsedRealtime()
            publish(s.run) { it.copy(attemptError = result.exceptionOrNull()?.let(::attemptFailureReason)) }
            result.getOrNull()?.let { return it }
        }
    }

    /**
     * One attempt: a single round over the socket methods, the one that last connected first. Remembers the method
     * that connected. Failure carries the IOException / SecurityException; cancellation is rethrown.
     */
    private suspend fun tryConnect(device: BluetoothDevice): Result<BluetoothSppTransport> {
        val t = BluetoothSppTransport(device, applicationContext)
        return try {
            t.connect(rounds = 1, preferred = lastSocketMethod())
            t.connectedMethod?.let { rememberSocketMethod(it) }
            Result.success(t)
        } catch (e: CancellationException) {
            t.close()
            throw e
        } catch (e: IOException) {
            t.close()
            Result.failure(e)
        } catch (e: SecurityException) {
            t.close()
            Result.failure(e)
        }
    }

    private fun lastSocketMethod(): SocketMethod? {
        val name = Prefs.adapter(this).getString(Prefs.KEY_LAST_SOCKET_METHOD, null) ?: return null
        return SocketMethod.entries.firstOrNull { it.name == name }
    }

    private fun rememberSocketMethod(m: SocketMethod) {
        val prefs = Prefs.adapter(this)
        if (prefs.getString(Prefs.KEY_LAST_SOCKET_METHOD, null) != m.name) {
            prefs.edit().putString(Prefs.KEY_LAST_SOCKET_METHOD, m.name).apply()
        }
    }

    private fun adapterDevice(s: Session): BluetoothDevice? {
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            setError("Bluetooth permission not granted", s.run)
            return null
        }
        val address = getSharedPreferences(ADAPTER_PREFS, Context.MODE_PRIVATE).getString(PREF_DEVICE, null)
        if (address == null) {
            setError("no adapter selected", s.run)
            return null
        }
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null) {
            setError("Bluetooth unavailable", s.run)
            return null
        }
        return try {
            adapter.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) {
            setError("invalid adapter address", s.run)
            null
        }
    }

    private fun closeInterruptedOnce() {
        synchronized(interruptedClosed) {
            if (interruptedClosed.get()) return
            // Once per process even if a trip could not be closed: a bad old trip must never stop new logging.
            interruptedClosed.set(true)
            try {
                TripCloser.closeInterrupted(store) { id, e -> Log.e(TAG, "could not fully close interrupted trip $id", e) }
            } catch (e: Exception) {
                Log.e(TAG, "closing interrupted trips failed", e)
            }
        }
    }

    /** Discovery and length-learning transcript of one connection, in `filesDir/trips/transcripts/`. */
    private fun openTranscript(wall: WallClock): TranscriptSink? = runCatching {
        val dir = File(filesDir, "trips/transcripts").apply { mkdirs() }
        val name = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(wall.now())) + ".jsonl"
        JsonlTranscriptSink(File(dir, name), clock = wall::now)
    }.getOrNull()

    private fun newWallClock() =
        WallClock(System.currentTimeMillis(), SystemClock.elapsedRealtime(), SystemClock::elapsedRealtime)

    private fun appVersion(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName
    }.getOrNull() ?: "?"

    private fun writeEvent(e: TripEvent) {
        val st = runCatching { store }.getOrNull() ?: return // database unusable in this process
        eventScope.launch { runCatching { st.insertEvent(null, e) } }
    }

    // ---- status and notification ----

    private fun publish(run: Long, change: (ServiceState) -> ServiceState) {
        if (currentRun.get() != run) return // a superseded session must not touch shared status or the notification
        _status.update(change)
        notifyState()
    }

    private fun setError(reason: String, run: Long? = null) {
        if (run != null && currentRun.get() != run) return
        _status.update { it.copy(lastError = reason) }
    }

    private fun notifyState() {
        if (destroyed) return
        val content = notificationContent(_status.value, System.currentTimeMillis())
        val now = SystemClock.elapsedRealtime()
        val last = lastNotified
        if (content == last) return
        // Recording text changes every second; only the connected/not change (the action button) is urgent.
        if (last != null && last.action == content.action && now - lastNotifiedAt < NOTIFY_MIN_GAP_MS) return
        lastNotified = content
        lastNotifiedAt = now
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(content, ongoing = true))
        }
    }

    private fun buildNotification(content: NotificationContent, ongoing: Boolean): Notification {
        val action = when (content.action) {
            NotificationAction.PAUSE -> Notification.Action.Builder(null, "Pause logging", pauseIntent).build()
            NotificationAction.STOP_SEARCHING -> Notification.Action.Builder(null, "Stop searching", stopSearchIntent).build()
            NotificationAction.START_NOW -> Notification.Action.Builder(null, "Start logging now", startNowIntent).build()
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Fit Logger")
            .setContentText(content.text)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setContentIntent(tapIntent)
            .addAction(action)
            .build()
    }

    /**
     * startForeground with connectedDevice, plus location when fine location is granted. While already in the
     * foreground it re-asserts the mask that worked and never narrows it (a failure keeps the running state).
     * False if the service could not enter the foreground.
     */
    private fun enterForeground(): Boolean {
        val content = notificationContent(_status.value, System.currentTimeMillis())
        val n = buildNotification(content, ongoing = true)
        val fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val current = foregroundMask
        var error: Exception? = null
        for (mask in foregroundMasksToTry(current, fine, BT_TYPE, LOCATION_TYPE)) {
            try {
                startForeground(NOTIFICATION_ID, n, mask)
                foregroundMask = mask
                lastNotified = content
                return true
            } catch (e: Exception) {
                // E.g. started from the background without background location: try the next (narrower) mask.
                error = e
            }
        }
        if (current != null) return true // still in the foreground with the mask it had
        // SecurityException (missing permission) or ForegroundServiceStartNotAllowedException.
        setError("foreground start not allowed: ${error?.message ?: error?.javaClass?.simpleName}")
        return false
    }

    private fun removeNotification() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        foregroundMask = null
        runCatching { getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID) }
        lastNotified = null
    }

    /** Leaves a non-ongoing notice (with "Start logging now") after the service stops. */
    private fun showFinalNotification(text: String) {
        runCatching { stopForeground(STOP_FOREGROUND_DETACH) }
        foregroundMask = null
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(NotificationContent(text, connected = false), ongoing = false))
        }
        lastNotified = null
    }

    // ---- wake lock ----

    private fun acquireWakeLock() {
        synchronized(this) {
            val wl = wakeLock ?: getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fitlogger:trip")
                .apply { setReferenceCounted(false) }
                .also { wakeLock = it }
            wl.acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        synchronized(this) {
            // Not reference counted: releasing twice (job end and onDestroy) is harmless.
            wakeLock?.let { if (it.isHeld) it.release() }
        }
    }

    override fun onDestroy() {
        destroyed = true
        session?.let {
            if (it.endReason == null) it.endReason = STOPPED
            it.job.cancel()
            reportIdle(it)
        }
        session = null
        scope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun autoPrefs() = getSharedPreferences(AUTO_PREFS, Context.MODE_PRIVATE)

    /**
     * The recorder ends a trip as `stopped` when it is cancelled; for a pause that becomes `paused`, preceded by the
     * `paused` event (so the event belongs to the trip). A trip start that lost to the watch-end stop
     * ([WatchEndGate]) opens nothing: it cancels the recorder, and the session ends as the watch-end asked.
     */
    private class ServiceSink(
        private val inner: RoomRecordSink,
        private val s: Session,
        /** Called with each new trip's id and start time; must return at once (it runs on the recorder's thread). */
        private val onTripStarted: (tripId: Long, tMs: Long) -> Unit,
    ) : RecordSink by inner {
        private var pausedLogged = false

        override fun tripStarted(tMs: Long, report: DiscoveryReport) {
            if (!s.watchEnd.tryStartTrip()) throw CancellationException("post-trip watch ended before the trip started")
            s.tripOpen = true
            s.hadTrip = true
            inner.tripStarted(tMs, report)
            inner.openTripId()?.let { runCatching { onTripStarted(it, tMs) } }
        }

        override fun tripEnded(tMs: Long, reason: String, stats: List<PollStat>) {
            s.tripOpen = false
            val r = if (reason == STOPPED) s.endReason ?: reason else reason
            if (r == PAUSED) logPaused(tMs)
            try {
                inner.tripEnded(tMs, r, stats)
            } finally {
                s.watchEnd.tripEnded() // closed: the watch that follows may be ended again
            }
        }

        @Synchronized
        fun logPaused(tMs: Long) {
            if (pausedLogged) return
            pausedLogged = true
            inner.event(TripEvent(tMs, PAUSED, ""))
        }
    }

    private object NoTranscript : TranscriptSink {
        override fun record(e: TranscriptEntry) = Unit
        override fun flush() = Unit
        override fun close() = Unit
    }

    companion object {
        /**
         * Extras [EXTRA_WINDOW_MS], [EXTRA_INTERVAL_MS]: attempt until connected or the window passes, 1 s after the
         * previous attempt for the window's first 3 min ([FAST_PHASE_MS]), then at the interval. Window 0 = one attempt.
         */
        const val ACTION_PROBE = "com.fitlogger.app.action.PROBE"
        /** Manual start: connect now, probing for 10 min (every 1 s for the first 3 min, then at 20 s). */
        const val ACTION_START_NOW = "com.fitlogger.app.action.START_NOW"
        const val ACTION_PAUSE = "com.fitlogger.app.action.PAUSE"
        const val ACTION_RESUME = "com.fitlogger.app.action.RESUME"
        /** Ends the session (an open trip ends as `stopped`). With [EXTRA_ONLY_IF_PROBING] true, only while not connected. */
        const val ACTION_STOP = "com.fitlogger.app.action.STOP"
        /**
         * Guided test: writes a `learning_marker` event with detail [EXTRA_MARK_DETAIL] on the open trip; refused (and
         * counted in [ServiceState.markRefusals]) with no trip open. Send with startService, never startForegroundService.
         */
        const val ACTION_MARK = "com.fitlogger.app.action.MARK"
        const val EXTRA_MARK_DETAIL = "markDetail"
        const val EXTRA_WINDOW_MS = "windowMs"
        const val EXTRA_INTERVAL_MS = "intervalMs"
        const val EXTRA_ONLY_IF_PROBING = "onlyIfProbing"
        /** With [ACTION_STOP]: only while the recorder waits for the engine with no trip open (ends the post-trip watch). */
        const val EXTRA_ONLY_IF_WAITING = "onlyIfWaiting"

        /**
         * SharedPreferences shared with the auto-start policy: [PREF_PAUSED] and [PREF_PAUSED_AT_MS] (epoch ms) are the
         * one pause state. This service sets them on PAUSE and clears them on START / PROBE / RESUME; the policy
         * ([AutoStartState]) reads them and clears them when its own rules end a pause.
         */
        const val AUTO_PREFS = "auto"
        const val PREF_PAUSED = "paused"
        const val PREF_PAUSED_AT_MS = "paused_at_ms"

        // Same file and key MainActivity stores the chosen adapter under.
        internal const val ADAPTER_PREFS = "fitlogger"
        internal const val PREF_DEVICE = "device_address"

        private const val TAG = "TripService"
        private const val PAUSED = "paused"
        private const val STOPPED = "stopped"
        private const val LINK_LOST = "link_lost"
        private const val ADAPTER_FOUND = "adapter_found"
        private const val SESSION_ENDED = "session_ended"
        private const val LEARNING_MARKER = "learning_marker"
        /** Longer than the longest Learning test step (60 s), so the boost holds from one marker to the next. */
        private const val LEARNING_TEST_BOOST_MS = 120_000L
        private const val PHONE_SENSOR_ERROR = "phone_sensor_error"
        private const val MANUAL_WINDOW_MS = 10 * 60_000L
        private const val MANUAL_INTERVAL_MS = 20_000L
        private const val DEFAULT_INTERVAL_MS = 20_000L
        private const val RECONNECT_WINDOW_MS = 30_000L
        private const val RECONNECT_INTERVAL_MS = 1_000L
        private const val FLUSH_TICK_MS = 500L
        private const val NOTIFY_MIN_GAP_MS = 5_000L
        private const val WAKE_LOCK_TIMEOUT_MS = 10 * 60 * 60 * 1000L
        private const val BT_TYPE = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        private const val LOCATION_TYPE = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        private const val CHANNEL_ID = "trip"
        private const val NOTIFICATION_ID = 2

        private val currentRun = AtomicLong(0)
        @Volatile private var lastJob: Job? = null
        private val interruptedClosed = AtomicBoolean(false)
        /** Fire-and-forget event writes that must outlive the service instance (pause / resume with no session). */
        private val eventScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        /** One marker write at a time, in arrival order (start / end pairs must not swap). */
        private val markDispatcher = Dispatchers.IO.limitedParallelism(1)

        /** Live trip totals for the Dashboard; one per process so a reconnect inside the same trip keeps them. */
        private val liveKeeper = com.fitlogger.obd.record.LiveTotalsKeeper()

        private val _status = MutableStateFlow(ServiceState())
        val status: StateFlow<ServiceState> = _status.asStateFlow()

        /** True when no session runs in this process (not probing, no active connection). */
        internal fun isIdle(): Boolean {
            val st = _status.value
            val r = st.recorder
            return !st.probing && (r == null || r is RecorderStatus.Ended)
        }

        /** Re-reads the persisted pause into [status] after the auto-start policy changed it. */
        internal fun reloadPaused(context: Context) {
            val paused = context.getSharedPreferences(AUTO_PREFS, Context.MODE_PRIVATE).getBoolean(PREF_PAUSED, false)
            _status.update { it.copy(paused = paused) }
        }
    }
}
