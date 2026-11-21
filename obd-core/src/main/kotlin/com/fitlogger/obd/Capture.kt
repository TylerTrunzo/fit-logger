package com.fitlogger.obd

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import java.io.IOException
import java.time.Instant

data class CaptureConfig(val batteryEveryMs: Long = 30_000, val maxPidsPerRequest: Int = 6)

sealed interface CaptureStatus {
    data object Initializing : CaptureStatus
    data class Discovered(val report: DiscoveryReport) : CaptureStatus
    data class Polling(val requests: Long, val requestsPerSec: Double, val lastError: String?) : CaptureStatus
    data class Ended(val reason: String) : CaptureStatus
}

/**
 * The test-drive loop: discovery, once-per-trip reads, then round-robin polling of every supported
 * Mode 01 PID until the collector cancels or the link dies. Everything lands in the transcript.
 */
object Capture {
    private const val SILENCE_LIMIT_MS = 30_000L
    private const val POLLING_EMIT_MS = 1_000L
    private const val ERROR_BACKOFF_MS = 200L

    fun run(
        transport: Transport,
        sink: TranscriptSink,
        clock: () -> Long,
        config: CaptureConfig = CaptureConfig(),
    ): Flow<CaptureStatus> = flow {
        val start = clock()
        try {
            emit(CaptureStatus.Initializing)
            runCapture(transport, sink, clock, config, start)
        } catch (e: IOException) {
            endNote(sink, clock, start, "connection lost: ${e.message}")
            throw e
        } catch (e: CancellationException) {
            endNote(sink, clock, start, "cancelled")
            throw e
        } finally {
            // Also runs on collector cancellation; none of these suspend.
            runCatching { sink.flush() }
            runCatching { sink.close() }
            runCatching { transport.close() }
        }
    }.catch { e ->
        // Upstream only: exceptions thrown by the collector never reach this operator.
        if (e is IOException) emit(CaptureStatus.Ended("connection lost: ${e.message}")) else throw e
    }

    private fun note(sink: TranscriptSink, clock: () -> Long, start: Long, text: String) {
        val now = clock()
        sink.record(TranscriptEntry(now - start, Instant.ofEpochMilli(now).toString(), Dir.NOTE, text))
    }

    private fun endNote(sink: TranscriptSink, clock: () -> Long, start: Long, reason: String) {
        runCatching { note(sink, clock, start, "capture ended: $reason") }
    }

    /** One-line form of an adapter reply for display: no CR/LF/prompt characters, whitespace collapsed. */
    private fun oneLine(raw: String): String =
        raw.replace(Regex("[\\r\\n>]+"), " ").replace(Regex("\\s+"), " ").trim().ifEmpty { "no reply" }

    private suspend fun FlowCollector<CaptureStatus>.runCapture(
        transport: Transport,
        sink: TranscriptSink,
        clock: () -> Long,
        config: CaptureConfig,
        start: Long,
    ) {
        suspend fun FlowCollector<CaptureStatus>.end(reason: String) {
            endNote(sink, clock, start, reason)
            emit(CaptureStatus.Ended(reason))
        }
        val session = ElmSession(transport, sink, clock)
        val report = Discovery.run(session, clock)
        val now = clock()
        sink.record(
            TranscriptEntry(
                now - start, Instant.ofEpochMilli(now).toString(), Dir.NOTE,
                Json.encodeToString(DiscoveryReport.serializer(), report),
            ),
        )
        emit(CaptureStatus.Discovered(report))
        if (report.ecus.isEmpty()) {
            end("no ECUs responded")
            return
        }

        var lastHeader: Int? = null
        suspend fun select(ecu: EcuInfo) {
            val headerCmd = requestHeaderCommand(ecu.responseHeader)
            if (lastHeader != ecu.responseHeader) {
                session.command(headerCmd)
                lastHeader = ecu.responseHeader
            }
        }

        for (ecu in report.ecus) {
            select(ecu)
            session.command("0101")
            if (0x41 in ecu.mode01Pids) session.command("0141")
            session.command("03")
            session.command("07")
            session.command("0A")
            ecu.mode06Mids.sorted().forEach { session.command("06%02X".format(it)) }
            ecu.mode09Pids.sorted().forEach { session.command("09%02X".format(it)) }
        }

        // Discovery and the once-reads leave an arbitrary header selected; start polling from a known state.
        lastHeader = null
        val perRequest = if (report.multiPidSupported) config.maxPidsPerRequest.coerceAtLeast(1) else 1
        val pidsByEcu = report.ecus.map { ecu -> ecu to ecu.mode01Pids.sorted() }
        // ECUs that rejected a multi-PID request and are now polled one PID at a time.
        val singleOnly = HashSet<Int>()
        if (pidsByEcu.all { it.second.isEmpty() }) {
            end("no Mode 01 PIDs supported")
            return
        }

        val pollStart = clock()
        var lastLinesAt = pollStart
        var lastBatteryAt: Long? = null
        var requests = 0L
        var lastEmitAt = pollStart
        var lastEmitRequests = 0L
        var lastError: String? = null

        emit(CaptureStatus.Polling(0, 0.0, null))
        while (true) {
            var roundGotLines = false
            var roundHadError = false
            for ((ecu, pids) in pidsByEcu) {
                val chunks = pids.chunked(if (ecu.responseHeader in singleOnly) 1 else perRequest)
                for (chunk in chunks) {
                    val t = clock()
                    if (lastBatteryAt == null || t - lastBatteryAt!! >= config.batteryEveryMs) {
                        lastBatteryAt = t
                        session.command("ATRV")
                    }
                    select(ecu)
                    var reply = session.command("01" + chunk.joinToString("") { "%02X".format(it) })
                    requests++
                    if (reply !is ElmResponse.Lines && chunk.size > 1) {
                        // The ECU may not accept multi-PID requests: retry this chunk's PIDs one by one right away.
                        var anySingleOk = false
                        for (pid in chunk) {
                            val single = session.command("01%02X".format(pid))
                            requests++
                            if (single is ElmResponse.Lines) {
                                anySingleOk = true
                                reply = single
                            } else if (!anySingleOk) {
                                reply = single
                            }
                        }
                        if (anySingleOk && singleOnly.add(ecu.responseHeader)) {
                            note(
                                sink, clock, start,
                                "ECU %s: multi-PID request failed, switching to single PIDs".format(headerName(ecu.responseHeader)),
                            )
                        }
                    }
                    val after = clock()
                    if (reply is ElmResponse.Lines) {
                        lastLinesAt = after
                        roundGotLines = true
                    } else {
                        roundHadError = true
                        lastError = oneLine(reply.raw)
                        if (after - lastLinesAt >= SILENCE_LIMIT_MS) {
                            end("car stopped responding")
                            return
                        }
                    }
                    if (after - lastEmitAt >= POLLING_EMIT_MS) {
                        val rate = (requests - lastEmitRequests) * 1000.0 / (after - lastEmitAt)
                        emit(CaptureStatus.Polling(requests, rate, lastError))
                        lastEmitAt = after
                        lastEmitRequests = requests
                    }
                }
            }
            if (!roundHadError) lastError = null
            // A round of pure failures must not spin; this also lets the silence limit elapse on a dead link.
            if (!roundGotLines) delay(ERROR_BACKOFF_MS)
        }
    }
}
