package com.fitlogger.obd.record

import com.fitlogger.obd.Dir
import com.fitlogger.obd.Discovery
import com.fitlogger.obd.DiscoveryReport
import com.fitlogger.obd.EcuInfo
import com.fitlogger.obd.ElmResponse
import com.fitlogger.obd.ElmSession
import com.fitlogger.obd.TranscriptEntry
import com.fitlogger.obd.TranscriptSink
import com.fitlogger.obd.Transport
import com.fitlogger.obd.headerName
import com.fitlogger.obd.parseCanLines
import com.fitlogger.obd.pids.PidCatalog
import com.fitlogger.obd.pids.decodeDtcs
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
    ): Flow<RecorderStatus> = flow {
        val r = Recorder(transport, sink, transcript, clock, previousDistanceSinceClearKm, config)
        // `catch` sees upstream exceptions only, so an IOException thrown by the collector is never swallowed.
        emitAll(
            flow { r.run(this) }.catch { e ->
                if (e !is IOException) throw e
                r.flushSamples()
                emit(RecorderStatus.Ended("link_lost", r.stats()))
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

private class Stat(var requests: Int = 0, var answered: Int = 0)

private class Recorder(
    transport: Transport,
    private val sink: RecordSink,
    transcript: TranscriptSink,
    private val clock: () -> Long,
    private val previousKm: Double?,
    private val cfg: RecorderConfig,
) {
    private val start = clock()
    private val gate = GatedTranscript(transcript)
    private val session = ElmSession(transport, gate, clock)

    private var lastHeader: Int? = null
    /** Learned data length per PID per ECU (response header); PIDs missing here are polled singly. */
    private val lengths = HashMap<Int, Map<Int, Int>>()
    private val multiFails = HashMap<Int, Int>()
    private val singleUntil = HashMap<Int, Long>()

    private val buffer = ArrayList<Sample>()
    private var lastFlushAt = start
    private var lastVoltageAt: Long? = null

    // Per-trip state.
    private val stats = LinkedHashMap<Pair<Int, Int>, Stat>()
    private val latest = HashMap<String, Pair<Double, Long>>()
    private var valuesSinceEmit = 0
    private var lastAnswerAt = 0L
    private var rpmOffSince: Long? = null
    private var rpmSeenThisRound = false
    private var checkDistance = false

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
            if (!waitForEngine(engineEcu, idleSince)) {
                if (sink.openTripStartMs() != null) {
                    // A trip continued after a link loss whose engine never came back; nothing was logged in this connection.
                    endTrip(report, connectedAt, "engine_off")
                }
                event("idle_disconnect", "engine off for ${(clock() - idleSince) / 1000} s")
                flushSamples()
                out.emit(RecorderStatus.Ended("idle_disconnect"))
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

    private suspend fun select(ecu: EcuInfo) {
        if (lastHeader != ecu.responseHeader) {
            session.command(requestHeaderCommand(ecu.responseHeader))
            lastHeader = ecu.responseHeader
        }
    }

    /** All completed messages from [ecu] for [cmd], or null if it did not answer. */
    private suspend fun requestAll(ecu: EcuInfo, cmd: String): List<ByteArray>? {
        select(ecu)
        val r = session.command(cmd)
        if (r !is ElmResponse.Lines) return null
        val msgs = reassembleAll(parseCanLines(r.lines))[ecu.responseHeader]?.takeIf { it.isNotEmpty() } ?: return null
        lastAnswerAt = clock()
        return msgs
    }

    private suspend fun request(ecu: EcuInfo, cmd: String): ByteArray? {
        select(ecu)
        val r = session.command(cmd)
        if (r !is ElmResponse.Lines) return null
        val p = reassemble(parseCanLines(r.lines))[ecu.responseHeader] ?: return null
        lastAnswerAt = clock()
        return p
    }

    private suspend fun maybeVoltage() {
        val now = clock()
        if (lastVoltageAt.let { it != null && now - it < cfg.adapterVoltageEveryMs }) return
        lastVoltageAt = now
        val r = session.command("ATRV")
        val v = (r as? ElmResponse.Lines)?.lines?.firstNotNullOfOrNull { VOLTS.find(it)?.groupValues?.get(1)?.toDoubleOrNull() }
        if (v != null) addValue(clock(), "ADAPTER", "adapter_voltage", v)
    }

    /** Polls RPM until it is above 0 (true) or the engine has been off for the idle limit since [idleSince] (false). */
    private suspend fun waitForEngine(ecu: EcuInfo, idleSince: Long): Boolean {
        while (true) {
            if (clock() - idleSince >= cfg.idleDisconnectMs) return false
            maybeVoltage()
            flushSamples()
            val p = request(ecu, "010C")
            val rpm = if (p != null && p.size >= 4 && p[0] == 0x41.toByte() && p[1] == 0x0C.toByte()) {
                PidCatalog.get(0x0C)?.decode?.invoke(p.copyOfRange(2, p.size))?.firstOrNull()
            } else {
                null
            }
            if (rpm != null && rpm > 0) return true
            delay(cfg.waitPollMs)
        }
    }

    private suspend fun recordTrip(out: FlowCollector<RecorderStatus>, report: DiscoveryReport) {
        val now = clock()
        val open = sink.openTripStartMs()
        val startedMs = open ?: now
        stats.clear()
        latest.clear()
        lastAnswerAt = now
        rpmOffSince = null
        checkDistance = open == null
        if (open == null) {
            sink.tripStarted(now, report)
            event("trip_start")
        } else {
            event("reconnect", "continuing trip started at $open")
        }
        val reason = try {
            val dtcs = if (open == null) onceReads(report) else emptyList()
            pollUntilEnd(out, report, startedMs, dtcs)
        } catch (e: CancellationException) {
            flushSamples()
            sink.tripEnded(clock(), "stopped", stats())
            stats.clear()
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
            sink.tripEnded(endMs, reason, stats())
            stats.clear()
        }
    }

    private fun once(kind: String, code: String, value: String) = sink.oncePerTrip(OncePerTripRecord(clock(), kind, code, value))

    private fun prefix(ecu: EcuInfo, report: DiscoveryReport) =
        if (report.ecus.size > 1) headerName(ecu.responseHeader) + ":" else ""

    /** Readiness, DTCs, Mode 06 and Mode 09 for every ECU. Returns the codes found (stored, pending, permanent). */
    private suspend fun onceReads(report: DiscoveryReport): List<String> {
        val codes = LinkedHashSet<String>()
        for (ecu in report.ecus) {
            val pre = prefix(ecu, report)
            if (0x01 in ecu.mode01Pids) {
                val p = request(ecu, "0101")
                if (p != null && p.size >= 3 && p[0] == 0x41.toByte() && p[1] == 0x01.toByte()) {
                    val a = p[2].toInt() and 0xFF
                    once("readiness", pre + "mil", if (a and 0x80 != 0) "1" else "0")
                    once("readiness", pre + "dtc_count", (a and 0x7F).toString())
                    once("readiness", pre + "raw", hex(p.copyOfRange(2, p.size)))
                }
            }
            codes += dtcRead(ecu, report, "03", "dtc_stored", "trip_start")
            codes += dtcRead(ecu, report, "07", "dtc_pending", "trip_start")
            codes += dtcRead(ecu, report, "0A", "dtc_permanent", "trip_start")
            for (mid in ecu.mode06Mids.sorted()) {
                requestAll(ecu, "06%02X".format(mid))?.forEach { once("mode06", pre + "%02X".format(mid), hex(it)) }
            }
            for (pid in ecu.mode09Pids.sorted()) {
                requestAll(ecu, "09%02X".format(pid))?.forEach { m ->
                    once("mode09", pre + "%02X".format(pid), hex(m))
                    if (pid == 0x02) parseVin(m)?.let { once("mode09", pre + "vin", it) }
                }
            }
        }
        return codes.toList()
    }

    /** One record per code, one `none` record, or one `raw` record if the reply is malformed. [value] says when. */
    private suspend fun dtcRead(ecu: EcuInfo, report: DiscoveryReport, cmd: String, kind: String, value: String): List<String> {
        val p = request(ecu, cmd) ?: return emptyList()
        val pre = prefix(ecu, report)
        val codes = decodeDtcs(p)
        when {
            codes == null -> once(kind, pre + "raw", hex(p))
            codes.isEmpty() -> once(kind, pre + "none", value)
            else -> codes.forEach { once(kind, pre + it, value) }
        }
        return codes.orEmpty()
    }

    private suspend fun pollUntilEnd(
        out: FlowCollector<RecorderStatus>,
        report: DiscoveryReport,
        startedMs: Long,
        dtcs: List<String>,
    ): String {
        val schedulers = report.ecus.map { it to TierScheduler(it.mode01Pids) }
        var lastEmit = clock()
        valuesSinceEmit = 0
        while (true) {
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
            if (now - lastAnswerAt >= cfg.noResponseEndMs) return "no_response"
            if (rpmOffSince.let { it != null && now - it >= cfg.engineOffEndMs }) return "engine_off"
            if (now - lastEmit >= STATUS_EVERY_MS) {
                out.emit(RecorderStatus.Recording(startedMs, valuesSinceEmit * 1000.0 / (now - lastEmit), latest.toMap(), dtcs))
                lastEmit = now
                valuesSinceEmit = 0
            }
            // A round without any answer must not spin.
            if (!answered) delay(ERROR_BACKOFF_MS)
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
            val fails = (multiFails[h] ?: 0) + 1
            if (fails >= MULTI_FAILS_TO_FALLBACK) {
                multiFails[h] = 0
                singleUntil[h] = clock() + cfg.multiRetryAfterMs
                event("multi_pid_fallback", "${headerName(h)}: $fails multi-PID requests failed in a row; single PIDs for ${cfg.multiRetryAfterMs / 1000} s")
            } else {
                multiFails[h] = fails
            }
            // Retry this chunk's PIDs one by one right away.
            chunk.forEach { if (pollSingle(ecu, it)) any = true }
        }
        single.forEach { if (pollSingle(ecu, it)) any = true }
        return any
    }

    private fun stat(h: Int, pid: Int) = stats.getOrPut(h to pid) { Stat() }

    /** False when the request failed (no `41` reply from the ECU); a reply that does not split is stored raw. */
    private suspend fun pollMulti(ecu: EcuInfo, chunk: List<Int>, lens: Map<Int, Int>): Boolean {
        val h = ecu.responseHeader
        chunk.forEach { stat(h, it).requests++ }
        val p = request(ecu, "01" + chunk.joinToString("") { "%02X".format(it) }) ?: return false
        if (p.isEmpty() || p[0] != 0x41.toByte()) return false
        val t = clock()
        val split = splitMode01(p, lens)
        if (split == null) {
            addRaw(t, headerName(h), "mode01_raw", p)
            return true
        }
        for ((pid, data) in split) {
            if (pid in chunk) stat(h, pid).answered++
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

    private fun addRaw(t: Long, source: String, key: String, bytes: ByteArray) {
        buffer += Sample(t, source, key, null, hex(bytes))
    }

    private fun addValue(t: Long, source: String, key: String, v: Double) {
        buffer += Sample(t, source, key, v, null)
        latest[key] = v to t
        valuesSinceEmit++
        if (key == "rpm") {
            rpmSeenThisRound = true
            rpmOffSince = if (v > 0) null else rpmOffSince ?: t
        }
        if (key == "distance_since_clear" && checkDistance) {
            checkDistance = false
            val diff = previousKm?.let { v - it }
            if (diff != null && diff >= 1.0) sink.event(TripEvent(t, "unlogged_driving", km(diff)))
        }
    }

    private companion object {
        const val SAMPLE_BATCH_MS = 500L
        const val STATUS_EVERY_MS = 1_000L
        const val ERROR_BACKOFF_MS = 200L
        const val MULTI_FAILS_TO_FALLBACK = 3
        val VOLTS = Regex("(\\d+(?:\\.\\d+)?)\\s*V", RegexOption.IGNORE_CASE)

        fun hex(b: ByteArray) = b.joinToString("") { "%02X".format(it) }

        fun km(d: Double) = if (d == Math.rint(d)) d.toLong().toString() else "%.1f".format(java.util.Locale.ROOT, d)

        fun parseVin(p: ByteArray): String? {
            if (p.size < 20 || p[0] != 0x49.toByte() || p[1] != 0x02.toByte()) return null
            val s = String(p, p.size - 17, 17, Charsets.ISO_8859_1)
            return s.takeIf { t -> t.all { it.code in 0x20..0x7E } }
        }
    }
}
