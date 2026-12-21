package com.fitlogger.app.scan

import com.fitlogger.app.data.ScanReplyEntity
import com.fitlogger.app.data.ScanRunEntity
import com.fitlogger.obd.scan.ScanKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipInputStream

class ScanExportTest {
    private val started = Instant.parse("2026-11-20T10:00:00Z").toEpochMilli()

    private fun run(status: String = "done", pause: String? = null, vin: String? = null, kind: String? = null) = ScanRunEntity(
        id = 7, startedMs = started, finishedMs = started + 3_600_000, appVersion = "0.3.0", adapterId = "00:04:3E:AA:BB:CC",
        vin = vin, status = status, pauseReason = pause, kind = kind,
    )

    private var nextId = 1L
    private fun reply(module: String, service: Int, ident: String, request: String, response: String, outcome: String, nrc: Int? = null) =
        ScanReplyEntity(nextId++, 7, module, service, ident, started + nextId * 10, request, response, outcome, nrc)

    // 62 F1 90 + "JHMGK5H55KX000001" as one ISO-TP message from the engine ECU.
    private val vinResponse = "18DAF10E101462F1904A484D\r18DAF10E21474B354835354B\r18DAF10E2258303030303031\r\r>"

    private fun rows() = listOf(
        reply("0E", 0x22, "F190", "22F190", vinResponse, "positive"),
        reply("28", 0x22, "F190", "22F190", "18DAF128037F2211\r\r>", "negative", 0x11),
        reply("30", 0x22, "F190", "22F190", "NO DATA\r\r>", "no_reply"),
        reply("0E", 0x22, "0001", "220001", "18DAF10E037F2211", "negative", 0x11),
        reply("0E", 0x22, "0002", "220002", "18DAF10E037F2212", "negative", 0x12),
        reply("0E", 0x22, "0003", "220003", "18DAF10E037F2231", "negative", 0x31),
        reply("0E", 0x22, "0004", "220004", "18DAF10E037F2222", "negative", 0x22),
        reply("0E", 0x22, "0005", "220005", "18DAF10E037F2233", "negative", 0x33),
        reply("0E", 0x22, "0006", "220006", "?\r\r>", "adapter_error"),
        reply("0E", 0x01, "0C", "010C", "18DAF10E04410C1AF8", "positive"),
    )

    private class Source(val run: ScanRunEntity, val rows: () -> Sequence<ScanReplyEntity>) : ScanExportSource {
        override fun run(runId: Long) = run
        override fun replies(runId: Long) = rows()
    }

