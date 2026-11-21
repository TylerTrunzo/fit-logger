package com.fitlogger.obd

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
        try {
            emit(CaptureStatus.Initializing)
            runCapture(transport, sink, clock, config)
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

    private suspend fun FlowCollector<CaptureStatus>.runCapture(
        transport: Transport,
        sink: TranscriptSink,
        clock: () -> Long,
        config: CaptureConfig,
    ) {
        val start = clock()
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
            emit(CaptureStatus.Ended("no ECUs responded"))
            return
        }

        var lastHeader: Int? = null
        suspend fun select(ecu: EcuInfo) {
            val req = ecu.responseHeader - 8
            if (lastHeader != req) {
                session.command("ATSH%03X".format(req))
                lastHeader = req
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
        val plan = report.ecus.map { ecu -> ecu to ecu.mode01Pids.sorted().chunked(perRequest) }
        if (plan.all { it.second.isEmpty() }) {
            emit(CaptureStatus.Ended("no Mode 01 PIDs supported"))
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
            for ((ecu, chunks) in plan) {
                for (chunk in chunks) {
                    val t = clock()
                    if (lastBatteryAt == null || t - lastBatteryAt!! >= config.batteryEveryMs) {
                        lastBatteryAt = t
                        session.command("ATRV")
                    }
                    select(ecu)
                    val reply = session.command("01" + chunk.joinToString("") { "%02X".format(it) })
                    requests++
                    val after = clock()
                    if (reply is ElmResponse.Lines) {
                        lastLinesAt = after
                        roundGotLines = true
                    } else {
                        lastError = reply.raw
                        if (after - lastLinesAt >= SILENCE_LIMIT_MS) {
                            emit(CaptureStatus.Ended("car stopped responding"))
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
            // A round of pure failures must not spin; this also lets the silence limit elapse on a dead link.
            if (!roundGotLines) delay(ERROR_BACKOFF_MS)
        }
    }
}
