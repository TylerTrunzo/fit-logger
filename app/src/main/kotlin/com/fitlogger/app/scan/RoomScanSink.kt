package com.fitlogger.app.scan

import com.fitlogger.app.data.ScanDao
import com.fitlogger.app.data.ScanDone
import com.fitlogger.app.data.ScanProbeReply
import com.fitlogger.app.data.ScanReplyEntity
import com.fitlogger.obd.scan.ScanPlan
import com.fitlogger.obd.scan.ScanRecord
import com.fitlogger.obd.scan.ScanRunner
import com.fitlogger.obd.scan.ScanSink

/**
 * Stores one scan run's replies in `scan_reply` and answers the runner's questions from them, so a resumed run
 * continues where the stored rows end. Every call does database I/O: never on the main thread.
 */
class RoomScanSink(private val dao: ScanDao, private val runId: Long) : ScanSink {
    override fun done(): Set<Pair<String, String>> = doneSet(dao.doneRequests(runId))

    /** One `@Insert` of the list: Room runs it in a single transaction. */
    override fun records(batch: List<ScanRecord>) {
        if (batch.isEmpty()) return
        dao.insertReplies(
            batch.map {
                ScanReplyEntity(
                    runId = runId, module = it.module, service = it.service, ident = it.ident, tMs = it.tMs,
                    request = it.request, response = it.response, outcome = it.outcome, nrc = it.nrc,
                )
            },
        )
    }

    /**
     * Every stored `22F190` reply is a discovery row: the engine sweep's and the smart scans' own `22F190` to a module
     * share that row (same module and request), so they are never asked twice. A `1A87` reply counts too, except the
     * engine's (the standard scan's engine 1A sweep): only the module scan probes other addresses with it.
     */
    override fun modules(): List<String> = discoveredModules(dao.repliesTo(runId, PROBES))

    override fun positiveDids(module: String): List<Int> =
        dao.idents(runId, module, MODE_22, POSITIVE).mapNotNull { id -> id.takeIf { it.length == 4 }?.toIntOrNull(16) }

    override fun dtcs(): List<String> =
        dao.positiveResponses(runId, ScanPlan.ENGINE, DTC_SERVICES).flatMap { ScanRunner.engineDtcs(it) }

    companion object {
        private const val MODE_22 = 0x22
        private const val POSITIVE = "positive"
        private val DTC_SERVICES = listOf(0x03, 0x07, 0x0A)
        private val PROBES = listOf(ScanPlan.DISCOVERY_PROBE, ScanPlan.IDENT_PROBE)

        /** Module addresses answering the discovery probes among [rows] ([ScanPlan.isDiscoveryProbe]), in address order. */
        fun discoveredModules(rows: List<ScanProbeReply>): List<String> =
            rows.filter { ScanPlan.isDiscoveryProbe(it.module, it.request) }
                .flatMap { ScanRunner.respondingModules(it.response) }.distinct().sorted()

        /**
         * [rows] as (module, request) pairs, sized up front, with one shared String per distinct module and request:
         * the cursor gives every row its own copies, and a full module scan stores some 330,000 rows over a handful of
         * modules and 65,536 requests.
         */
        fun doneSet(rows: List<ScanDone>): HashSet<Pair<String, String>> {
            val strings = HashMap<String, String>()
            fun shared(v: String) = strings.getOrPut(v) { v }
            val out = HashSet<Pair<String, String>>(rows.size * 4 / 3 + 1)
            for (r in rows) out += shared(r.module) to shared(r.request)
            return out
        }
    }
}
