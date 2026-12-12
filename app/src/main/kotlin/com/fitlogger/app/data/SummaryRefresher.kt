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
) {
    private val _progress = MutableStateFlow<Pair<Int, Int>?>(null)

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
            runCatching { onEvent(id, "summary_refresh_failed: ${e.message ?: e.javaClass.simpleName}") }
        }
    }

    companion object {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        @Volatile private var instance: SummaryRefresher? = null

        /** The process-wide refresher (its [progress] is what the Trips screen shows). */
        fun get(context: android.content.Context): SummaryRefresher {
            val store = RoomTripStore.get(context)
            return instance ?: synchronized(this) {
                instance ?: SummaryRefresher(store) { id, detail ->
                    store.insertEvent(id, com.fitlogger.obd.record.TripEvent(System.currentTimeMillis(), "summary_refresh_failed", detail.substringAfter(": ")))
                }.also { instance = it }
            }
        }

        /** Starts the process-wide refresher on an application-lifetime scope; ignored while it is already running. */
        fun start(context: android.content.Context) {
            val r = try { get(context) } catch (e: Exception) { return }
            scope.launch { runCatching { r.run() } }
        }
    }
}
