package com.fitlogger.obd.scan

import com.fitlogger.obd.ElmResponse
import com.fitlogger.obd.ElmSession
import com.fitlogger.obd.ForbiddenCommandException
import com.fitlogger.obd.GuardProfile
import com.fitlogger.obd.Transport
import com.fitlogger.obd.TranscriptSink
import com.fitlogger.obd.parseCanLines
import com.fitlogger.obd.pids.decodeDtcs
import com.fitlogger.obd.reassembleAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow

/**
 * One stored scan request. [tMs] is the clock when it was sent, [request] the command, [response] the full raw
 * adapter text (every attempt and intermediate reply), [outcome] one of `positive`, `negative` (with [nrc]),
 * `no_reply`, `adapter_error`, `refused`.
 */
data class ScanRecord(
    val module: String,
    val service: Int,
    val ident: String,
    val tMs: Long,
    val request: String,
    val response: String,
    val outcome: String,
    val nrc: Int?,
)

/** Where the scan stores its replies and finds its place again. */
interface ScanSink {
    /** (module, command) already stored for this run. */
    fun done(): Set<Pair<String, String>>

    /** Stores [batch] in one transaction. */
    fun records(batch: List<ScanRecord>)

    /**
     * Modules found by DISCOVER: the address byte of every `18DAF1xx` frame in the stored discovery probe replies
     * (rows where [ScanPlan.isDiscoveryProbe] holds: `22F190`, and `1A87` to any module but the engine), via
     * [ScanRunner.respondingModules], so the address comes from the response, not the request.
     */
    fun modules(): List<String>

    /** DIDs whose stored mode 22 request to [module] was `positive`. */
    fun positiveDids(module: String): List<Int>

    /** 3-byte hex DTCs in the engine's stored positive 03/07/0A replies ([ScanRunner.engineDtcs]). */
    fun dtcs(): List<String>
}

sealed interface ScanStatus {
    data class Progress(val step: ScanStep, val module: String, val done: Int, val total: Int) : ScanStatus

    /**
     * [reason]: `moving` (a real speed above 0), `engine_off` (RPM 0 or no RPM answer), `no_answer` (RPM answered
     * but speed did not, after [ScanRunner.CHECK_ATTEMPTS] tries; never treated as moving), `adapter_error` (the
     * listen test's adapter setting, `ATCSM1` or `ATSPx`, was not answered `OK`) or `stopped`.
     */
    data class Paused(val reason: String) : ScanStatus

    data object Finished : ScanStatus
}

/**
 * The resumable, read-only Honda scan. A [ScanKind.STANDARD] run asks discovery, the engine and the other modules; a
 * [ScanKind.CLUSTER_FULL] run asks only [ScanPlanSource.moduleFull] of the cluster; a [ScanKind.MODULES] run asks
 * [ScanPlanSource.moduleDiscovery] and then the smart sweep of every module found; a [ScanKind.MODULES_FULL] run
 * asks the same discovery and then [ScanPlanSource.moduleFull] of every module found except the engine and the cluster,
 * the VSA module last ([ScanPlan.fullSweepModules]); a [ScanKind.LISTEN] run only listens ([BusListen]). Every command
 * goes through an [ElmSession] with the scan guard profile.
 * It runs only while the engine ECU reports RPM > 0 and speed 0, checked before the first request and every
 * [CHECK_EVERY_MS]; otherwise it stores what it has, emits [ScanStatus.Paused] and sends nothing more. Requests
 * already in [ScanSink.done] are skipped, so a later run continues where the last one stopped. The caller owns
 * (and closes) the transport.
 */
object ScanRunner {
    const val CHECK_EVERY_MS = 30_000L

    /** The [ScanStatus.Paused] reason when the listen test's adapter setting was not answered `OK`. */
    const val ADAPTER_ERROR = "adapter_error"
    const val BATCH_SIZE = 200
    const val PENDING_WAIT_MS = 5_000L
    const val BUSY_RETRIES = 3
    const val BUSY_RETRY_DELAY_MS = 100L
    const val ECHO_RETRIES = 1

    /** Tries per precondition reading (010C, 010D), so one lost reply does not pause the scan. */
    const val CHECK_ATTEMPTS = 3

    private const val REQUEST_TIMEOUT_MS = 2_000L
    private const val RESET_TIMEOUT_MS = 3_000L

    /** 29-bit CAN 500 kbps, headers on (as Discovery does for this car). ATZ restores the 18 priority byte. */
    private val INIT = listOf("ATE0", "ATL0", "ATS0", "ATH1", "ATSP7")