    private fun zipOf(src: ScanExportSource, transcript: File?): Map<String, ByteArray> {
        val out = ByteArrayOutputStream()
        ScanExport(src).writeZip(out, 7, transcript)
        val map = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                map[e.name] = z.readBytes()
            }
        }
        return map
    }

    private fun text(m: Map<String, ByteArray>, name: String) = String(m.getValue(name), Charsets.UTF_8)

    @Test
    fun zipHasAllEntries(@TempDir dir: File) {
        val transcript = File(dir, "7.jsonl").apply { writeText("{\"t\":1}\n{\"t\":2}\n") }
        val src = Source(run()) { rows().asSequence() }
        val z = zipOf(src, transcript)
        assertEquals(
            listOf("scan_replies.csv", "scan_answers.csv", "modules.csv", "README.md", "scan_transcript.jsonl.gz"),
            z.keys.toList(),
        )
        val replies = text(z, "scan_replies.csv").split("\r\n")
        assertEquals("run_id,module,service_hex,ident,time_utc,request,response,outcome,nrc_hex", replies[0])
        assertEquals(1 + rows().size + 1, replies.size) // header + rows + trailing empty after the last CRLF
        assertTrue(replies[1].startsWith("7,0E,22,F190,2026-11-20T10:00:00."))
        assertTrue(replies.any { it.endsWith(",negative,11") })
        assertEquals("run_id,module,service_hex,ident,time_utc,request,response,outcome,nrc_hex", text(z, "scan_answers.csv").lineSequence().first().trim())
        val modules = text(z, "modules.csv").split("\r\n")
        assertEquals("module,header,first_reply", modules[0])
        assertTrue(modules.any { it.startsWith("0E,DA0EF1,") })
        assertTrue(modules.any { it.startsWith("28,DA28F1,") }) // a negative reply still means a module lives there
        assertFalse(modules.any { it.startsWith("30,") }) // no answer: not a module
        val readme = text(z, "README.md")
        assertTrue("JHMGK5H55KX000001" in readme)
        assertTrue("0x78" in readme && "0x7E" in readme && "0x33" in readme)
        assertEquals("{\"t\":1}\n{\"t\":2}\n", GZIPInputStream(ByteArrayInputStream(z.getValue("scan_transcript.jsonl.gz"))).readBytes().decodeToString())
    }

    @Test
    fun noTranscriptNoEntry() {
        val z = zipOf(Source(run()) { rows().asSequence() }, null)
        assertFalse("scan_transcript.jsonl.gz" in z)
        assertFalse(z.isEmpty())
        assertTrue("no raw adapter transcript" in text(z, "README.md").lowercase())
    }

    @Test
    fun answersFilterDropsNotSupported() {
        val z = zipOf(Source(run()) { rows().asSequence() }, null)
        val answers = text(z, "scan_answers.csv").split("\r\n").filter { it.isNotEmpty() }.drop(1)
        val idents = answers.map { it.split(",")[3] }
        // positive F190 and 010C, NRC 0x22 and 0x33 stay; 0x11, 0x12, 0x31, no_reply and adapter_error go.
        assertEquals(listOf("F190", "0004", "0005", "0C"), idents)
    }

    @Test
    fun partialScanSaysHowFar() {
        val z = zipOf(Source(run(status = "paused", pause = "moving")) { rows().asSequence() }, null)
        val readme = text(z, "README.md")
        assertTrue("paused" in readme.lowercase())
        assertTrue("the car moved" in readme)
        assertTrue("not finished" in readme.lowercase())
        assertTrue("10 requests" in readme) // total stored
        assertTrue("3 of 256" in readme) // discovery asked 3 addresses so far
        assertTrue("0.3.0" in readme && "00:04:3E:AA:BB:CC" in readme)
        assertTrue("read-only" in readme.lowercase() || "only reads" in readme.lowercase())
    }

    @Test
    fun finishedScanSaysSo() {
        val readme = text(zipOf(Source(run()) { rows().asSequence() }, null), "README.md")
        assertTrue("finished" in readme.lowercase())
        assertFalse("not finished" in readme.lowercase())
    }

    @Test
    fun vinComesFromTheEngineReplyAndStoredVinWins() {
        val a = ScanExport(Source(run()) { rows().asSequence() }).writeZip(ByteArrayOutputStream(), 7, null)
        assertEquals("JHMGK5H55KX000001", a.vin)
        val noVin = ScanExport(Source(run()) { rows().drop(1).asSequence() }).writeZip(ByteArrayOutputStream(), 7, null)
        assertNull(noVin.vin)
    }

    @Test
    fun streamsAHundredThousandRowsLazily() {
        var pulled = 0
        val big = { sequence { repeat(120_000) { i -> pulled++; yield(reply("0E", 0x22, "%04X".format(i and 0xFFFF), "22%04X".format(i and 0xFFFF), "18DAF10E037F2211", "negative", 0x11)) } } }
        val r = ScanExport(Source(run(), big)).writeZip(object : java.io.OutputStream() { override fun write(b: Int) {} }, 7, null)
        assertEquals(120_000L, r.replies)
        assertEquals(0L, r.answers)
        assertTrue(pulled >= 240_000) // one pass for replies, one for answers
    }

    @Test
    fun exportReadmeNamesClusterScan() {
        val cluster = listOf(
            reply("60", 0x22, "0000", "220000", "18DAF160037F2231\r\r>", "negative", 0x31),
            reply("60", 0x22, "0001", "220001", "18DAF16005620001AABB\r\r>", "positive"),
            reply("60", 0x22, "F190", "22F190", "18DAF160037F2231\r\r>", "negative", 0x31),
        )
        val z = zipOf(Source(run(status = "paused", pause = "engine_off", kind = "cluster_full")) { cluster.asSequence() }, null)
        val readme = text(z, "README.md")
        assertTrue(readme.startsWith("# Fit Logger full cluster scan (odometer search)"), readme.lineSequence().first())
        assertTrue("instrument cluster (module 60, answering as 18DAF160)" in readme)
        assertTrue("every identifier from 0000 to FFFF" in readme)
        assertTrue("Only service 22 (read data by identifier) was used." in readme)
        assertTrue("- The instrument cluster (module 60): 3 of 65536 identifiers asked." in readme)
        assertTrue("not finished" in readme.lowercase())
        assertTrue("the engine stopped" in readme)
        // none of the standard scan's steps
        assertFalse("Step 1, finding modules" in readme)
        assertFalse("Step 2, the engine ECU" in readme)
        // the cluster's answers are listed the same way
        assertEquals(listOf("0001"), text(z, "scan_answers.csv").split("\r\n").filter { it.isNotEmpty() }.drop(1).map { it.split(",")[3] })
        assertEquals(4, text(z, "scan_replies.csv").split("\r\n").filter { it.isNotEmpty() }.size)

        // a run from v0.3.0 (kind null) and a new standard one stay the standard scan
        for (k in listOf(null, "standard")) {
            val std = text(zipOf(Source(run(kind = k)) { rows().asSequence() }, null), "README.md")
            assertTrue(std.startsWith("# Fit Logger Honda scan\n"), "kind $k")
            assertTrue("Step 1, finding modules" in std, "kind $k")
            assertFalse("cluster scan" in std, "kind $k")
        }
    }

    @Test
    fun clusterFileNameDiffersFromTheStandardOne() {
        val zone = ZoneId.of("Europe/Belgrade")
        val day = Instant.parse("2026-11-20T10:00:00Z").toEpochMilli()
        assertEquals("honda-cluster-scan-2026-11-20.zip", ScanExport.fileName(day, zone, setOf("honda-scan-2026-11-20.zip"), ScanKind.CLUSTER_FULL))
        assertEquals(
            "honda-cluster-scan-2026-11-20-2.zip",
            ScanExport.fileName(day, zone, setOf("honda-cluster-scan-2026-11-20.zip"), ScanKind.CLUSTER_FULL),
        )
        assertEquals("honda-scan-2026-11-20.zip", ScanExport.fileName(day, zone, emptySet(), ScanKind.STANDARD))
    }

    @Test
    fun listenFileNameAndBusListenCsv() {
        val zone = ZoneId.of("Europe/Belgrade")
        assertEquals("honda-listen-2026-11-20.zip", ScanExport.fileName(started, zone, setOf("honda-scan-2026-11-20.zip"), ScanKind.LISTEN))
        assertEquals("honda-listen-2026-11-20-2.zip", ScanExport.fileName(started, zone, setOf("honda-listen-2026-11-20.zip"), ScanKind.LISTEN))

        val rows = listOf(
            reply("bus", 0, "listen_11bit", "ATSP6 ATMA", "1A00102\r3B4AA\r1A00103\rSTOPPED\r\r>", "positive"),
            reply("bus", 0, "listen_29bit", "ATSP7 ATMA", "STOPPED\r\r>", "no_reply"),
        )
        val z = zipOf(Source(run(kind = "listen")) { rows.asSequence() }, null)
        assertEquals(listOf("scan_replies.csv", "scan_answers.csv", "modules.csv", "bus_listen.csv", "README.md"), z.keys.toList())
        assertEquals(
            listOf("protocol,id,frames,frames_per_s", "11-bit,all,3,0.20", "11-bit,1A0,2,0.13", "11-bit,3B4,1,0.07", "29-bit,all,0,0.00", ""),
            text(z, "bus_listen.csv").split("\r\n"),
        )
        assertTrue(text(z, "scan_replies.csv").contains(",bus,00,listen_11bit,"))
        val readme = text(z, "README.md")
        assertTrue(readme.startsWith("# Fit Logger listen test"), readme)
        assertTrue("Heard 3 messages from 2 senders (11-bit: 3 · 29-bit: 0)." in readme, readme)

        // other kinds get no bus_listen.csv
        assertFalse("bus_listen.csv" in zipOf(Source(run()) { rows().asSequence() }, null))
    }

    @Test
    fun fileNameUsesLocalDateAndNeverOverwrites() {
        val zone = ZoneId.of("Europe/Belgrade")
        val late = Instant.parse("2026-11-20T23:30:00Z").toEpochMilli() // already the 21st in Belgrade
        assertEquals("honda-scan-2026-11-21.zip", ScanExport.fileName(late, zone, emptySet()))
        assertEquals("honda-scan-2026-11-21-2.zip", ScanExport.fileName(late, zone, setOf("honda-scan-2026-11-21.zip")))
        assertEquals(
            "honda-scan-2026-11-21-3.zip",
            ScanExport.fileName(late, zone, setOf("honda-scan-2026-11-21.zip", "honda-scan-2026-11-21-2.zip")),
        )
    }

    @Test
    fun moduleScanFileName() {
        val zone = ZoneId.of("Europe/Belgrade")
        val day = Instant.parse("2026-11-20T10:00:00Z").toEpochMilli()
        assertEquals("honda-module-scan-2026-11-20.zip", ScanExport.fileName(day, zone, setOf("honda-scan-2026-11-20.zip"), ScanKind.MODULES))
        assertEquals(
            "honda-module-scan-2026-11-20-2.zip",
            ScanExport.fileName(day, zone, setOf("honda-module-scan-2026-11-20.zip"), ScanKind.MODULES),
        )
    }

    @Test
    fun fullModuleScanFileName() {
        val zone = ZoneId.of("Europe/Belgrade")
        val day = Instant.parse("2026-11-20T10:00:00Z").toEpochMilli()
        assertEquals(
            "honda-full-module-scan-2026-11-20.zip",
            ScanExport.fileName(day, zone, setOf("honda-module-scan-2026-11-20.zip"), ScanKind.MODULES_FULL),
        )
        assertEquals(
            "honda-full-module-scan-2026-11-20-2.zip",
            ScanExport.fileName(day, zone, setOf("honda-full-module-scan-2026-11-20.zip"), ScanKind.MODULES_FULL),
        )
    }

    @Test
    fun moduleScanReadmeAndModulesFoundByEitherProbe() {
        val moduleRows = listOf(
            reply("0E", 0x22, "F190", "22F190", vinResponse, "positive"),
            reply("28", 0x22, "F190", "22F190", "18DAF128037F2211\r\r>", "negative", 0x11),
            reply("30", 0x22, "F190", "22F190", "NO DATA\r\r>", "no_reply"),
            reply("0E", 0x1A, "87", "1A87", "18DAF10E045A870304\r\r>", "positive"),
            reply("30", 0x1A, "87", "1A87", "18DAF130045A870102\r\r>", "positive"),
            reply("30", 0x22, "0000", "220000", "18DAF130037F2231\r\r>", "negative", 0x31),
        )
        val z = zipOf(Source(run(status = "paused", pause = "moving", kind = "modules")) { moduleRows.asSequence() }, null)
        val modules = text(z, "modules.csv").split("\r\n")
        assertTrue(modules.any { it.startsWith("30,DA30F1,") }, "found by 1A87 only") // 30 answered only 1A87
        assertTrue(modules.any { it.startsWith("28,DA28F1,") })
        val readme = text(z, "README.md")
        assertTrue(readme.startsWith("# Fit Logger module scan\n"), readme.lineSequence().first())
        assertTrue("`1A 87`" in readme && "`22 F190`" in readme)
        assertTrue("only reads" in readme)
        assertTrue("Only services 22 and 1A (both read services) were used." in readme)
        assertTrue("3 module(s) answered: 0E, 28, 30." in readme, readme)
        assertTrue("  - 30: 2 / 6144" in readme, readme) // 22F190 and 220000 of the plan; the 1A87 probe is extra
        assertTrue("  - 28: 1 / 6144" in readme)
        assertFalse("  - 0E:" in readme)
        assertFalse("Step 2, the engine ECU" in readme)
        assertTrue("JHMGK5H55KX000001" in readme)
        assertTrue("not finished" in readme.lowercase())
    }

    @Test
    fun standardExportIgnoresTheEngine1A87() {
        // the standard scan's engine 1A sweep is not a discovery probe, even if a stray frame shows another address
        val std = rows() + reply("0E", 0x1A, "87", "1A87", "18DAF10E045A870304\r18DAF150045A870506\r\r>", "positive")
        val z = zipOf(Source(run()) { std.asSequence() }, null)
        val modules = text(z, "modules.csv").split("\r\n").filter { it.isNotEmpty() }.drop(1).map { it.substringBefore(",") }
        assertEquals(listOf("0E", "28"), modules)
    }
}
