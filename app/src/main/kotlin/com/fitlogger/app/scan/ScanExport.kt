package com.fitlogger.app.scan

import com.fitlogger.app.data.ScanDao
import com.fitlogger.app.data.ScanReplyEntity
import com.fitlogger.app.data.ScanRunEntity
import com.fitlogger.obd.export.Csv
import com.fitlogger.obd.scan.BusListen
import com.fitlogger.obd.scan.ScanKind
import com.fitlogger.obd.scan.ScanPlan
import com.fitlogger.obd.scan.ScanReadme
import com.fitlogger.obd.scan.ScanReadmeInput
import com.fitlogger.obd.scan.ScanRunner
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Where the scan file reads from. [replies] is streamed (about 100,000 rows) and may be asked for more than once. */
interface ScanExportSource {
    fun run(runId: Long): ScanRunEntity

    fun replies(runId: Long): Sequence<ScanReplyEntity>
}

/** What a written scan file holds; [vin] is the VIN decoded from the engine's stored `22F190` reply, if there was one. */
data class ScanExportResult(val vin: String?, val replies: Long, val answers: Long, val modules: Int)

/** The database as an export source: replies are read a page at a time, never all at once. */
class RoomScanExportSource(private val dao: ScanDao) : ScanExportSource {
    override fun run(runId: Long): ScanRunEntity = dao.run(runId) ?: throw IllegalStateException("scan run $runId not found")

    override fun replies(runId: Long): Sequence<ScanReplyEntity> = sequence {
        var after = 0L
        while (true) {
            val page = dao.repliesAfter(runId, after, PAGE)
            if (page.isEmpty()) break
            yieldAll(page)
            after = page.last().id
            if (page.size < PAGE) break
        }
    }

    private companion object {
        const val PAGE = 2_000
    }
}

/**
 * Writes the scan file: `scan_replies.csv`, `scan_answers.csv`, `modules.csv`, `README.md` and, when [transcript]
 * exists, `scan_transcript.jsonl.gz`; a [ScanKind.LISTEN] run adds `bus_listen.csv`. Rows are streamed from [source] (one pass for each CSV), so memory stays flat.
 * Blocking I/O: call it off the main thread.
 */
class ScanExport(private val source: ScanExportSource, private val clock: () -> Long = System::currentTimeMillis) {
    private class Found(val module: String, val header: String, val firstReply: String)

    fun writeZip(out: OutputStream, runId: Long, transcript: File?): ScanExportResult {
        val run = source.run(runId)
        val kind = ScanKind.of(run.kind)
        val listenRaw = ArrayList<Pair<String, String>>()
        val zip = ZipOutputStream(NonClosingStream(out))
        val entry = NonClosingStream(zip)

        var total = 0L
        val outcomes = HashMap<String, Long>()
        val perModule = HashMap<String, Long>()
        val discovered = HashSet<String>()
        val found = LinkedHashMap<String, Found>()
        val identProbed = HashSet<String>()
        var vin: String? = null

        zip.putNextEntry(ZipEntry(REPLIES))
        csv(entry, source.replies(runId)) { r ->
            total++
            outcomes.merge(r.outcome, 1L, Long::plus)
            perModule.merge(r.module, 1L, Long::plus)
            // A module answering either discovery probe (22F190, or the module scan's 1A87) is found.
            if (ScanPlan.isDiscoveryProbe(r.module, r.request)) {
                for (m in ScanRunner.respondingModules(r.response)) found.getOrPut(m) { Found(m, "DA${m}F1", r.response) }
                if (r.request.equals(ScanPlan.IDENT_PROBE, ignoreCase = true)) identProbed += r.module
            }
            if (kind == ScanKind.LISTEN && r.module == BusListen.MODULE) listenRaw += r.ident to r.response
            if (r.request == DISCOVERY) {
                discovered += r.module
                if (vin == null && r.module == ENGINE && r.outcome == POSITIVE) vin = ScanReadme.vin(r.response)
            }
        }
        zip.closeEntry()

        var answers = 0L
        zip.putNextEntry(ZipEntry(ANSWERS))
        csv(entry, source.replies(runId).filter { isAnswer(it) }) { answers++ }
        zip.closeEntry()

        zip.putNextEntry(ZipEntry(MODULES))
        BufferedWriter(OutputStreamWriter(entry, Charsets.UTF_8)).also { w ->
            w.write(Csv.line(listOf("module", "header", "first_reply")) + Csv.EOL)
            for (m in found.keys.sorted()) found.getValue(m).let { w.write(Csv.line(listOf(it.module, it.header, it.firstReply)) + Csv.EOL) }
            w.flush()
        }
        zip.closeEntry()

        val listen = BusListen.results(listenRaw)
        if (kind == ScanKind.LISTEN) {
            zip.putNextEntry(ZipEntry(BUS_LISTEN))
            BufferedWriter(OutputStreamWriter(entry, Charsets.UTF_8)).also { w ->
                for (row in BusListen.csvRows(listen)) w.write(Csv.line(row) + Csv.EOL)
                w.flush()
            }
            zip.closeEntry()
        }

        val finalVin = run.vin ?: vin
        val hasTranscript = transcript != null && transcript.isFile
        zip.putNextEntry(ZipEntry(README))
        entry.write(
            ScanReadme.markdown(
                ScanReadmeInput(
                    exportedAtUtc = utc(clock()), startedUtc = utc(run.startedMs), finishedUtc = run.finishedMs?.let(::utc),
                    status = run.status, pauseReason = run.pauseReason, appVersion = run.appVersion, adapterId = run.adapterId,
                    vin = finalVin, totalRequests = total, outcomes = outcomes, answers = answers, discoveryAsked = discovered.size,
                    modules = found.keys.sorted(), requestsPerModule = perModule, transcriptIncluded = hasTranscript,
                    kind = kind, listen = listen, identProbed = identProbed,
                ),
            ).toByteArray(Charsets.UTF_8),
        )
        zip.closeEntry()

        if (hasTranscript) {
            zip.putNextEntry(ZipEntry(TRANSCRIPT))
            GZIPOutputStream(entry, 64 * 1024).use { gz -> transcript!!.inputStream().use { it.copyTo(gz, 64 * 1024) } }
            zip.closeEntry()
        }
        zip.finish()
        out.flush()
        return ScanExportResult(finalVin, total, answers, found.size)
    }

