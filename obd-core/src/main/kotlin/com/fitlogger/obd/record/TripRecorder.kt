package com.fitlogger.obd.record

import com.fitlogger.obd.CanFrame
import com.fitlogger.obd.Dir
import com.fitlogger.obd.Discovery
import com.fitlogger.obd.DiscoveryReport
import com.fitlogger.obd.EcuInfo
import com.fitlogger.obd.ElmResponse
import com.fitlogger.obd.ErrorKind
import com.fitlogger.obd.ElmSession
import com.fitlogger.obd.TranscriptEntry
import com.fitlogger.obd.TranscriptSink
import com.fitlogger.obd.Transport
import com.fitlogger.obd.headerName
import com.fitlogger.obd.honda.BlockId
import com.fitlogger.obd.honda.BlockScheduler
import com.fitlogger.obd.honda.HondaBlocks
import com.fitlogger.obd.honda.HondaDecoder
import com.fitlogger.obd.honda.ClusterSchedule
import com.fitlogger.obd.honda.PriorityBlocks
import com.fitlogger.obd.parseCanLines
import com.fitlogger.obd.pids.PidCatalog
import com.fitlogger.obd.pids.learnLength
import com.fitlogger.obd.pids.splitMode01
import com.fitlogger.obd.reassemble
import com.fitlogger.obd.reassembleAll
import com.fitlogger.obd.requestHeaderCommand
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import java.io.IOException
import java.time.Instant

/**
 * The trip logger: discovery, length learning, then wait for the engine → record a trip → wait again, until the
 * engine stays off long enough to disconnect. The flow completes when the connection should close; the caller
 * closes the transport.
 */
object TripRecorder {
    fun run(
        transport: Transport,
        sink: RecordSink,
        transcript: TranscriptSink,
        clock: () -> Long,
        previousDistanceSinceClearKm: Double?,
        config: RecorderConfig = RecorderConfig(),
        blockStore: BlockClassStore? = null,
        liveKeeper: LiveTotalsKeeper? = null,
    ): Flow<RecorderStatus> =
        run(
            transport, sink, transcript, clock, previousDistanceSinceClearKm, config, blockStore,
            HondaBlocks.data, HondaBlocks.identification, HondaBlocks.priority, liveKeeper,
        )

    /** [blocks], [identification] and [priority] replace the Honda catalog in tests; production always reads [HondaBlocks]. */
    internal fun run(
        transport: Transport,
        sink: RecordSink,
        transcript: TranscriptSink,
        clock: () -> Long,
        previousDistanceSinceClearKm: Double?,
        config: RecorderConfig,
        blockStore: BlockClassStore?,
        blocks: List<BlockId>,
        identification: List<BlockId>,
        priority: List<BlockId>,
        liveKeeper: LiveTotalsKeeper? = null,
    ): Flow<RecorderStatus> = flow {
        val r = Recorder(transport, sink, transcript, clock, previousDistanceSinceClearKm, config, blockStore, blocks, identification, priority, liveKeeper)
        // `catch` sees upstream exceptions only, so an IOException thrown by the collector is never swallowed.
        emitAll(
            flow { r.run(this) }.catch { e ->
                if (e !is IOException) throw e
                r.flushSamples()
                emit(RecorderStatus.Ended("link_lost", r.stats(), r.tripsThisConnection))
            },
        )
    }
}

/** Passes entries through while [enabled]; used to keep polling traffic out of the transcript. */
private class GatedTranscript(private val inner: TranscriptSink) : TranscriptSink {
    @Volatile var enabled = true
    override fun record(e: TranscriptEntry) {
        if (enabled) inner.record(e)
    }
    override fun flush() = inner.flush()
    override fun close() = inner.close()
}

internal class Stat(var requests: Int = 0, var answered: Int = 0)