    /** About 100 ms no-answer wait while probing 255 addresses (step 1 takes about a minute). */
    private const val DISCOVER_TIMING = "ATST19"

    /** The adapter's default, about 200 ms, for the engine sweep and the smart scans. */
    private const val SCAN_TIMING = "ATST32"

    private const val ENGINE_HEADER = "DA0EF1"
    private const val ENGINE_RESPONSE = 0x18DAF10E
    private const val PHYSICAL_RESPONSE = 0x18DAF1 // 18DAF1xx, xx = the module
    private const val NRC_BUSY = 0x21
    private const val NRC_PENDING = 0x78
    private val PHYSICAL_HEADER = Regex("DA([0-9A-F]{2})F1")
    private val MODULE = Regex("[0-9A-F]{2}")
    private val DTC = Regex("[0-9A-F]{6}")
    private const val TESTER = "F1"
    private val DTC_ADDRESSED_19 = setOf("04", "06", "09", "10", "18", "19")

    fun run(
        transport: Transport,
        sink: ScanSink,
        transcript: TranscriptSink,
        clock: () -> Long,
        plan: ScanPlanSource = ScanPlan,
        kind: ScanKind = ScanKind.STANDARD,
    ): Flow<ScanStatus> = flow {
        val scan = Scan(ElmSession(transport, transcript, clock, GuardProfile.SCAN), sink, clock, this)
        try {
            when (kind) {
                ScanKind.STANDARD -> scan.execute(plan)
                ScanKind.CLUSTER_FULL -> scan.executeCluster(plan)
                ScanKind.MODULES -> scan.executeModules(plan)
                ScanKind.MODULES_FULL -> scan.executeModulesFull(plan)
                ScanKind.LISTEN -> scan.executeListen()
            }
        } finally {
            // Also on cancellation (the owner stopped) or a lost link: keep what was asked so far. Non-suspending.
            runCatching { scan.flush() }
            runCatching { transcript.flush() }
        }
    }

    /** Two-hex module addresses of every `18DAF1xx` frame in a raw reply, distinct, in address order. */
    fun respondingModules(response: String): List<String> =
        parseCanLines(lines(response)).map { it.header }.filter { it ushr 8 == PHYSICAL_RESPONSE }
            .map { "%02X".format(it and 0xFF) }.distinct().sorted()

    /** 3-byte DTCs (the 2-byte code plus failure type `00`) in an engine 03/07/0A raw reply; padding skipped. */
    fun engineDtcs(response: String): List<String> {
        val messages = reassembleAll(parseCanLines(lines(response)))[ENGINE_RESPONSE] ?: return emptyList()
        return messages.filter { decodeDtcs(it) != null }.flatMap { p ->
            (2 until p.size step 2).map { "%02X%02X00".format(p[it].toInt() and 0xFF, p[it + 1].toInt() and 0xFF) }
                .filter { it != "000000" }
        }
    }

    private fun lines(raw: String): List<String> =
        raw.split('\r', '\n').map { it.replace(">", "").trim() }.filter { it.isNotEmpty() }

    private class Stored(val outcome: String, val nrc: Int? = null)

    /** A final reply's outcome, or [echoMismatch] for a positive reply naming another identifier (a late reply). */
    private class Judged(val outcome: ScanOutcome, val echoMismatch: Boolean = false)

