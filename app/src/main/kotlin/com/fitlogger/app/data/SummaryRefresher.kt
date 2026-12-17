package com.fitlogger.app.data

import com.fitlogger.obd.record.TripSummarizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Recalculates the stored summaries of closed trips written by an older [TripSummarizer.VERSION], one trip at a time,
 * so old trips gain the decoded channels. Only the summary row is replaced. A trip that fails keeps its old summary.
 * Interrupting it (cancelling) is safe: the next run picks up the trips still on the old version.
 */
class SummaryRefresher(
    private val store: TripStore,
    private val onEvent: (tripId: Long, detail: String) -> Unit,
    private val _progress: MutableStateFlow<Pair<Int, Int>?> = MutableStateFlow(null),
) {

    /** (done, total) while running, null when idle. */
    val progress: StateFlow<Pair<Int, Int>?> = _progress

    private val lock = Any()
    private var running = false

    /** Does nothing when a run is already in progress. */
    suspend fun run() {
        synchronized(lock) {
            if (running) return
            running = true
        }
        try {
            withContext(Dispatchers.IO) {
                val ids = store.tripsNeedingSummary(TripSummarizer.VERSION)
                if (ids.isEmpty()) return@withContext
                _progress.value = 0 to ids.size
                for ((i, id) in ids.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    refresh(id)
                    _progress.value = (i + 1) to ids.size
                }
            }
        } finally {
            _progress.value = null
            synchronized(lock) { running = false }
        }
    }

    private fun refresh(id: Long) {
        try {
            val startMs = checkNotNull(store.tripStartMs(id)) { "no start" }
            val endMs = checkNotNull(store.tripEndMs(id)) { "trip is open" }
            val reason = store.closeReason(id) ?: TripCloser.REASON
            val summary = TripSummarizer.summarize(startMs, endMs, store.samples(id), store.once(id), store.events(id), reason)
            store.replaceSummary(id, summary)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onEvent(id, "summary_refresh_failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    companion object {
        private const val TAG = "SummaryRefresher"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val _sharedProgress = MutableStateFlow<Pair<Int, Int>?>(null)
        private val active = java.util.concurrent.atomic.AtomicBoolean(false)

        /** Process-wide progress of the app-start refresh; needs no store, so observing it never touches the database. */
        val sharedProgress: StateFlow<Pair<Int, Int>?> = _sharedProgress

        /** Stores a failure as an event on the trip. Never throws; a write that fails is logged. */
        internal fun recordFailure(store: TripStore, tripId: Long, detail: String, nowMs: Long) {
            try {
                store.insertEvent(tripId, com.fitlogger.obd.record.TripEvent(nowMs, "summary_refresh_failed", detail))
            } catch (e: Exception) {
                android.util.Log.w(TAG, "could not record refresh failure for trip $tripId", e)
            }
        }

        /**
         * Starts one refresh on an application-lifetime scope; ignored while one is running. The store is fetched fresh
         * for each run (a restore or a damaged-database set-aside replaces it), and an unusable database is logged and skipped.
         */
        fun start(context: android.content.Context) {
            if (!active.compareAndSet(false, true)) return
            scope.launch {
                try {
                    val store = RoomTripStore.get(context)
                    val r = SummaryRefresher(store, { id, d -> recordFailure(store, id, d, System.currentTimeMillis()) }, _sharedProgress)
                    r.run()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "summary refresh skipped", e)
                } finally {
                    active.set(false)
                }
            }
        }
    }
}