internal class Recorder(
    transport: Transport,
    internal val sink: RecordSink,
    transcript: TranscriptSink,
    internal val clock: () -> Long,
    previousKm: Double?,
    private val cfg: RecorderConfig,
    private val blockStore: BlockClassStore?,
    private val blocks: List<BlockId>,
    private val identification: List<BlockId>,
    private val priority: List<BlockId>,
    private val liveKeeper: LiveTotalsKeeper? = null,
) {
    private val start = clock()
    private val gate = GatedTranscript(transcript)
    private val session = ElmSession(transport, gate, clock)

    /** The response header requests are addressed to now (null = unknown). */
    internal var lastHeader: Int? = null
        private set
    private val quick = QuickReplies(cfg.quickReplies)
    /** Whether the setting is on (the block reads then budget for short rounds), even after a fallback turned counts off. */
    internal val quickReplies: Boolean get() = cfg.quickReplies
    /** True while a Learning test runs and Honda learning is on (an odometer-only schedule is never boosted). */
    internal fun clusterBoost(): Boolean = learner != null && cfg.clusterBoost()
    /** Quick replies: the block reads' time saved up from rounds too short for a read. */
    internal var learnCarryMs = 0L
    /** Quick replies: what an answered block read has taken lately. */
    internal var blockReadMs = BlockScheduler.EST_READ_MS
    /** Learned data length per PID per ECU (response header); PIDs missing here are polled singly. */
    private val lengths = HashMap<Int, Map<Int, Int>>()
    private val multiFails = HashMap<Int, Int>()
    private val singleUntil = HashMap<Int, Long>()

    private val buffer = ArrayList<Sample>()

    /** The running trip's live totals; a failure while feeding them drops them (null) and never touches logging. */
    private var live: TripSummarizer.Live? = null

    private fun feedLive(s: Sample) {
        try {
            live?.add(s)
        } catch (e: Exception) {
            dropLive()
        }
    }

    private fun liveSnapshot(): LiveTotals? =
        try {
            live?.snapshot()
        } catch (e: Exception) {
            dropLive()
            null
        }

    private fun dropLive() {
        val dropped = live
        live = null
        liveKeeper?.discard(dropped)
    }
    private var lastFlushAt = start
    private var lastVoltageAt: Long? = null

    /** What the crank watch saw at the last engine start; written into the trip right after it starts, then cleared. */
    private var crankSeen: CrankResult? = null

    private sealed interface CrankResult {
        data class NotSeen(val why: String) : CrankResult
        data class Seen(val voltage: CrankVoltage) : CrankResult
    }

    /** Trips recorded (started or continued) on this connection; once above 0 the engine watch runs [RecorderConfig.afterTripWatchMs]. */
    var tripsThisConnection = 0
        private set

    // Per-trip state.
    private val stats = LinkedHashMap<Pair<Int, Int>, Stat>()
    internal val latest = HashMap<String, Pair<Double, Long>>()
    /** The Honda learning scheduler of the current trip; null when learning is off (or before the first trip). */
    private var learner: BlockScheduler? = null
    /** The current trip's priority blocks; set together with [learner]. */
    private var priorityReads: PriorityBlocks? = null
    /** The current trip's odometer schedule; null when discovery did not find the Honda engine ECU. */
    private var odometer: ClusterSchedule? = null
    private var valuesSinceEmit = 0
    private var lastAnswerAt = 0L
    private var rpmOffSince: Long? = null
    /** When RPM above 0 was last read this trip; tells key-off (the ECU went silent while running) from a lost ECU. */
    private var lastRunningRpmAt: Long? = null
    private var rpmSeenThisRound = false
    private var checkDistance = false
    /**
     * Latest `distance_since_clear` known: the stored one before this connection, then every reading this connection
     * takes, so a second trip on the same connection compares against the end of the first, not the stored value.
     */
    private var lastKm: Double? = previousKm

    fun stats(): List<PollStat> = stats.map { (k, s) -> PollStat(headerName(k.first), k.second, s.requests, s.answered) }

    fun flushSamples() {
        if (buffer.isEmpty()) return
        sink.samples(buffer.toList())
        buffer.clear()
        lastFlushAt = clock()
    }

    private fun flushIfDue() {
        if (clock() - lastFlushAt >= SAMPLE_BATCH_MS) flushSamples()
    }

    private fun note(text: String) {
        val now = clock()
        gate.record(TranscriptEntry(now - start, Instant.ofEpochMilli(now).toString(), Dir.NOTE, text))
    }

    private fun event(type: String, detail: String = "") = sink.event(TripEvent(clock(), type, detail))

    suspend fun run(out: FlowCollector<RecorderStatus>) {
        out.emit(RecorderStatus.Connecting)
        val report = Discovery.run(session, clock)
        note(Json.encodeToString(DiscoveryReport.serializer(), report))
        val connectedAt = clock()
        event("connected", describe(report))
        if (report.ecus.isEmpty()) {
            out.emit(RecorderStatus.Ended("no_ecu"))
            return
        }
        // Discovery leaves an arbitrary header selected; start from a known state.
        lastHeader = null
        for (ecu in report.ecus) learnLengths(ecu)
        note("learned lengths: " + lengths.entries.joinToString { (h, m) -> headerName(h) + " " + m.toSortedMap() })
        gate.enabled = false
        gate.flush()

        val engineEcu = report.ecus.firstOrNull { 0x0C in it.mode01Pids } ?: report.ecus.first()
        var idleSince = connectedAt
        while (true) {
            out.emit(RecorderStatus.Waiting(idleSince))
            val idleLimitMs = if (tripsThisConnection > 0) cfg.afterTripWatchMs else cfg.idleDisconnectMs
            if (!waitForEngine(engineEcu, idleSince, idleLimitMs)) {
                if (sink.openTripStartMs() != null) {
                    // A trip continued after a link loss whose engine never came back; nothing was logged in this connection.
                    endTrip(report, connectedAt, "engine_off")
                }
                event("idle_disconnect", "engine off for ${(clock() - idleSince) / 1000} s")
                flushSamples()
                out.emit(RecorderStatus.Ended("idle_disconnect", tripsThisConnection = tripsThisConnection))
                return
            }
            recordTrip(out, report)
            idleSince = clock()
        }
    }

    private fun describe(r: DiscoveryReport) =
        "ecus=" + r.ecus.joinToString(",") { headerName(it.responseHeader) } +
            "; multi_pid=" + r.multiPidSupported + (r.vin?.let { "; vin=$it" } ?: "")

    private suspend fun learnLengths(ecu: EcuInfo) {
        val learned = LinkedHashMap<Int, Int>()
        for (pid in ecu.mode01Pids.sorted()) {
            val p = request(ecu, "01%02X".format(pid)) ?: continue
            if (p.size < 2 || p[1] != pid.toByte()) continue
            // A bare `41 PP` (length 0) counts as not learned.
            learnLength(p)?.takeIf { it > 0 }?.let { learned[pid] = it }
        }
        lengths[ecu.responseHeader] = learned
    }

    /**
     * Addresses requests to the module answering with [responseHeader], sending ATSH only when it changes. False when
     * the adapter did not answer `OK`: the header is then unknown (the next request sends ATSH again) and the request
     * that needed it must not be sent, or it could reach the wrong module.
     */
    internal suspend fun select(responseHeader: Int): Boolean {
        if (lastHeader == responseHeader) return true
        val r = session.command(requestHeaderCommand(responseHeader))
        val ok = r is ElmResponse.Lines && r.lines.any { it.equals("OK", ignoreCase = true) }
        lastHeader = if (ok) responseHeader else null
        return ok
    }

    /**
     * All completed messages from the module answering with [responseHeader], or null. Unlike [request] this does not
     * count as the ECU answering for trip-end detection: only the standard polling decides that.
     */
    internal suspend fun requestFrom(responseHeader: Int, cmd: String): List<ByteArray>? {
        if (!select(responseHeader)) return null
        val frames = exchange(responseHeader, cmd) ?: return null
        return reassembleAll(frames)[responseHeader]?.takeIf { it.isNotEmpty() }
    }

    /**
     * Sends [cmd] to the module selected ([header]) and returns the reply's CAN frames, or null when there was no
     * data reply. With quick replies the request carries the line count learned for it ([QuickReplies]); a counted
     * reply that came back cut short is dropped here (null, as if unanswered) and never reaches a decoder.
     */
    private suspend fun exchange(header: Int, cmd: String): List<CanFrame>? {
        val count = quick.countFor(header, cmd)
        val sentAt = clock()
        val r = session.command(if (count == null) cmd else cmd + "%X".format(count))
        if (r !is ElmResponse.Lines) {
            if (count != null) countedFailed(header, cmd, count, r)
            return null
        }
        val tookMs = clock() - sentAt
        val frames = parseCanLines(r.lines)
        if (count == null) {
            quick.learn(header, cmd, frames, tookMs)
            return frames
        }
        val name = "${headerName(header)} $cmd"
        when (quick.accept(header, cmd, frames, tookMs)) {
            QuickReplies.Verdict.KEEP -> return frames
            QuickReplies.Verdict.KEEP_BUT_SLOWER -> {
                // Said for the first few only: an adapter that is slower with every count would fill the events.
                if (quick.slowerRequests <= MAX_SLOWER_EVENTS) {
                    event("quick_reply_slower", "$name: with a line count the answer took $tookMs ms, longer than without; asked plain from now on")
                }
                return frames
            }
            QuickReplies.Verdict.DROP -> event("quick_reply_dropped", "$name: asked for $count lines, the answer was not complete; dropped, asked plain again")
            QuickReplies.Verdict.DROP_AND_OFF -> {
                event("quick_reply_dropped", "$name: asked for $count lines, the answer was not complete; dropped, asked plain again")
                event("quick_replies_off", "${QuickReplies.MAX_DROPPED} answers dropped; the rest of this connection asks without line counts")
            }
        }
        // The rest of the answer, or a late one, may still be on the wire: let it pass before the next request.
        delay(QuickReplies.SETTLE_MS)
        return null
    }

    /**
     * A request sent with a line count got no data reply. If the plain request is answered, the adapter does not take
     * the count: [QuickReplies.failed] sends the request plain again and gives the counts up after a few of these.
     */
    private fun countedFailed(header: Int, cmd: String, count: Int, r: ElmResponse) {
        val unknown = r is ElmResponse.AdapterError && r.kind == ErrorKind.UNKNOWN_COMMAND
        val name = "${headerName(header)} $cmd"
        when (quick.failed(header, cmd, unknown)) {
            QuickReplies.Failure.AGAIN_PLAIN -> Unit
            QuickReplies.Failure.STAYS_PLAIN ->
                event("quick_reply_failed", "$name: no answer with a line count ($count) twice; asked plain from now on")
            QuickReplies.Failure.OFF -> event(
                "quick_replies_off",
                if (unknown) "$name: the adapter did not accept a line count; this connection asks without line counts"
                else "${QuickReplies.MAX_FAILED_REQUESTS} requests got no answer with a line count; the rest of this connection asks without line counts",
            )
        }
    }

    /** All completed messages from [ecu] for [cmd], or null if it did not answer. */
    internal suspend fun requestAll(ecu: EcuInfo, cmd: String): List<ByteArray>? {
        if (!select(ecu.responseHeader)) return null
        val frames = exchange(ecu.responseHeader, cmd) ?: return null
        val msgs = reassembleAll(frames)[ecu.responseHeader]?.takeIf { it.isNotEmpty() } ?: return null
        lastAnswerAt = clock()
        return msgs
    }

    internal suspend fun request(ecu: EcuInfo, cmd: String): ByteArray? {
        if (!select(ecu.responseHeader)) return null
        val frames = exchange(ecu.responseHeader, cmd) ?: return null
        val p = reassemble(frames)[ecu.responseHeader] ?: return null
        lastAnswerAt = clock()
        return p
    }

    /** The `adapter_voltage` sample, at most every [RecorderConfig.adapterVoltageEveryMs]; the reading, or null. */
    private suspend fun maybeVoltage(timeoutMs: Long = ATRV_TIMEOUT_MS): VoltReading? {
        val now = clock()
        if (lastVoltageAt.let { it != null && now - it < cfg.adapterVoltageEveryMs }) return null
        lastVoltageAt = now
        val r = readVolts(timeoutMs) ?: return null
        addValue(r.tMs, "ADAPTER", "adapter_voltage", r.volts)
        return r
    }

    private fun voltageSampleDue() = lastVoltageAt.let { it == null || clock() - it >= cfg.adapterVoltageEveryMs }

    /** One ATRV reading, or null if the adapter gave no voltage. */
    private suspend fun readVolts(timeoutMs: Long = ATRV_TIMEOUT_MS): VoltReading? {
        val r = session.command("ATRV", timeoutMs)
        val v = (r as? ElmResponse.Lines)?.lines?.firstNotNullOfOrNull { VOLTS.find(it)?.groupValues?.get(1)?.toDoubleOrNull() }
        return v?.let { VoltReading(clock(), it) }
    }

    /** One RPM request; true when the engine answers with RPM above 0. */
    private suspend fun engineRunning(ecu: EcuInfo): Boolean {
        val p = request(ecu, "010C")
        val rpm = if (p != null && p.size >= 4 && p[0] == 0x41.toByte() && p[1] == 0x0C.toByte()) {
            PidCatalog.get(0x0C)?.decode?.invoke(p.copyOfRange(2, p.size))?.firstOrNull()
        } else {
            null
        }
        return rpm != null && rpm > 0
    }

    /** Polls RPM until it is above 0 (true) or the engine has been off for [idleLimitMs] since [idleSince] (false). */
    private suspend fun waitForEngine(ecu: EcuInfo, idleSince: Long, idleLimitMs: Long): Boolean {
        crankSeen = null
        if (!cfg.crankWatch) return pollEngine(ecu, idleSince, idleLimitMs)
        watchStopped = null
        watchCrank(ecu, idleSince, idleLimitMs)?.let { return it }
        // The crank watch stopped (its maximum time, or the adapter missed a voltage read): the plain wait takes
        // over, and a start it sees was not watched.
        val running = pollEngine(ecu, idleSince, idleLimitMs)
        if (running) crankSeen = CrankResult.NotSeen(watchStopped ?: "watch ended")
        return running
    }

    /** The plain wait: RPM every [RecorderConfig.waitPollMs]. */
    private suspend fun pollEngine(ecu: EcuInfo, idleSince: Long, idleLimitMs: Long): Boolean {
        while (true) {
            if (clock() - idleSince >= idleLimitMs) return false
            maybeVoltage()
            flushSamples()
            if (engineRunning(ecu)) return true
            delay(cfg.waitPollMs)
        }
    }

    /** Why the last crank watch stopped without seeing the engine start; set by [watchCrank]. */
    private var watchStopped: String? = null

    /**
     * [waitForEngine] with the crank watch: between RPM checks (every [RecorderConfig.crankRpmEveryMs]) the adapter
     * voltage is read back-to-back and the last [CrankVoltage.BUFFER_MS] of readings kept, so the battery dip while
     * the engine cranks is caught. Sets [crankSeen] when the engine is seen running. Null when it ran
     * [RecorderConfig.crankWatchMaxMs] without the engine starting or the idle limit passing, or when a back-to-back
     * voltage read got no voltage ([watchStopped] says which). Stopping at the first missed read matters: after a
     * timeout a late reply could arrive after the next command, and the RPM check would then read a voltage reply
     * and never see the engine start. The plain wait has the old, proven spacing.
     */
    private suspend fun watchCrank(ecu: EcuInfo, idleSince: Long, idleLimitMs: Long): Boolean? {
        val watchStart = clock()
        val readings = ArrayDeque<VoltReading>()
        fun keep(r: VoltReading) {
            readings.addLast(r)
            while (readings.first().tMs < r.tMs - CrankVoltage.BUFFER_MS) readings.removeFirst()
        }
        var firstCheck = true
        var nextRpmAt = clock()
        while (true) {
            if (clock() - idleSince >= idleLimitMs) return false
            if (clock() - watchStart >= cfg.crankWatchMaxMs) {
                watchStopped = "watch ended after ${cfg.crankWatchMaxMs / 1000} s"
                return null
            }
            flushSamples()
            if (clock() >= nextRpmAt) {
                // Like the plain wait, an adapter_voltage sample (when due) comes before the first RPM check.
                if (firstCheck && voltageSampleDue()) maybeVoltage()?.let(::keep)
                nextRpmAt = clock() + cfg.crankRpmEveryMs
                if (engineRunning(ecu)) {
                    val detectedMs = clock()
                    crankSeen = when {
                        firstCheck -> CrankResult.NotSeen("engine already running")
                        readings.isEmpty() -> CrankResult.NotSeen("no adapter voltage reading")
                        // Too little before the start to tell a crank from a running engine's readings.
                        !CrankVoltage.watchedLongEnough(readings.first().tMs, detectedMs) -> CrankResult.NotSeen("watch too short")
                        else -> CrankResult.Seen(CrankVoltage.of(readings.toList(), detectedMs)!!)
                    }
                    return true
                }
                firstCheck = false
            } else {
                val before = clock()
                // The 15 s adapter_voltage read takes the place of one back-to-back read.
                val r = if (voltageSampleDue()) maybeVoltage() else readVolts()
                if (r == null) {
                    watchStopped = "adapter missed a voltage read"
                    return null
                }
                keep(r)
                // A read that took no time at all (an adapter error path) must not spin.
                if (clock() == before) delay(CRANK_MIN_STEP_MS)
            }
        }
    }

    /** Writes what the crank watch saw into the trip that just started or continued. */
    private fun writeCrank() {
        val c = crankSeen ?: return
        crankSeen = null
        when (c) {
            is CrankResult.NotSeen -> event("crank_voltage", "not seen: ${c.why}")
            is CrankResult.Seen -> {
                val v = c.voltage
                // Original times (before the trip start); they never count as trip readings for the live screen.
                for (r in v.crank) addPreStart(r.tMs, "crank_voltage", r.volts)
                addPreStart(v.rest.tMs, "rest_voltage", v.rest.volts)
                flushSamples()
                event("crank_voltage", v.detail)
            }
        }
    }

    private fun addPreStart(t: Long, key: String, v: Double) {
        val s = Sample(t, "ADAPTER", key, v, null)
        buffer += s
        feedLive(s)
    }

    private suspend fun recordTrip(out: FlowCollector<RecorderStatus>, report: DiscoveryReport) {
        tripsThisConnection++
        val now = clock()
        val open = sink.openTripStartMs()
        val startedMs = open ?: now
        live = try {
            liveKeeper?.forTrip(startedMs, open != null) ?: TripSummarizer.Live(startedMs, open == null)
        } catch (e: Exception) {
            null
        }
        stats.clear()
        latest.clear()
        lastAnswerAt = now
        rpmOffSince = null
        lastRunningRpmAt = null
        checkDistance = open == null
        val learn = learningApplies(cfg, report)
        if (open == null) {
            sink.tripStarted(now, report)
            event("trip_start")
            event("honda_learning", if (learn) "on" else "off")
        } else {
            event("reconnect", "continuing trip started at $open")
        }
        writeCrank()
        learner = if (learn) BlockScheduler(blocks, blockStore?.load().orEmpty(), priority) else null
        priorityReads = if (learn) PriorityBlocks(priority) else null
        // The odometer on every Honda trip; with learning on the cluster's other blocks too.
        odometer = when {
            !odometerApplies(report) -> null
            learn -> ClusterSchedule.all()
            else -> ClusterSchedule.odometerOnly()
        }
        val reason = try {
            if (learn || odometer != null) session.command(BLOCK_REPLY_TIMEOUT)
            val dtcs = if (open == null) onceReads(report) else emptyList()
            if (open == null && learn) hondaIdReads(identification)
            pollUntilEnd(out, report, startedMs, dtcs)
        } catch (e: CancellationException) {
            flushSamples()
            quick.summaryAndReset()?.let { event("quick_replies", it) }
            sink.tripEnded(clock(), "stopped", stats())
            stats.clear()
            saveClasses()
            throw e
        }
        endTrip(report, clock(), reason)
    }

    /** Reads stored codes once more (tolerating failure), then closes the trip even if that read fails. */
    private suspend fun endTrip(report: DiscoveryReport, endMs: Long, reason: String) {
        try {
            for (ecu in report.ecus) dtcRead(ecu, report, "03", "dtc_stored", "trip_end")
        } finally {
            flushSamples()
            quick.summaryAndReset()?.let { event("quick_replies", it) }
            sink.tripEnded(endMs, reason, stats())
            stats.clear()
            saveClasses()
        }
    }

    /** Hands the learned block classes to the store at trip end. */
    private fun saveClasses() {
        learner?.let { blockStore?.save(it.classes()) }
        learner = null
    }

    private suspend fun pollUntilEnd(
        out: FlowCollector<RecorderStatus>,
        report: DiscoveryReport,
        startedMs: Long,
        dtcs: List<String>,
    ): String {
        val schedulers = report.ecus.map { it to TierScheduler(it.mode01Pids) }
        learnCarryMs = 0L
        var lastEmit = clock()
        valuesSinceEmit = 0
        while (true) {
            val roundStart = clock()
            maybeVoltage()
            rpmSeenThisRound = false
            var answered = false
            for ((ecu, scheduler) in schedulers) {
                val due = scheduler.due(clock())
                if (due.isNotEmpty() && pollEcu(ecu, due, report.multiPidSupported)) answered = true
                flushIfDue()
            }
            val now = clock()
            if (!rpmSeenThisRound) rpmOffSince = rpmOffSince ?: now
            if (now - lastAnswerAt >= cfg.noResponseEndMs) {
                // An ECU that goes quiet right after a running-RPM reading is the key being turned off.
                val rpmAt = lastRunningRpmAt
                return if (rpmAt != null && lastAnswerAt - rpmAt <= KEY_OFF_RPM_WINDOW_MS) "engine_off" else "no_response"
            }
            if (rpmOffSince.let { it != null && now - it >= cfg.engineOffEndMs }) return "engine_off"
            if (now - lastEmit >= STATUS_EVERY_MS) {
                out.emit(
                    RecorderStatus.Recording(
                        startedMs, valuesSinceEmit * 1000.0 / (now - lastEmit), latest.toMap(), dtcs, learning = learner != null, live = liveSnapshot(),
                    ),
                )
                lastEmit = now
                valuesSinceEmit = 0
            }
            // A round without any answer must not spin.
            if (!answered) {
                delay(ERROR_BACKOFF_MS)
            } else if (rpmOffSince == null) {
                // Blocks only while the engine runs (RPM above 0 this round), in the time the standard round leaves.
                val l = learner
                val p = priorityReads
                if (l != null && p != null) learnRound(l, p, now - roundStart)
                odometer?.let { clusterTurn(it, roundStart) }
                flushIfDue()
            }
        }
    }

    private fun inFallback(h: Int) = singleUntil[h].let { it != null && clock() < it }

    /** Polls [due] on [ecu]; true if the ECU answered anything. */
    private suspend fun pollEcu(ecu: EcuInfo, due: List<Int>, multiSupported: Boolean): Boolean {
        val h = ecu.responseHeader
        val lens = lengths[h].orEmpty()
        val (multi, single) = if (multiSupported) due.partition { it in lens } else Pair(emptyList(), due)
        var any = false
        for (chunk in multi.chunked(cfg.maxPidsPerRequest.coerceAtLeast(1))) {
            if (chunk.size == 1 || inFallback(h)) {
                chunk.forEach { if (pollSingle(ecu, it)) any = true }
                continue
            }
            if (pollMulti(ecu, chunk, lens)) {
                multiFails[h] = 0
                any = true
                continue
            }
            // Retry this chunk's PIDs one by one right away.
            var singleAnswered = false
            chunk.forEach { if (pollSingle(ecu, it)) singleAnswered = true }
            if (!singleAnswered) continue // a silent ECU (key-off) is not evidence against multi-PID requests
            any = true
            val fails = (multiFails[h] ?: 0) + 1
            if (fails >= MULTI_FAILS_TO_FALLBACK) {
                multiFails[h] = 0
                singleUntil[h] = clock() + cfg.multiRetryAfterMs
                event("multi_pid_fallback", "${headerName(h)}: $fails multi-PID requests failed in a row; single PIDs for ${cfg.multiRetryAfterMs / 1000} s")
            } else {
                multiFails[h] = fails
            }
        }
        single.forEach { if (pollSingle(ecu, it)) any = true }
        return any
    }

    internal fun stat(h: Int, pid: Int) = stats.getOrPut(h to pid) { Stat() }

    /**
     * False when the request failed: no `41` reply, or a reply that does not split exactly into the requested PIDs
     * (misaligned, a PID not asked for, or a PID repeated). Such a reply is stored raw; the caller retries singly.
     */
    private suspend fun pollMulti(ecu: EcuInfo, chunk: List<Int>, lens: Map<Int, Int>): Boolean {
        val h = ecu.responseHeader
        chunk.forEach { stat(h, it).requests++ }
        val p = request(ecu, "01" + chunk.joinToString("") { "%02X".format(it) }) ?: return false
        if (p.isEmpty() || p[0] != 0x41.toByte()) return false
        val t = clock()
        val split = splitMode01(p, lens)
        // A repeated PID collapses in the map, so its bytes no longer add up to the payload.
        val exact = split != null && chunk.containsAll(split.keys) && split.values.sumOf { 1 + it.size } == p.size - 1
        if (!exact) {
            addRaw(t, headerName(h), "mode01_raw", p)
            return false
        }
        for ((pid, data) in split!!) {
            stat(h, pid).answered++
            decodeInto(t, headerName(h), pid, data)
        }
        return true
    }

    private suspend fun pollSingle(ecu: EcuInfo, pid: Int): Boolean {
        val h = ecu.responseHeader
        val s = stat(h, pid)
        s.requests++
        val p = request(ecu, "01%02X".format(pid)) ?: return false
        val t = clock()
        if (p.size >= 2 && p[0] == 0x41.toByte() && p[1] == pid.toByte()) {
            s.answered++
            decodeInto(t, headerName(h), pid, p.copyOfRange(2, p.size))
        } else {
            addRaw(t, headerName(h), "mode01_raw", p)
        }
        return true
    }

    private fun decodeInto(t: Long, source: String, pid: Int, data: ByteArray) {
        val def = PidCatalog.get(pid)
        val values = def?.decode?.invoke(data)
        if (def == null || values == null || values.all { it == null }) {
            addRaw(t, source, "pid_%02x".format(pid), data)
            return
        }
        def.channels.zip(values).forEach { (ch, v) -> if (v != null) addValue(t, source, ch.key, v) }
    }

    /** Stores a raw sample; a Honda block's decoded readings also go into [latest] for the live screen, never stored. */
    internal fun addRaw(t: Long, source: String, key: String, bytes: ByteArray) {
        val s = Sample(t, source, key, null, hex(bytes))
        buffer += s
        feedLive(s)
        for (d in HondaDecoder.decode(s)) {
            feedLive(d)
            d.value?.let { latest[d.key] = it to t }
        }
    }

    private fun addValue(t: Long, source: String, key: String, v: Double) {
        val s = Sample(t, source, key, v, null)
        buffer += s
        feedLive(s)
        latest[key] = v to t
        valuesSinceEmit++
        if (key == "rpm") {
            rpmSeenThisRound = true
            rpmOffSince = if (v > 0) null else rpmOffSince ?: t
            if (v > 0) lastRunningRpmAt = t
        }
        if (key == "distance_since_clear") {
            if (checkDistance) {
                checkDistance = false
                val diff = lastKm?.let { v - it }
                if (diff != null && diff >= UNLOGGED_MIN_KM) sink.event(TripEvent(t, "unlogged_driving", km(diff)))
            }
            lastKm = v
        }
    }

    internal companion object {
        const val SAMPLE_BATCH_MS = 500L
        const val STATUS_EVERY_MS = 1_000L
        const val ERROR_BACKOFF_MS = 200L
        /** The crank watch waits this long after a voltage read that took no time, so it never spins. */
        const val CRANK_MIN_STEP_MS = 20L
        /** ATRV's reply timeout outside the crank watch (the session's default). */
        const val ATRV_TIMEOUT_MS = 2_000L
        const val MULTI_FAILS_TO_FALLBACK = 3
        const val MAX_SLOWER_EVENTS = 5
        /** No-response closes as `engine_off` when the last running-RPM reading is at most this old at the last answer. */
        const val KEY_OFF_RPM_WINDOW_MS = 5_000L
        /** PID 31 has 1 km resolution and a SLOW reading can be up to 15 s old: smaller differences are not driving. */
        const val UNLOGGED_MIN_KM = 2.0
        val VOLTS = Regex("(\\d+(?:\\.\\d+)?)\\s*V", RegexOption.IGNORE_CASE)

        fun hex(b: ByteArray) = b.joinToString("") { "%02X".format(it) }

        fun km(d: Double) = if (d == Math.rint(d)) d.toLong().toString() else "%.1f".format(java.util.Locale.ROOT, d)
    }
}
