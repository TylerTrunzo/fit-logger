package com.fitlogger.obd.scan

import java.util.Locale

/**
 * One protocol of the [ScanKind.LISTEN] test: the adapter command that selects it ([atsp]), the stored
 * [ScanRecord.ident], a plain [label] and how many hex characters a frame's CAN ID has with headers on.
 */
enum class ListenProtocol(val atsp: String, val ident: String, val label: String, val idHexLength: Int) {
    /** 11-bit CAN, 500 kbps. */
    CAN11("ATSP6", "listen_11bit", "11-bit", 3),

    /** 29-bit CAN, 500 kbps. */
    CAN29("ATSP7", "listen_29bit", "29-bit", 8),
    ;

    /** The stored [ScanRecord.request]: the protocol command, then the monitor command. */
    val request: String get() = "$atsp ATMA"

    companion object {
        fun ofIdent(ident: String): ListenProtocol? = entries.firstOrNull { it.ident == ident }
    }
}

/**
 * What one listen heard: [frames] in all, frames per CAN ID ([ids], ID in upper-case hex, sorted), whether the
 * adapter said `BUFFER FULL` (it could not keep up, so frames were lost) and whether it said `NO DATA`.
 */
data class ListenSummary(val frames: Int, val ids: Map<String, Int>, val bufferFull: Boolean, val noData: Boolean)

/** One listened protocol and what it heard. */
data class ListenResult(val protocol: ListenProtocol, val summary: ListenSummary)

/**
 * The listen-only test: with silent monitoring (`ATCSM1`) the adapter sends nothing onto the car's bus and never
 * acknowledges a frame; it only reports what the car itself broadcasts on the OBD port.
 */
object BusListen {
    /** The record's [ScanRecord.module]. */
    const val MODULE = "bus"

    /** How long each protocol is listened to. */
    const val LISTEN_MS = 15_000L
    /** The most text one listen window stores (one database row); more is cut with a `(truncated)` line. */
    const val MAX_STORED_CHARS = 1_000_000

    /** Longest CAN data field (8 bytes) in hex characters. */
    private const val MAX_DATA_HEX = 16

    private fun isHex(c: Char) = c in '0'..'9' || c in 'A'..'F'

    /**
     * Counts the frames in raw `ATMA` text. With headers on (`ATH1`) and spaces off (`ATS0`) a frame line is hex only:
     * the first [idHexLength] characters (3 for 11-bit, 8 for 29-bit) are the CAN ID, then up to 8 data bytes.
     * The prompt, blank lines, `SEARCHING...`, `STOPPED`, `?`, `NO DATA`, `BUFFER FULL`, `CAN ERROR`, echoed
     * commands and any other text are not frames.
     */
    fun parse(raw: String, idHexLength: Int): ListenSummary {
        val ids = java.util.TreeMap<String, Int>()
        var frames = 0
        var bufferFull = false
        var noData = false
        for (part in raw.split('\r', '\n')) {
            val line = part.replace(">", "").trim().uppercase(Locale.ROOT)
            if (line.isEmpty()) continue
            if ("BUFFER FULL" in line) {
                bufferFull = true
                continue
            }
            if (line == "NO DATA") {
                noData = true
                continue
            }
            val hex = line.replace(" ", "")
            val data = hex.length - idHexLength
            if (!hex.all(::isHex) || data < 0 || data % 2 != 0 || data > MAX_DATA_HEX) continue
            frames++
            ids.merge(hex.substring(0, idHexLength), 1, Int::plus)
        }
        return ListenSummary(frames, ids, bufferFull, noData)
    }

    /** The parsed results of a run's stored listen records (ident, raw response), in protocol order; others skipped. */
    fun results(records: List<Pair<String, String>>): List<ListenResult> =
        records.mapNotNull { (ident, raw) -> ListenProtocol.ofIdent(ident)?.let { ListenResult(it, parse(raw, it.idHexLength)) } }
            .distinctBy { it.protocol }.sortedBy { it.protocol.ordinal }

    /**
     * The rows of `bus_listen.csv` (header first): per protocol an `all` row with its total, then one row per CAN ID,
     * each with `frames_per_s` over [LISTEN_MS].
     */
    fun csvRows(results: List<ListenResult>): List<List<String>> {
        val rows = mutableListOf(listOf("protocol", "id", "frames", "frames_per_s"))
        for (r in results) {
            rows += listOf(r.protocol.label, "all", r.summary.frames.toString(), rate(r.summary.frames))
            for ((id, n) in r.summary.ids) rows += listOf(r.protocol.label, id, n.toString(), rate(n))
        }
        return rows
    }

    private fun rate(frames: Int): String = String.format(Locale.ROOT, "%.2f", frames * 1000.0 / LISTEN_MS)

    private fun n(v: Int): String = String.format(Locale.US, "%,d", v)

    /** Distinct CAN IDs over all protocols. */
    fun senders(results: List<ListenResult>): Int = results.sumOf { it.summary.ids.size }