    private fun csv(out: OutputStream, rows: Sequence<ScanReplyEntity>, each: (ScanReplyEntity) -> Unit) {
        val w = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8), 64 * 1024)
        w.write(Csv.line(HEADER) + Csv.EOL)
        for (r in rows) {
            each(r)
            w.write(Csv.line(listOf(r.runId, r.module, "%02X".format(r.service), r.ident, utc(r.tMs), r.request, r.response, r.outcome, r.nrc?.let { "%02X".format(it) })))
            w.write(Csv.EOL)
        }
        w.flush()
    }

    /** Wraps a stream whose owner closes it: close only flushes. */
    private class NonClosingStream(private val inner: OutputStream) : OutputStream() {
        override fun write(b: Int) = inner.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = inner.write(b, off, len)
        override fun flush() = inner.flush()
        override fun close() = inner.flush()
    }

    companion object {
        const val REPLIES = "scan_replies.csv"
        const val ANSWERS = "scan_answers.csv"
        const val MODULES = "modules.csv"
        const val README = "README.md"
        const val TRANSCRIPT = "scan_transcript.jsonl.gz"
        const val BUS_LISTEN = "bus_listen.csv"
        val HEADER = listOf("run_id", "module", "service_hex", "ident", "time_utc", "request", "response", "outcome", "nrc_hex")

        private const val DISCOVERY = ScanPlan.DISCOVERY_PROBE
        private const val ENGINE = "0E"
        private const val POSITIVE = "positive"
        private val NOT_SUPPORTED = setOf(0x11, 0x12, 0x31)
        private val UTC_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)
        private val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")

        /** Positive replies, and negative ones that are not "not supported" (0x11, 0x12, 0x31). */
        fun isAnswer(r: ScanReplyEntity): Boolean = when (r.outcome) {
            POSITIVE -> true
            "negative" -> r.nrc !in NOT_SUPPORTED
            else -> false
        }

        private fun utc(ms: Long): String = UTC_FMT.format(Instant.ofEpochMilli(ms))

        /**
         * `honda-scan-<local date of the run's start>.zip` (`honda-cluster-scan-…` for a [ScanKind.CLUSTER_FULL] run,
         * `honda-module-scan-…` for a [ScanKind.MODULES] run, `honda-full-module-scan-…` for a [ScanKind.MODULES_FULL]
         * run, `honda-listen-…` for a [ScanKind.LISTEN] run);
         * with `-2`, `-3`, … when a file of that name is in [taken].
         */
        fun fileName(startedMs: Long, zone: ZoneId, taken: Set<String>, kind: ScanKind = ScanKind.STANDARD): String {
            val prefix = when (kind) {
                ScanKind.STANDARD -> "honda-scan-"
                ScanKind.CLUSTER_FULL -> "honda-cluster-scan-"
                ScanKind.MODULES -> "honda-module-scan-"
                ScanKind.MODULES_FULL -> "honda-full-module-scan-"
                ScanKind.LISTEN -> "honda-listen-"
            }
            val base = prefix + DAY.format(Instant.ofEpochMilli(startedMs).atZone(zone))
            var name = "$base.zip"
            var n = 2
            while (name in taken) name = "$base-${n++}.zip"
            return name
        }
    }
}
