package com.fitlogger.obd.scan

import com.fitlogger.obd.parseCanLines
import com.fitlogger.obd.reassembleAll

/** What the scan file's README needs to know about one run, already counted by the exporter. */
data class ScanReadmeInput(
    val exportedAtUtc: String,
    val startedUtc: String,
    val finishedUtc: String?,
    /** `running`, `paused`, `stopped` or `done` (the `scan_run.status`). */
    val status: String,
    /** `moving`, `engine_off`, `no_answer` or `stopped` when the run paused or stopped. */
    val pauseReason: String?,
    val appVersion: String,
    val adapterId: String?,
    val vin: String?,
    val totalRequests: Long,
    /** Request count per outcome (`positive`, `negative`, `no_reply`, `adapter_error`, `refused`). */
    val outcomes: Map<String, Long>,
    /** Rows in `scan_answers.csv`. */
    val answers: Long,
    /** How many distinct addresses (of [DISCOVERY_TARGETS]) discovery has asked so far. */
    val discoveryAsked: Int,
    /** Modules that answered discovery (any reply; for [ScanKind.MODULES] and [ScanKind.MODULES_FULL] either probe), in address order. */
    val modules: List<String>,
    /** Stored requests per module address. */
    val requestsPerModule: Map<String, Long>,
    val transcriptIncluded: Boolean,
    /** What the run asked: the standard Honda scan, the full cluster scan, the module scan, the full module scan or the listen test. */
    val kind: ScanKind = ScanKind.STANDARD,
    /** For a [ScanKind.LISTEN] run: what each listened protocol heard. */
    val listen: List<ListenResult> = emptyList(),
    /**
     * For a [ScanKind.MODULES] or [ScanKind.MODULES_FULL] run: modules with a stored `1A87` discovery row ([ScanPlan.IDENT_PROBE]). That row is
     * extra to the module's planned sweep, so step 2's "asked / planned" count leaves it out.
     */
    val identProbed: Set<String> = emptySet(),
)

/** The README of a Honda scan file, plus the VIN read out of the engine's stored `22F190` reply. */
object ScanReadme {
    /** 255 physical addresses (00 to FF without the tester F1) plus the functional broadcast. */
    const val DISCOVERY_TARGETS = 256

    private const val ENGINE_RESPONSE = 0x18DAF10E
    private const val VIN_LENGTH = 17

    /** (NRC, name, what it means for reading this file). */
    val NRC_TABLE: List<Triple<Int, String, String>> = listOf(
        Triple(0x10, "General reject", "The module refused without saying why."),
        Triple(0x11, "Service not supported", "NOT SUPPORTED: this module does not have that service at all."),
        Triple(0x12, "Sub-function not supported", "NOT SUPPORTED: the service exists but not this variant of it."),
        Triple(0x13, "Incorrect message length or invalid format", "The request was malformed for this module."),
        Triple(0x14, "Response too long", "The answer would not fit."),
        Triple(0x21, "Busy, repeat request", "NOT NOW: the scan retried up to 3 times."),
        Triple(0x22, "Conditions not correct", "NOT NOW: the item may exist but the car is in the wrong state to give it (for example engine, speed or ignition)."),
        Triple(0x31, "Request out of range", "NOT SUPPORTED: that identifier does not exist in this module."),
        Triple(0x33, "Security access denied", "NOT ALLOWED: the item exists but is locked; the scan never tries to unlock anything."),
        Triple(0x78, "Response pending", "NOT NOW: the module is still working; the scan waited up to about 5 seconds for the final answer."),
        Triple(0x7E, "Sub-function not supported in active session", "NOT NOW: it may exist in another diagnostic session, which the scan never opens."),
        Triple(0x7F, "Service not supported in active session", "NOT NOW: it may exist in another diagnostic session, which the scan never opens."),
    )

    /** The 17-character VIN in a stored engine (`18DAF10E`) positive `22F190` reply (62 F1 90, an optional length byte 0x11, 17 ASCII), or null. */
    fun vin(response: String): String? {
        val lines = response.split('\r', '\n').map { it.replace(">", "").trim() }.filter { it.isNotEmpty() }
        val messages = reassembleAll(parseCanLines(lines))[ENGINE_RESPONSE] ?: return null
        for (p in messages) {
            if (p.size < 3 + VIN_LENGTH) continue
            if ((p[0].toInt() and 0xFF) != 0x62 || (p[1].toInt() and 0xFF) != 0xF1 || (p[2].toInt() and 0xFF) != 0x90) continue
            // This Honda puts a length byte (0x11 = 17) before the VIN; other ECUs start the VIN right away.
            val offset = if (p.size >= 4 + VIN_LENGTH && (p[3].toInt() and 0xFF) == VIN_LENGTH) 4 else 3
            val text = String(p, offset, VIN_LENGTH, Charsets.US_ASCII)
            if (text.all { it in '0'..'9' || it in 'A'..'Z' }) return text
        }
        return null
    }