    /**
     * The plain result line: `Heard 4,812 messages from 37 senders (11-bit: 4,812 · 29-bit: 0)`, or
     * `The car sent nothing on this plug.` when both protocols were heard and nothing came; null before anything
     * was stored. A protocol not listened to yet reads `not yet`.
     */
    fun resultText(results: List<ListenResult>): String? {
        if (results.isEmpty()) return null
        val total = results.sumOf { it.summary.frames }
        val all = results.map { it.protocol }.toSet() == ListenProtocol.entries.toSet()
        if (total == 0 && all) return "The car sent nothing on this plug."
        val parts = ListenProtocol.entries.joinToString(" · ") { p ->
            "${p.label}: " + (results.firstOrNull { it.protocol == p }?.let { n(it.summary.frames) } ?: "not yet")
        }
        val senders = senders(results)
        val lost = if (results.any { it.summary.bufferFull }) " Some messages were missed (the adapter's buffer was full)." else ""
        return "Heard ${n(total)} message${if (total == 1) "" else "s"} from ${n(senders)} sender${if (senders == 1) "" else "s"} ($parts).$lost"
    }

    /** The README of a [ScanKind.LISTEN] scan file. */
    fun readme(i: ScanReadmeInput): String = buildString {
        appendLine("# Fit Logger listen test")
        appendLine()
        appendLine("Exported ${i.exportedAtUtc} (UTC) by Fit Logger ${i.appVersion}.")
        appendLine()
        appendLine("## What this is")
        appendLine()
        appendLine(
            "A listen-only test: does the car broadcast its own CAN messages on the OBD port? With the car parked and " +
                "the engine running, Fit Logger put the adapter into silent monitoring (`ATCSM1`, so it never even " +
                "acknowledges a frame) and listened for ${LISTEN_MS / 1000} seconds on 11-bit CAN at 500 kbps " +
                "(`ATSP6`), then ${LISTEN_MS / 1000} seconds on 29-bit CAN at 500 kbps (`ATSP7`), with `ATMA` " +
                "(monitor all). Nothing was sent to the car during the test; before it the app only asked the engine " +
                "for RPM and speed (010C, 010D) to check the car was parked with the engine running.",
        )
        appendLine()
        appendLine("## The car and the run")
        appendLine()
        appendLine("- Car: 2019 Honda Fit")
        appendLine("- Adapter: ${i.adapterId ?: "unknown"}")
        appendLine("- App version: ${i.appVersion}")
        appendLine("- Test started: ${i.startedUtc} (UTC)")
        appendLine("- Status: **${ScanReadme.statusText(i.status)}**${i.pauseReason?.let { " (${ScanReadme.pauseText(it)})" } ?: ""}")
        appendLine()
        appendLine("## What it heard")
        appendLine()
        val r = i.listen
        resultText(r)?.let { appendLine(it) } ?: appendLine("Nothing was stored yet: the test did not get to listen.")
        appendLine()
        for (p in ListenProtocol.entries) {
            val s = r.firstOrNull { it.protocol == p }?.summary
            if (s == null) {
                appendLine("- ${p.label} CAN (`${p.atsp}`): not listened to yet.")
            } else {
                appendLine(
                    "- ${p.label} CAN (`${p.atsp}`): ${s.frames} messages from ${s.ids.size} CAN IDs, ${rate(s.frames)} per second" +
                        (if (s.bufferFull) "; the adapter reported BUFFER FULL, so some messages were missed" else "") + ".",
                )
            }
        }
        appendLine()
        appendLine(
            "If nothing was heard, the car's own traffic does not reach the OBD port (a gateway keeps it inside the " +
                "car); the port then only answers diagnostic requests. That is a finding, not a failure.",
        )
        appendLine()
        appendLine("## Files")
        appendLine()
        appendLine("- `bus_listen.csv`: per protocol, an `all` row with its total, then one row per CAN ID heard.")
        appendLine("  Columns: `protocol` (`11-bit` or `29-bit`), `id` (the CAN ID in hex, or `all`), `frames` (messages heard in ${LISTEN_MS / 1000} s), `frames_per_s`.")
        appendLine("- `scan_replies.csv`: one row per protocol; `request` is the commands (`ATSP6 ATMA`), `response` the full raw text the adapter printed, `outcome` `positive` if any message was heard, else `no_reply`.")
        appendLine("- `scan_answers.csv`: the protocols that heard something. `modules.csv` is empty for this test.")
        appendLine(
            if (i.transcriptIncluded) {
                "- `scan_transcript.jsonl.gz`: the raw adapter transcript, one JSON object per line, gzip-compressed."
            } else {
                "- No raw adapter transcript was available, so there is no `scan_transcript.jsonl.gz`."
            },
        )
        appendLine()
        appendLine("Frame lines are hex with no spaces: the first 3 (11-bit) or 8 (29-bit) characters are the CAN ID, the rest the data bytes.")
    }
}
