package com.fitlogger.app.scan

import com.fitlogger.app.data.ScanDao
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
    override fun done(): Set<Pair<String, String>> = dao.doneRequests(runId).mapTo(HashSet()) { it.module to it.request }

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
     * share that row (same module and request), so they are never asked twice.
     */
    override fun modules(): List<String> =
        dao.responsesTo(runId, DISCOVERY_REQUEST).flatMap { ScanRunner.respondingModules(it) }.distinct().sorted()

    override fun positiveDids(module: String): List<Int> =
        dao.idents(runId, module, MODE_22, POSITIVE).mapNotNull { id -> id.takeIf { it.length == 4 }?.toIntOrNull(16) }

    override fun dtcs(): List<String> =
        dao.positiveResponses(runId, ScanPlan.ENGINE, DTC_SERVICES).flatMap { ScanRunner.engineDtcs(it) }

    private companion object {
        const val DISCOVERY_REQUEST = "22F190"
        const val MODE_22 = 0x22
        const val POSITIVE = "positive"
        val DTC_SERVICES = listOf(0x03, 0x07, 0x0A)
    }
}