    fun markdown(i: ScanReadmeInput): String = if (i.kind == ScanKind.LISTEN) BusListen.readme(i) else buildString {
        fun count(o: String) = i.outcomes[o] ?: 0L
        val cluster = i.kind == ScanKind.CLUSTER_FULL
        val fullModules = i.kind == ScanKind.MODULES_FULL
        // The full module scan shares the module scan's discovery, so most of its text too.
        val moduleScan = i.kind == ScanKind.MODULES || fullModules
        appendLine(
            when {
                cluster -> "# Fit Logger full cluster scan (odometer search)"
                fullModules -> "# Fit Logger full module scan"
                moduleScan -> "# Fit Logger module scan"
                else -> "# Fit Logger Honda scan"
            },
        )
        appendLine()
        appendLine("Exported ${i.exportedAtUtc} (UTC) by Fit Logger ${i.appVersion}.")
        appendLine()
        appendLine("## What this is")
        appendLine()
        if (cluster) {
            appendLine(
                "A read-only scan of the instrument cluster (module $CLUSTER, answering as 18DAF160) over the OBD port, " +
                    "made to look for the odometer. Fit Logger asked the cluster for every identifier from 0000 to FFFF " +
                    "($CLUSTER_IDENTIFIERS in all) and stored every answer. It only reads: it never changes a setting, " +
                    "clears a code, or writes anything to the car. Only service 22 (read data by identifier) was used. " +
                    "No other module was asked.",
            )
        } else if (fullModules) {
            appendLine(
                "A read-only scan that looks for every computer (module) in the car that answers on the OBD port, and " +
                    "reads every identifier of each one it finds. Step 1 found the modules the same way as the module " +
                    "scan: it asked every physical address 00 to FF (except F1, the scan tool's own address) for its " +
                    "identification in two ways, `22 F190` (read data by identifier F190) and `1A 87` (read ECU " +
                    "identification, the older KWP way some modules use), plus `22 F190` once to the functional broadcast " +
                    "address. Step 2 asked every module that answered either question, except the engine ECU (module " +
                    "$ENGINE, which the Honda scan covers) and the instrument cluster (module $CLUSTER, which the full " +
                    "cluster scan covers), for EVERY identifier from 0000 to FFFF with service 22, $CLUSTER_IDENTIFIERS " +
                    "identifiers per module. The modules were read in address order, except the VSA module " +
                    "(${ScanPlan.VSA}), which was read last. It only reads: it never changes a setting, clears a code, or " +
                    "writes anything to the car. Only services 22 and 1A (both read services) were used.",
            )
        } else if (moduleScan) {
            appendLine(
                "A read-only scan that looks for every computer (module) in the car that answers on the OBD port, and " +
                    "reads each one it finds. Step 1 asked every physical address 00 to FF (except F1, the scan tool's own " +
                    "address) for its identification in two ways: `22 F190` (read data by identifier F190) and `1A 87` " +
                    "(read ECU identification, the older KWP way some modules use), plus `22 F190` once to the functional " +
                    "broadcast address. Step 2 asked every module that answered either question (except the engine ECU, " +
                    "module $ENGINE, which the Honda scan covers) for the common identifier ranges with service 22, " +
                    "${ScanPlan.SMART_RANGES.sumOf { it.last - it.first + 1 }} identifiers per module. It only reads: it " +
                    "never changes a setting, clears a code, or writes anything to the car. Only services 22 and 1A " +
                    "(both read services) were used.",
            )
        } else {
            appendLine(
                "A read-only scan of the car's diagnostic modules over the OBD port. Fit Logger asked each module which " +
                    "diagnostic items it can report and stored every answer. It only reads: it never changes a setting, " +
                    "clears a code, or writes anything to the car. Only these read services were used: 01, 02, 03, 06, 07, " +
                    "09, 0A, 19, 1A, 21, 22 and 24.",
            )
        }
        appendLine()
        appendLine("## The car and the run")
        appendLine()
        val noVin = if (cluster) "not read (this scan asks only the instrument cluster)" else "not read (the engine ECU's 22F190 answer was not stored)"
        appendLine("- Car: 2019 Honda Fit, VIN ${i.vin ?: noVin}")
        appendLine("- Adapter: ${i.adapterId ?: "unknown"}")
        appendLine("- App version: ${i.appVersion}")
        appendLine("- Scan started: ${i.startedUtc} (UTC)")
        appendLine("- Scan ${if (i.finishedUtc != null) "last stopped" else "state recorded"}: ${i.finishedUtc ?: "still running when saved"}${if (i.finishedUtc != null) " (UTC)" else ""}")
        appendLine()
        appendLine("## How far it got")
        appendLine()
        appendLine("Status: **${statusText(i.status)}**${i.pauseReason?.let { " (${pauseText(it)})" } ?: ""}.")
        appendLine()
        if (i.status == "done") {
            appendLine("The scan finished: every planned request was asked.")
        } else {
            appendLine(
                "The scan is not finished, so this file is partial: modules and identifiers that were not reached yet " +
                    "are missing, and that does not mean the car lacks them. Resuming the scan continues where it stopped.",
            )
        }
        appendLine()
        appendLine("- ${i.totalRequests} requests stored: ${count("positive")} positive, ${count("negative")} negative, " +
            "${count("no_reply")} with no reply, ${count("adapter_error")} adapter errors, ${count("refused")} refused by the safety guard.")
        if (moduleScan) {
            appendLine("- Step 1, finding modules: asked ${i.discoveryAsked} of $DISCOVERY_TARGETS addresses; ${i.modules.size} module(s) answered" +
                (if (i.modules.isEmpty()) "." else ": ${i.modules.joinToString(", ")}."))
            val others = if (fullModules) ScanPlan.fullSweepModules(i.modules) else i.modules.filter { it != ENGINE }
            if (others.isEmpty()) {
                appendLine("- Step 2, reading the modules found: none found yet.")
            } else {
                appendLine(
                    if (fullModules) {
                        "- Step 2, reading the modules found (identifiers asked / planned, in the order they are read; the " +
                            "engine ECU $ENGINE is left to the Honda scan and the instrument cluster $CLUSTER to the full cluster scan):"
                    } else {
                        "- Step 2, reading the modules found (identifiers asked / planned; the engine ECU $ENGINE is left to the Honda scan):"
                    },
                )
                for (m in others) appendLine("  - $m: ${moduleAsked(i, m)} / ${modulePlanned(i.kind, m)}")
            }
            appendLine("- Modules the gateway does not expose on the OBD port cannot show up; that is a finding, not a failure.")
        } else if (cluster) {
            appendLine("- The instrument cluster (module $CLUSTER): ${i.requestsPerModule[CLUSTER] ?: 0L} of $CLUSTER_IDENTIFIERS identifiers asked.")
            appendLine(
                "- Nothing is decoded: the odometer, if the cluster reports it on this port, is among the positive " +
                    "replies in `scan_answers.csv`.",
            )
        } else {
            appendLine("- Step 1, finding modules: asked ${i.discoveryAsked} of $DISCOVERY_TARGETS addresses; ${i.modules.size} module(s) answered" +
                (if (i.modules.isEmpty()) "." else ": ${i.modules.joinToString(", ")}."))
            val engine = i.requestsPerModule[ENGINE] ?: 0L
            appendLine("- Step 2, the engine ECU (module $ENGINE): $engine requests stored (the full sweep is roughly 67,000 or more).")
            val others = i.modules.filter { it != ENGINE }
            if (others.isEmpty()) {
                appendLine("- Step 3, the other modules: none found yet.")
            } else {
                appendLine("- Step 3, the other modules (identifiers asked / planned):")
                for (m in others) appendLine("  - $m: ${i.requestsPerModule[m] ?: 0L} / ${ScanPlan.moduleSmart(m).size}")
            }
            appendLine("- Modules the gateway does not expose on the OBD port cannot show up; that is a finding, not a failure.")
        }
        appendLine()
        appendLine("## Files")
        appendLine()
        appendLine("- `scan_replies.csv`: every request, ${i.totalRequests} rows.")
        appendLine("- `scan_answers.csv`: the interesting part, ${i.answers} rows: positive replies, and negative replies except 0x11, 0x12 and 0x31 (\"not supported\").")
        appendLine(
            if (cluster) {
                "- `modules.csv`: the cluster, if it answered its `22 F190` request (positive or negative)."
            } else if (moduleScan) {
                "- `modules.csv`: the modules that answered step 1 (`22 F190` or `1A 87`, positive or negative)."
            } else {
                "- `modules.csv`: the modules that answered step 1 (`22 F190`, positive or negative)."
            },
        )
        appendLine(
            if (i.transcriptIncluded) {
                "- `scan_transcript.jsonl.gz`: the raw adapter transcript of the scan, one JSON object per line, gzip-compressed."
            } else {
                "- No raw adapter transcript was available for this scan, so there is no `scan_transcript.jsonl.gz`."
            },
        )
        appendLine()
        appendLine("## Columns of scan_replies.csv and scan_answers.csv")
        appendLine()
        appendLine("- `run_id`: the scan run in the app's database.")
        appendLine("- `module`: the module address in hex (`0E` is the engine ECU, answering as 18DAF10E; `60` is the instrument cluster, answering as 18DAF160), or `func` for the functional broadcast address 18DB33F1.")
        appendLine("- `service_hex`: the diagnostic service asked, in hex (22 = read data by identifier, 21 and 1A = Honda-style reads, 19 = stored trouble codes, 24 = identifier scaling).")
        appendLine("- `ident`: the identifier asked, in hex (a data identifier, PID, sub-function or parameters, depending on the service).")
        appendLine("- `time_utc`: when the request was sent, UTC, ISO 8601.")
        appendLine("- `request`: the exact command sent, in hex.")
        appendLine("- `response`: the full raw adapter text of the reply (every frame, and every intermediate reply such as response-pending), as received.")
        appendLine("- `outcome`: `positive`, `negative` (see `nrc_hex`), `no_reply`, `adapter_error` or `refused`.")
        appendLine("- `nrc_hex`: the negative response code byte in hex, for `negative` rows only.")
        appendLine()
        appendLine(
            "`modules.csv` has `module`, `header` (the request header that addresses it, `DAxxF1`) and `first_reply` " +
                (if (moduleScan) "(its first raw `22 F190` or `1A 87` reply)." else "(its first raw `22 F190` reply)."),
        )
        appendLine("A raw cell that starts with `=`, `+`, `-` or `@` is prefixed with `'` so spreadsheets do not read it as a formula.")
        appendLine()
        appendLine("## Negative response codes (NRC)")
        appendLine()
        appendLine("A negative reply means the module understood the request and said no. The code says why:")
        appendLine()
        appendLine("| NRC | Name | Meaning |")
        appendLine("| --- | --- | --- |")
        for ((code, name, meaning) in NRC_TABLE) appendLine("| 0x%02X | %s | %s |".format(code, name, meaning))
        appendLine()
        appendLine("Reading tip: 0x11, 0x12 and 0x31 mean \"not supported\"; 0x22 and 0x21 and 0x78 mean \"not now\"; 0x33 means \"not allowed\". Only the last two groups point at things that may exist.")
    }