    private class Scan(
        val session: ElmSession,
        val sink: ScanSink,
        val clock: () -> Long,
        val out: FlowCollector<ScanStatus>,
    ) {
        private val done = HashSet(sink.done())
        private val batch = ArrayList<ScanRecord>()
        private var header: String? = null
        private var timing: String? = null
        private var lastCheck = 0L

        suspend fun execute(plan: ScanPlanSource) {
            if (!start()) return

            if (!sweep(plan.discovery())) return
            if (!sweep(plan.engineBase())) return
            if (!sweep(plan.engineDtcReads())) return
            flush()
            val dtcs = sink.dtcs().map { it.uppercase() }.filter { DTC.matches(it) }.distinct()
            if (!sweep(plan.engineMode19(dtcs))) return
            flush()
            if (!sweep(plan.engineMode24(sink.positiveDids(ScanPlan.ENGINE).distinct().sorted()))) return
            flush()
            for (m in foundModules()) if (!sweep(plan.moduleSmart(m))) return
            flush()
            out.emit(ScanStatus.Finished)
        }

        /**
         * The module scan: the same start, then the wide discovery (`22F190` and `1A87` to every address), then the
         * smart sweep of every module that answered either probe, except the engine and the tester, in address order.
         */
        suspend fun executeModules(plan: ScanPlanSource) {
            if (!start()) return
            if (!sweep(plan.moduleDiscovery())) return
            flush()
            for (m in foundModules()) if (!sweep(plan.moduleSmart(m))) return
            flush()
            out.emit(ScanStatus.Finished)
        }

        /**
         * The full module scan: the same start and wide discovery as [executeModules], then every identifier 0000 to
         * FFFF of every module found except the engine, the tester and the cluster (the full cluster scan covers it),
         * in address order with the VSA module last.
         */
        suspend fun executeModulesFull(plan: ScanPlanSource) {
            if (!start()) return
            if (!sweep(plan.moduleDiscovery())) return
            flush()
            for (m in ScanPlan.fullSweepModules(foundModules())) if (!sweep(plan.moduleFull(m))) return
            flush()
            out.emit(ScanStatus.Finished)
        }

        /** [ScanSink.modules] without the engine, the tester and anything that is not a plain address, in address order. */
        private fun foundModules(): List<String> =
            // Discovery's "func" record and anything that is not a plain address fail the MODULE pattern.
            sink.modules().map { it.uppercase() }
                .filter { MODULE.matches(it) && it != ScanPlan.ENGINE && it != TESTER }
                .distinct().sortedBy { it.toInt(16) }

        /** The full cluster sweep: the same start, precondition checks, pausing, batching and resume. */
        suspend fun executeCluster(plan: ScanPlanSource) {
            if (!start()) return
            if (!sweep(plan.moduleFull(ScanPlan.CLUSTER))) return
            flush()
            out.emit(ScanStatus.Finished)
        }

        /**
         * The listen-only test: the same start and parked check, then silent monitoring (`ATCSM1`) and
         * [BusListen.LISTEN_MS] of `ATMA` per [ListenProtocol]; one record each. Nothing else is sent (no recheck:
         * the whole test is shorter than [CHECK_EVERY_MS]). A protocol already stored is skipped on resume. If
         * `ATCSM1` or a protocol's `ATSPx` is not answered `OK`, it stores nothing for that protocol and pauses with
         * [ADAPTER_ERROR].
         * Progress carries the protocol's label as its module.
         */
        suspend fun executeListen() {
            if (!start()) return
            val protocols = ListenProtocol.entries
            val todo = protocols.filter { (BusListen.MODULE to it.request) !in done }
            if (todo.isNotEmpty() && !accepted("ATCSM1")) return adapterRefused()
            for (p in todo) {
                out.emit(ScanStatus.Progress(ScanStep.LISTEN, p.label, p.ordinal, protocols.size))
                // Not switched: no ATMA and no record for this protocol, so a resume asks it again.
                if (!accepted(p.atsp)) return adapterRefused()
                val t = clock()
                val raw = session.monitor(BusListen.LISTEN_MS)
                val heard = BusListen.parse(raw, p.idHexLength).frames > 0
                // One stored row must stay well under Android's 2 MB cursor window, or the screen and export cannot read it.
                val kept = if (raw.length > BusListen.MAX_STORED_CHARS) raw.take(BusListen.MAX_STORED_CHARS) + "\r(truncated)" else raw
                store(ScanRecord(BusListen.MODULE, 0, p.ident, t, p.request, kept, if (heard) "positive" else "no_reply", null))
                flush()
            }
            out.emit(ScanStatus.Progress(ScanStep.LISTEN, protocols.last().label, protocols.size, protocols.size))
            out.emit(ScanStatus.Finished)
        }

        /** True when the adapter answered [cmd] (an AT setting) with `OK`; false for a timeout, `?` or an error. */
        private suspend fun accepted(cmd: String): Boolean {
            val r = session.command(cmd)
            return r is ElmResponse.Lines && r.lines.any { it.trim().equals("OK", ignoreCase = true) }
        }

        /** The adapter refused a setting: keep what is stored and pause with `adapter_error`. */
        private suspend fun adapterRefused() {
            flush()
            out.emit(ScanStatus.Paused(ADAPTER_ERROR))
        }

        /** Resets and sets up the adapter, then checks the car is parked with the engine running. */
        private suspend fun start(): Boolean {
            session.command("ATZ", RESET_TIMEOUT_MS)
            INIT.forEach { session.command(it) }
            return parked()
        }

        fun flush() {
            if (batch.isEmpty()) return
            sink.records(batch.toList())
            batch.clear()
        }

        /** Runs [requests] in order, skipping stored ones; false when the scan paused. */
        private suspend fun sweep(requests: List<ScanRequest>): Boolean {
            if (requests.isEmpty()) return true
            var sent = 0
            for (i in requests.indices) {
                val req = requests[i]
                if ((req.module to req.command) in done) continue
                if (clock() - lastCheck >= CHECK_EVERY_MS && !parked()) return false
                store(request(req))
                if (++sent % BATCH_SIZE == 0) out.emit(ScanStatus.Progress(req.step, req.module, i + 1, requests.size))
            }
            val last = requests.last()
            out.emit(ScanStatus.Progress(last.step, last.module, requests.size, requests.size))
            return true
        }

        private fun store(r: ScanRecord) {
            batch += r
            done += r.module to r.request
            if (batch.size >= BATCH_SIZE) flush()
        }

        /**
         * The precondition: engine running (RPM > 0) and not moving (speed 0). Pauses otherwise. It runs at the
         * normal [SCAN_TIMING], not DISCOVER's short one; the next request's [useTiming] restores the step's timing.
         */
        private suspend fun parked(): Boolean {
            useTiming(SCAN_TIMING)
            useHeader(ENGINE_HEADER)
            val rpm = engineReading("010C", 0x0C, 2)?.let { (it[0] * 256 + it[1]) / 4.0 }
            val speed = if (rpm != null && rpm > 0.0) engineReading("010D", 0x0D, 1)?.get(0) else null
            lastCheck = clock()
            val reason = when {
                rpm == null || rpm <= 0.0 -> "engine_off" // no answer from the engine ECU: treat as not running
                speed == null -> "no_answer" // cannot prove it is parked: do not scan, but do not call it moving
                speed != 0 -> "moving"
                else -> return true
            }
            flush()
            out.emit(ScanStatus.Paused(reason))
            return false
        }

        /** The engine's reply to [cmd], tried up to [CHECK_ATTEMPTS] times; null when it never answered properly. */
        private suspend fun engineReading(cmd: String, pid: Int, bytes: Int): List<Int>? {
            repeat(CHECK_ATTEMPTS) { attemptReading(cmd, pid, bytes)?.let { return it } }
            return null
        }

        private suspend fun attemptReading(cmd: String, pid: Int, bytes: Int): List<Int>? {
            val p = reassembleAll(parseCanLines(lines(session.command(cmd, REQUEST_TIMEOUT_MS).raw)))[ENGINE_RESPONSE]
                ?.lastOrNull() ?: return null
            if (p.size < 2 + bytes || p[0] != 0x41.toByte() || p[1] != pid.toByte()) return null
            return (0 until bytes).map { p[2 + it].toInt() and 0xFF }
        }

        private suspend fun useHeader(h: String) {
            if (h == header) return
            session.command("ATSH$h")
            header = h
        }

        private suspend fun useTiming(step: ScanStep) =
            useTiming(if (step == ScanStep.DISCOVER) DISCOVER_TIMING else SCAN_TIMING)

        private suspend fun useTiming(t: String) {
            if (t == timing) return
            session.command(t)
            timing = t
        }

        private suspend fun request(req: ScanRequest): ScanRecord {
            val t = clock()
            val raw = StringBuilder()
            val result = try {
                useTiming(req.step)
                useHeader(req.header)
                ask(req, raw)
            } catch (e: ForbiddenCommandException) {
                Stored("refused")
            }
            return ScanRecord(req.module, req.service, req.ident, t, req.command, raw.toString(), result.outcome, result.nrc)
        }

        /** Sends [req], retrying a busy module and a late (mismatched) reply; every reply goes into [raw]. */
        private suspend fun ask(req: ScanRequest, raw: StringBuilder): Stored {
            var busyRetries = 0
            var echoRetries = 0
            while (true) {
                val j = exchange(req, raw)
                when {
                    j.outcome == ScanOutcome.Busy && busyRetries < BUSY_RETRIES -> {
                        busyRetries++
                        delay(BUSY_RETRY_DELAY_MS)
                    }
                    j.echoMismatch && echoRetries < ECHO_RETRIES -> echoRetries++
                    else -> return stored(j)
                }
            }
        }

        private fun stored(j: Judged): Stored = if (j.echoMismatch) Stored("adapter_error") else when (val o = j.outcome) {
            ScanOutcome.Positive -> Stored("positive")
            is ScanOutcome.Negative -> Stored("negative", o.nrc)
            ScanOutcome.NoReply -> Stored("no_reply")
            ScanOutcome.AdapterError -> Stored("adapter_error")
            ScanOutcome.Pending -> Stored("negative", NRC_PENDING) // no final reply within PENDING_WAIT_MS
            ScanOutcome.Busy -> Stored("negative", NRC_BUSY) // still busy after BUSY_RETRIES
        }

        /** One send; on NRC 0x78 keeps reading (sending nothing) for the final reply, up to [PENDING_WAIT_MS]. */
        private suspend fun exchange(req: ScanRequest, raw: StringBuilder): Judged {
            val r = session.command(req.command, REQUEST_TIMEOUT_MS)
            raw.append(r.raw)
            if (r is ElmResponse.AdapterError) return Judged(ScanOutcome.AdapterError)
            var text = r.raw
            var j = judge(req, text)
            if (j.outcome != ScanOutcome.Pending) return j
            val deadline = clock() + PENDING_WAIT_MS
            while (j.outcome == ScanOutcome.Pending && clock() < deadline) {
                val more = session.awaitMore(deadline - clock())
                raw.append(more)
                text += more
                j = judge(req, text)
            }
            return j
        }

        /**
         * Judges the reply to [req] from its frames: per responding header the last message counts (so `7F xx 78`
         * then the final reply reads as the final reply), and the best header wins. Engine and module requests
         * accept only the addressed module's frames; discovery accepts any `18DAF1xx`.
         */
        private fun judge(req: ScanRequest, text: String): Judged {
            val ls = lines(text)
            val frames = parseCanLines(ls)
            val target = PHYSICAL_HEADER.matchEntire(req.header)?.groupValues?.get(1)?.toInt(16)
            val accepted = frames.filter {
                it.header ushr 8 == PHYSICAL_RESPONSE &&
                    (req.step == ScanStep.DISCOVER || target == null || (it.header and 0xFF) == target)
            }
            val messages = reassembleAll(accepted)
            if (messages.isEmpty()) {
                // Silence or NO DATA is no reply; anything else (unparseable text, another module's frames) is not.
                val silent = frames.isEmpty() && ls.all { it.equals("NO DATA", ignoreCase = true) }
                return Judged(if (silent) ScanOutcome.NoReply else ScanOutcome.AdapterError)
            }
            return messages.values.map { judgeMessage(req, it.last()) }.minBy { rank(it) }
        }

        private fun judgeMessage(req: ScanRequest, payload: ByteArray): Judged {
            val o = ScanReply.classify(req.service, payload)
            return if (o == ScanOutcome.Positive && !echoMatches(req, payload)) Judged(o, echoMismatch = true) else Judged(o)
        }

        private fun rank(j: Judged): Int = when {
            j.echoMismatch -> 4
            else -> when (j.outcome) {
                ScanOutcome.Positive -> 0
                is ScanOutcome.Negative -> 1
                ScanOutcome.Pending -> 2
                ScanOutcome.Busy -> 3
                ScanOutcome.AdapterError -> 5
                ScanOutcome.NoReply -> 6
            }
        }

        /** Mode 19: byte 1 is the sub-function; for the DTC-addressed ones the next 3 bytes are the requested DTC. */
        private fun echoMatchesMode19(id: String, payload: ByteArray): Boolean {
            val sub = id.take(2).uppercase()
            if (payload.size < 2 || "%02X".format(payload[1].toInt() and 0xFF) != sub) return false
            if (sub !in DTC_ADDRESSED_19) return true
            return payload.size >= 5 && id.length >= 8 &&
                payload.copyOfRange(2, 5).joinToString("") { "%02X".format(it.toInt() and 0xFF) } == id.substring(2, 8).uppercase()
        }

        /** A positive reply must echo the requested DID (22, 24) or PID / identifier byte (01, 02, 06, 09, 19, 21, 1A). */
        private fun echoMatches(req: ScanRequest, payload: ByteArray): Boolean {
            fun byteAt(i: Int) = payload[i].toInt() and 0xFF
            val id = req.ident
            return when (req.service) {
                0x22, 0x24 -> payload.size >= 3 && "%02X%02X".format(byteAt(1), byteAt(2)) == id.uppercase()
                0x19 -> echoMatchesMode19(id, payload)
                0x01, 0x02, 0x06, 0x09, 0x21, 0x1A -> payload.size >= 2 && "%02X".format(byteAt(1)) == id.take(2).uppercase()
                else -> true
            }
        }
    }
}