    private const val ENGINE = ScanPlan.ENGINE
    private const val CLUSTER = ScanPlan.CLUSTER
    private const val CLUSTER_IDENTIFIERS = 0x10000

    /** Identifiers step 2 of a module scan of [kind] plans for [module]: the full sweep's or the smart sweep's size. */
    internal fun modulePlanned(kind: ScanKind, module: String): Int =
        if (kind == ScanKind.MODULES_FULL) ScanPlan.moduleFull(module).size else ScanPlan.moduleSmart(module).size

    /** A module scan's planned identifiers asked of [module]: its stored rows without its `1A87` discovery row. */
    internal fun moduleAsked(i: ScanReadmeInput, module: String): Long =
        ((i.requestsPerModule[module] ?: 0L) - if (module in i.identProbed) 1L else 0L).coerceAtLeast(0L)

    internal fun statusText(s: String) = when (s) {
        "done" -> "finished"
        "paused" -> "paused"
        "stopped" -> "stopped by the owner"
        "running" -> "running, or interrupted when the app was closed"
        else -> s
    }

    internal fun pauseText(r: String) = when (r) {
        "moving" -> "the car moved"
        "engine_off" -> "the engine stopped"
        "no_answer" -> "the engine ECU did not answer the speed check"
        ScanRunner.ADAPTER_ERROR -> "the adapter did not accept a listen setting"
        "stopped" -> "stopped by the owner"
        else -> r
    }
}
