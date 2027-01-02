package com.fitlogger.obd.record

import com.fitlogger.obd.DiscoveryReport
import com.fitlogger.obd.EcuInfo
import com.fitlogger.obd.FakeAdapter
import com.fitlogger.obd.RecordingSink
import com.fitlogger.obd.honda.BlockClass
import com.fitlogger.obd.honda.BlockId
import com.fitlogger.obd.honda.ClusterSchedule
import com.fitlogger.obd.honda.HondaBlocks
import com.fitlogger.obd.honda.HondaDecoder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** 54 data bytes: with `62 26 11` a 57-byte reply, 9 frames, the size of the car's longest blocks. */
private val LONG_BLOCK = (0 until 54).joinToString("") { "%02X".format(it) }

/** The cluster's `7022` data: bytes 6-8 are the odometer, 0x01E240 = 123456 km. */
private const val ODOMETER_DATA = "00000000000001E240"

/**
 * A 29-bit Honda with an engine ECU (requests `DA0EF1`, answers `18DAF10E`), a VSA module (`DA28F1` / `18DAF128`)
 * and the instrument cluster (`DA60F1` / `18DAF160`). Mode 01 is answered by the engine only (never while another
 * header is selected). Mode 22: the engine answers any identifier outside 40xx, the VSA answers 40xx and F1xx, the
 * cluster answers 7022 ([ODOMETER_DATA]) and its other catalog blocks; anything else is refused with `7F2231`. Block 2611 is the constant
 * [LONG_BLOCK] (multi-frame), 4000 a constant short one; every other block changes with time.
 * Every command takes 50 ms; a [slow] block 120 ms; a [silent] block gets NO DATA after the adapter's reply timeout
 * (`ATST` × 4 ms, default `32` = 200 ms).
 */
/** The Mode 01 readings the owner's car answers, with their data lengths (from its exports' channel list). */
private val REAL_PIDS: Map<Int, Int> = mapOf(
    0x01 to 4, 0x03 to 2, 0x04 to 1, 0x06 to 1, 0x07 to 1, 0x0B to 1, 0x0C to 2, 0x0D to 1, 0x0E to 1, 0x11 to 1, 0x13 to 1,
    0x15 to 2, 0x1C to 1, 0x1F to 2, 0x21 to 2, 0x23 to 2, 0x24 to 4, 0x2C to 1, 0x2D to 1, 0x2E to 1, 0x2F to 1, 0x30 to 1,
    0x31 to 2, 0x32 to 2, 0x33 to 1, 0x3C to 2, 0x41 to 4, 0x42 to 2, 0x43 to 2, 0x44 to 2, 0x47 to 1, 0x49 to 1, 0x4A to 1,
    0x51 to 1, 0x55 to 2, 0x56 to 2, 0x66 to 5, 0x67 to 3, 0x68 to 3, 0x6C to 5,
)

/** The reply to `01 [base]`: one bit per supported PID base+1..base+32; the last bit says a further range exists. */
private fun pidBitmap(base: Int, pids: Set<Int>): String {
    var bits = 0L
    for (i in 1..32) if (if (i == 32) pids.any { it > base + 32 } else base + i in pids) bits = bits or (1L shl (32 - i))
    return "41%02X%08X".format(base, bits)
}

/** An OBD request with a reply-line count after it (odd number of hex digits): the request and the count. */
private fun lineCount(cmd: String): Pair<String, Int>? =
    if (cmd.length % 2 == 1 && !cmd.startsWith("AT") && cmd.all { it in "0123456789ABCDEF" }) cmd.dropLast(1) to cmd.last().digitToInt(16) else null

private class LearningCar(
    private val now: () -> Long,
    val rpm: (Long) -> Int = { 800 },
    val speedKmh: Int = 50,
    /** Mode 22 command → payload hex (service byte first) or "NO DATA"; null = normal reply. */
    val override: (String) -> String? = { null },
    val slow: (Int) -> Boolean = { false },
    val silent: Set<Int> = emptySet(),
    /** (ATSH command, 1-based occurrence) → true: the adapter answers `?` and keeps its header. */
    val failAtsh: (String, Int) -> Boolean = { _, _ -> false },
    /** Mode 01 request → time beyond the 50 ms every command takes (e.g. to make a standard round slow). */
    val pollExtraMs: (String) -> Long = { 0 },
    /**
     * A car whose replies come late: OBD services answer only once discovery has set the longest reply timeout
     * (ATSTFF), so discovery reports `SLOW_TIMING`, and that timeout stays in effect.
     */
    val slowTiming: Boolean = false,
    /** Answer the owner's car's whole Mode 01 list ([REAL_PIDS]): 15 fast readings, so three requests a round. */
    val realPids: Boolean = false,
    /** What a request with a reply-line count takes beyond the 50 ms of a plain one (negative: it comes sooner). */
    val countedExtraMs: Long = -QUICK_SAVES_MS,
    /** What the adapter says to every request that carries a line count (`?`, `NO DATA`); null: it takes the count. */
    val countedAnswer: String? = null,
) {
    private var protocol = "6"
    private var adapterTimeout = 0x32
    private val lateRepliesHeard get() = !slowTiming || adapterTimeout == 0xFF
    var header = ""
        private set
    /** Every command with the virtual time it was answered and the header selected when it was sent. */
    val log = mutableListOf<Triple<Long, String, String>>()

    private fun ok(vararg lines: String) = listOf(lines.joinToString("\r") + "\r\r>")

    private fun frames(h: String, payloadHex: String): Array<String> {
        val n = payloadHex.length / 2
        if (n <= 7) return arrayOf(h + "%02X".format(n) + payloadHex)
        val out = mutableListOf(h + "1%03X".format(n) + payloadHex.substring(0, 12))
        var i = 12
        var seq = 1
        while (i < payloadHex.length) {
            out += h + "2%X".format(seq and 0xF) + payloadHex.substring(i, minOf(i + 14, payloadHex.length))
            i += 14
            seq++
        }
        return out.toTypedArray()
    }

    private fun data(pid: Int): String? = when (pid) {
        0x01 -> "00076500"
        0x04 -> "40"
        0x0B -> "21"
        0x0C -> "%04X".format(rpm(now()) * 4)
        0x0D -> "%02X".format(speedKmh)
        0x0E -> "90"
        0x11 -> "30"
        0x31 -> "0070"
        0x41 -> "00000000"
        0x67 -> "015A00"
        else -> if (realPids) REAL_PIDS[pid]?.let { "00".repeat(it) } else null
    }

    private val bitmaps =
        if (realPids) listOf(0x00, 0x20, 0x40, 0x60).associate { "01%02X".format(it) to pidBitmap(it, REAL_PIDS.keys) }
        else mapOf("0100" to "4100903C8001", "0120" to "412000008001", "0140" to "414080000001", "0160" to "416002000000")
    private val vinHex = "1HGTEST0000000001".map { "%02X".format(it.code) }.joinToString("")

    private fun block(module: String, did: Int, t: Long): String {
        val vsaDid = did in 0x4000..0x40FF
        val answers = when (module) {
            "28" -> vsaDid || did in 0xF100..0xF1FF
            "60" -> HondaBlocks.cluster.any { it.did == did }
            else -> !vsaDid
        }
        if (!answers) return "7F2231"
        val data = when (did) {
            0x7022 -> ODOMETER_DATA
            0x2611 -> LONG_BLOCK
            0x4000 -> "1234"
            0xF110 -> "3337383035"
            else -> "%08X".format(t)
        }
        return "62%04X".format(did) + data
    }

    /**
     * A request with a reply-line count is answered like the plain request, cut to that many lines, as the adapter
     * does: it stops listening once it has them, whether or not the message was complete.
     */
    fun reply(sent: String, n: Int): List<String> {
        val counted = lineCount(sent) ?: return answer(sent, sent, n)
        if (countedAnswer != null) {
            log += Triple(now(), header, sent)
            return ok(countedAnswer)
        }
        val whole = answer(sent, counted.first, n).single()
        val lines = whole.removeSuffix("\r\r>").split("\r")
        if (lines.any { !it.startsWith("18DAF1") }) return listOf(whole)
        return ok(*lines.take(counted.second).toTypedArray())
    }

    private fun answer(sent: String, cmd: String, n: Int): List<String> {
        val t = now()
        log += Triple(t, header, sent)
        if (cmd.startsWith("ATSH") && failAtsh(cmd, n)) return ok("?")
        if (cmd.startsWith("ATSH")) header = cmd.removePrefix("ATSH")
        if (cmd.startsWith("ATSP")) protocol = cmd.removePrefix("ATSP")
        if (cmd.startsWith("ATST")) adapterTimeout = cmd.removePrefix("ATST").toInt(16)
        return when {
            cmd == "ATZ" -> ok("ELM327 v1.4")
            cmd == "ATI" -> ok("ELM327 v1.4b")
            cmd == "STDI" -> ok("OBDLink MX+ r1")
            cmd == "ATRV" -> ok("12.4V")
            cmd.startsWith("AT") -> ok("OK")
            cmd.startsWith("22") && cmd.length == 6 -> {
                val module = when (header) { "DA0EF1" -> "0E"; "DA28F1" -> "28"; "DA60F1" -> "60"; else -> return ok("NO DATA") }
                val did = cmd.drop(2).toInt(16)
                val payload = override(cmd) ?: if (did in silent) "NO DATA" else block(module, did, t)
                if (payload == "NO DATA") ok(payload) else ok(*frames("18DAF1$module", payload))
            }
            header == "DA28F1" || header == "DA60F1" -> ok("NO DATA") // only the engine answers OBD services
            !lateRepliesHeard -> ok("NO DATA")
            cmd in bitmaps -> if (protocol == "7" || slowTiming) ok(*frames("18DAF10E", bitmaps.getValue(cmd))) else ok("NO DATA")
            cmd == "0600" -> ok(*frames("18DAF10E", "460080000000"))
            cmd == "0601" -> ok(*frames("18DAF10E", "46010A000A00"))
            cmd == "0900" -> ok(*frames("18DAF10E", "490040000000"))
            cmd == "0902" -> ok(*frames("18DAF10E", "490201$vinHex"))
            cmd == "03" -> ok(*frames("18DAF10E", "4300"))
            cmd == "07" -> ok(*frames("18DAF10E", "4700"))
            cmd == "0A" -> ok(*frames("18DAF10E", "4A00"))
            cmd.startsWith("01") && cmd.length >= 4 -> {
                val parts = cmd.drop(2).chunked(2).map { it.toInt(16) }.mapNotNull { p -> data(p)?.let { "%02X".format(p) + it } }
                if (parts.isEmpty()) ok("NO DATA") else ok(*frames("18DAF10E", "41" + parts.joinToString("")))
            }
            else -> ok("?")
        }
    }

    /**
     * Time beyond the 50 ms every command takes. A request with a reply-line count comes back [QUICK_SAVES_MS]
     * sooner, as measured on the car: the adapter skips its wait for further replies (not for a silent block).
     */
    private fun extraDelay(sent: String): Long {
        val counted = lineCount(sent)
        val cmd = counted?.first ?: sent
        val quicker = if (counted != null) countedExtraMs else 0L
        // [pollExtraMs] sees the request as sent, line count included.
        if (cmd.startsWith("01") && cmd.length >= 4) return pollExtraMs(sent) + quicker
        if (!cmd.startsWith("22") || cmd.length != 6) return 0
        val did = cmd.drop(2).toInt(16)
        return when {
            did in silent -> adapterTimeout * 4L - 50
            slow(did) -> 70 + quicker
            else -> quicker
        }
    }

    val adapter = FakeAdapter(emptyMap(), replyDelayMs = 50, replyOverride = ::reply, extraDelayMs = ::extraDelay)

    /** Log entries after the once-per-trip DTC reads at trip start (the last `0A`). */
    fun afterTripStart() = log.drop(log.indexOfFirst { it.third == "0A" } + 1)

    fun mode22() = log.filter { it.third.startsWith("22") }

    /** Requests sent with a reply-line count. */
    fun counted() = log.filter { lineCount(it.third) != null }

    companion object {
        /** Of the car's 52 ms per request, about 30 ms is the adapter waiting for replies that do not come. */
        const val QUICK_SAVES_MS = 30L
    }
}

private class MemoryStore(private val initial: Map<BlockId, BlockClass> = emptyMap()) : BlockClassStore {
    var loads = 0
    val saved = mutableListOf<Map<BlockId, BlockClass>>()
    override fun load(): Map<BlockId, BlockClass> {
        loads++
        return initial
    }
    override fun save(classes: Map<BlockId, BlockClass>) {
        saved += classes
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class TripRecorderLearningTest {
    private val engineA = BlockId(HondaBlocks.ENGINE, 0x2610)
    private val engineB = BlockId(HondaBlocks.ENGINE, 0x2611)
    private val vsaA = BlockId(HondaBlocks.VSA, 0x4000)
    private val catalog = listOf(engineA, engineB, vsaA)
    private val ids = listOf(BlockId(HondaBlocks.ENGINE, 0xF110))
    private val on = RecorderConfig(learning = true)
    private val quick = RecorderConfig(learning = true, quickReplies = true)

    private fun TestScope.clock(): () -> Long = { testScheduler.currentTime }

    private fun TestScope.car(
        rpm: (Long) -> Int = { 800 },
        speedKmh: Int = 50,
        override: (String) -> String? = { null },
        slow: (Int) -> Boolean = { false },
        silent: Set<Int> = emptySet(),
        failAtsh: (String, Int) -> Boolean = { _, _ -> false },
        pollExtraMs: (String) -> Long = { 0 },
        slowTiming: Boolean = false,
        realPids: Boolean = false,
        countedExtraMs: Long = -LearningCar.QUICK_SAVES_MS,
        countedAnswer: String? = null,
    ) = LearningCar(clock(), rpm, speedKmh, override, slow, silent, failAtsh, pollExtraMs, slowTiming, realPids, countedExtraMs, countedAnswer)

    private suspend fun TestScope.record(
        car: LearningCar,
        sink: FakeRecordSink,
        config: RecorderConfig = on,
        store: BlockClassStore? = null,
        blocks: List<BlockId> = catalog,
        identification: List<BlockId> = ids,
        priority: List<BlockId> = HondaBlocks.priority,
        untilMs: Long = Long.MAX_VALUE,
        stop: () -> Boolean = { false },
    ): List<RecorderStatus> =
        TripRecorder.run(car.adapter, sink, RecordingSink(), clock(), null, config, store, blocks, identification, priority)
            .transformWhile { emit(it); testScheduler.currentTime < untilMs && !stop() }
            .toList()

    private fun FakeRecordSink.blockStat(did: Int) = ends.single().stats.single { it.pid == 0x220000 or did }

    @Test fun blocksStoredAsRawSamples() = runTest {
        val sink = FakeRecordSink()
        record(car(override = { if (it == "222610") "6226100A0B0C" else null }), sink, untilMs = 10_000)
        val a = sink.samples.first { it.key == "did_2610" }
        assertEquals("18DAF10E", a.source)
        assertNull(a.value)
        assertEquals("0A0B0C", a.raw)
        // A multi-frame block arrives whole.
        assertEquals(LONG_BLOCK, sink.samples.first { it.key == "did_2611" }.raw)
        val v = sink.samples.first { it.key == "did_4000" }
        assertEquals("18DAF128", v.source)
        assertEquals("1234", v.raw)
        assertTrue(sink.samples.filter { it.key.startsWith("did_") }.all { it.value == null })
    }

    @Test fun vsaBlockUsesVsaHeader() = runTest {
        val car = car()
        record(car, FakeRecordSink(), untilMs = 10_000)
        val trip = car.afterTripStart()
        assertTrue(trip.any { it.third == "224000" })
        assertTrue(trip.filter { it.third == "224000" }.all { it.second == "DA28F1" }, "$trip")
        assertTrue(trip.filter { it.third == "222610" || it.third == "222611" }.all { it.second == "DA0EF1" }, "$trip")
        // Every standard poll goes to the engine: the header is switched back after the VSA reads.
        assertTrue(trip.filter { it.third.startsWith("01") }.all { it.second == "DA0EF1" }, "$trip")
        val firstVsa = trip.indexOfFirst { it.third == "224000" }
        assertEquals("ATSHDA28F1", trip.subList(0, firstVsa).last { it.third.startsWith("ATSH") }.third)
        val nextPoll = trip.drop(firstVsa).indexOfFirst { it.third.startsWith("01") } + firstVsa
        assertTrue(trip.subList(firstVsa, nextPoll).any { it.third == "ATSHDA0EF1" })
        // A header is only selected when it changes.
        assertTrue(trip.filter { it.third.startsWith("ATSH") }.none { it.third == "ATSH" + it.second }, "$trip")
    }

    @Test fun refusedBlockCountedNotStored() = runTest {
        val sink = FakeRecordSink()
        val refused = mapOf("222610" to "7F2231", "224000" to "NO DATA")
        record(car(override = { refused[it] }), sink, untilMs = 10_000)
        assertTrue(sink.samples.none { it.key == "did_2610" || it.key == "did_4000" })
        assertEquals(PollStat("18DAF10E", 0x222610, 1, 0), sink.blockStat(0x2610))
        assertEquals(PollStat("18DAF128", 0x224000, 1, 0), sink.blockStat(0x4000))
        // Learning carries on with the block that answers.
        val ok = sink.blockStat(0x2611)
        assertTrue(ok.requests > 3 && ok.requests == ok.answered, "$ok")
        assertTrue(sink.samples.any { it.key == "did_2611" })
    }

    @Test fun noBlocksWhileWaitingForEngine() = runTest {
        val sink = FakeRecordSink()
        val car = car(rpm = { t -> if (t in 10_000 until 30_000) 800 else 0 })
        record(car, sink, untilMs = 120_000)
        val start = sink.starts.single()
        assertTrue(start >= 10_000)
        val reads = car.mode22()
        assertTrue(reads.isNotEmpty())
        assertTrue(reads.all { it.first in start..31_000 }, "Mode 22 outside the running engine: $reads")
        assertTrue(sink.ends.single().tMs >= 55_000, "engine-off end ${sink.ends}")
    }

    @Test fun learningOffSendsNoMode22() = runTest {
        val sink = FakeRecordSink()
        val store = MemoryStore()
        val car = car()
        record(car, sink, config = RecorderConfig(), store = store, untilMs = 30_000)
        // Only the odometer, which does not depend on learning.
        assertTrue(car.log.none { (it.third.startsWith("22") && it.third != "227022") || it.third == "ATSHDA28F1" }, "${car.mode22()}")
        assertEquals("off", sink.events.single { it.type == "honda_learning" }.detail)
        assertTrue(sink.once.none { it.kind == "honda_id" })
        assertTrue(sink.samples.none { it.key.startsWith("did_") && it.key != "did_7022" })
        assertEquals(0, store.loads)
        assertTrue(store.saved.isEmpty())

        // Standard readings at full speed: about twice as many as with learning on the full catalog.
        val learning = FakeRecordSink()
        record(car(), learning, blocks = HondaBlocks.data, untilMs = testScheduler.currentTime + 30_000)
        val offRpm = sink.samples.count { it.key == "rpm" }
        val onRpm = learning.samples.count { it.key == "rpm" }
        assertTrue(offRpm >= 1.5 * onRpm, "off $offRpm, on $onRpm")
    }

    @Test fun fastTierStillAtLeastOncePerSecond() = runTest {
        val sink = FakeRecordSink()
        // Stopped (90 % budget) with the full catalog: the heaviest learning load.
        record(car(speedKmh = 0), sink, blocks = HondaBlocks.data, identification = HondaBlocks.identification, untilMs = 70_000)
        val start = sink.starts.single()
        val rpm = sink.samples.filter { it.key == "rpm" && it.tMs in start until start + 60_000 }
        assertTrue(rpm.size >= 55, "rpm samples in 60 s: ${rpm.size}")
        assertTrue(sink.samples.count { it.key.startsWith("did_") } > 500)
    }

    @Test fun recordingStatusSaysWhetherTheTripLearns() = runTest {
        val on = record(car(), FakeRecordSink(), untilMs = 10_000).filterIsInstance<RecorderStatus.Recording>()
        assertTrue(on.isNotEmpty() && on.all { it.learning }, "$on")
        val off = record(car(), FakeRecordSink(), config = RecorderConfig(), untilMs = testScheduler.currentTime + 10_000)
            .filterIsInstance<RecorderStatus.Recording>()
        assertTrue(off.isNotEmpty() && off.none { it.learning }, "$off")
    }

    @Test fun learningEventAndIdReads() = runTest {
        val sink = FakeRecordSink()
        record(car(), sink, identification = HondaBlocks.identification, untilMs = 10_000)
        val types = sink.events.map { it.type }
        assertEquals(types.indexOf("trip_start") + 1, types.indexOf("honda_learning"), "$types")
        assertEquals("on", sink.events.single { it.type == "honda_learning" }.detail)
        val id = sink.once.filter { it.kind == "honda_id" }
        assertEquals("3337383035", id.single { it.code == "0E:F110" }.value)
        assertEquals("3337383035", id.single { it.code == "28:F110" }.value)
        // Identification blocks are records, not samples, and are read once.
        assertTrue(sink.samples.none { it.key == "did_f110" })
        assertEquals(1, sink.once.count { it.code == "0E:F190" })
    }

    @Test fun echoMismatchNotStored() = runTest {
        val sink = FakeRecordSink()
        val wrong = mapOf("222610" to "622611AABB", "224000" to "6240")
        record(car(override = { wrong[it] }), sink, untilMs = 10_000)
        assertTrue(sink.samples.none { it.key == "did_2610" || it.key == "did_4000" || it.raw == "AABB" })
        assertEquals(0, sink.blockStat(0x2610).answered)
        assertEquals(0, sink.blockStat(0x4000).answered)
    }

    @Test fun classesSavedAtTripEnd() = runTest {
        val sink = FakeRecordSink()
        val store = MemoryStore(mapOf(vsaA to BlockClass.STEADY))
        val car = car(rpm = { t -> if (t < 20_000) 800 else 0 })
        record(car, sink, store = store, stop = { sink.ends.isNotEmpty() })
        assertEquals("engine_off", sink.ends.single().reason)
        assertEquals(1, store.loads)
        assertEquals(
            listOf(mapOf(engineA to BlockClass.MOVING, engineB to BlockClass.STEADY, vsaA to BlockClass.RARE)),
            store.saved,
        )
        // A block that never changed starts RARE (even if remembered STEADY): read once, not three times.
        assertEquals(1, car.mode22().count { it.third == "224000" })
    }

    /**
     * Full catalog, every third block takes 120 ms, three blocks (one VSA) never answer (200 ms adapter timeout): the
     * fast tier is still read at least once per second, and VSA blocks are not starved by the header-switch reserve.
     */
    private suspend fun TestScope.largestRpmGap(speedKmh: Int, config: RecorderConfig = on) {
        val sink = FakeRecordSink()
        // Not blocks that never changed: those start RARE and may wait past this run for their one read.
        val silent = setOf(0x2610, 0x2612, 0x4005)
        val car = car(speedKmh = speedKmh, slow = { it % 3 == 0 }, silent = silent)
        record(car, sink, config = config, blocks = HondaBlocks.data, identification = HondaBlocks.identification, untilMs = 70_000)
        val start = sink.starts.single()
        val rpm = sink.samples.filter { it.key == "rpm" && it.tMs >= start }.map { it.tMs }
        val gap = rpm.zipWithNext { a, b -> b - a }.max()
        assertTrue(gap <= 1_000, "largest rpm gap $gap ms")
        assertTrue(rpm.size >= 60, "rpm samples ${rpm.size}")
        val silentCmds = silent.map { "22%04X".format(it) }
        assertEquals(silentCmds.toSet(), car.mode22().map { it.third }.filter { it in silentCmds }.toSet(), "silent blocks read")
        assertTrue(car.log.any { it.third == "ATST32" }, "block reads use the 200 ms adapter reply timeout")
        assertTrue(car.mode22().count { it.third.startsWith("2240") } > 20, "VSA blocks read")
        val dids = sink.samples.count { it.key.startsWith("did_") }
        assertTrue(dids > 300, "block reads $dids")
    }

    @Test fun largestRpmGapUnderOneSecondWhileMoving() = runTest { largestRpmGap(speedKmh = 50) }

    @Test fun largestRpmGapUnderOneSecondWithQuickRepliesMoving() = runTest { largestRpmGap(speedKmh = 50, config = quick) }

    @Test fun largestRpmGapUnderOneSecondWithQuickRepliesStopped() = runTest { largestRpmGap(speedKmh = 0, config = quick) }

    /** Samples of [key] in the first [ms] of the trip. */
    private fun FakeRecordSink.inTrip(key: String, ms: Long): List<Sample> {
        val start = starts.single()
        return samples.filter { it.key == key && it.tMs in start until start + ms }
    }

    @Test fun withoutQuickRepliesNoRequestCarriesALineCount() = runTest {
        val car = car()
        record(car, FakeRecordSink(), untilMs = 10_000)
        assertTrue(car.counted().isEmpty(), "${car.counted()}")
    }

    /**
     * Quick replies: a request is first sent plain; once its reply came whole, later sends say how many lines to wait
     * for. The 9-line block 2611 gets a 9, the one-line reply of a single-frame block a 1.
     */
    @Test fun quickRepliesAskForTheNumberOfLinesTheFirstReplyHad() = runTest {
        val sink = FakeRecordSink()
        val car = car(override = { if (it == "222610") "6226100A0B0C" else null })
        record(car, sink, config = quick, untilMs = 15_000)
        val sent = car.afterTripStart().map { it.third }
        for (plain in listOf("222611", "222610")) {
            val digit = if (plain == "222611") "9" else "1"
            assertEquals(1, sent.count { it == plain }, "$plain sent plain once: ${sent.filter { it.startsWith(plain) }}")
            assertTrue(sent.count { it == plain + digit } >= 2, "$plain$digit: ${sent.filter { it.startsWith(plain) }}")
            assertTrue(sent.indexOf(plain) < sent.indexOf(plain + digit))
        }
        // The standard readings too: each request plain once, then counted.
        val mode01 = sent.filter { it.startsWith("01") }
        assertTrue(mode01.count { it.length % 2 == 1 } > 5 * mode01.count { it.length % 2 == 0 }, "$mode01")
        // What is stored is the same as without the count.
        assertTrue(sink.samples.filter { it.key == "did_2611" }.all { it.raw == LONG_BLOCK })
        assertTrue(sink.samples.filter { it.key == "did_2610" }.all { it.raw == "0A0B0C" })
        assertTrue(sink.samples.filter { it.key == "rpm" }.all { it.value == 800.0 })
        // Nothing outside Mode 01 and Mode 22 carries a count (the trouble-code reads at trip start and end).
        assertTrue(car.counted().all { it.third.startsWith("01") || it.third.startsWith("22") }, "${car.counted()}")
        val end = sink.events.single { it.type == "quick_replies" }
        assertTrue(
            Regex("""\d+ of \d+ requests counted, 0 dropped, 0 without an answer, 0 back to plain for being slower; on average a counted reply took 20 ms, a plain one 50 ms""").matches(end.detail),
            end.detail,
        )
    }

    /** With the owner's car's readings: everything comes about twice as often, nothing less often. */
    @Test fun quickRepliesAboutDoubleTheReadings() = runTest {
        fun FakeRecordSink.blockReads() = samples.count { it.key.startsWith("did_") && it.tMs < starts.single() + 30_000 }
        val before = FakeRecordSink()
        record(car(realPids = true), before, blocks = HondaBlocks.data, untilMs = 40_000)
        val after = FakeRecordSink()
        record(car(realPids = true), after, config = quick, blocks = HondaBlocks.data, untilMs = testScheduler.currentTime + 40_000)
        val rpmBefore = before.inTrip("rpm", 30_000).size
        val rpm = after.inTrip("rpm", 30_000).size
        assertTrue(rpm >= 1.8 * rpmBefore, "rpm with quick replies $rpm, without $rpmBefore")
        assertEquals(rpm, after.inTrip("timing_advance", 30_000).size)
        assertTrue(after.inTrip("coolant_1", 30_000).size in 25..31, "coolant ${after.inTrip("coolant_1", 30_000).size}")
        assertTrue(after.blockReads() >= 1.2 * before.blockReads(), "blocks with ${after.blockReads()}, without ${before.blockReads()}")
        for (id in HondaBlocks.priority) {
            val n = after.inTrip("did_%04x".format(id.did), 30_000).size
            assertTrue(n in 26..31, "${id.did.toString(16)} read $n times in 30 s")
        }
    }

    /**
     * A block whose reply grows after its line count was learned comes back cut short. That reply is not stored, the
     * block is asked plain again, and after three such replies the trip goes on without line counts.
     */
    @Test fun aReplyCutShortIsNotStoredAndThreeTurnQuickRepliesOff() = runTest {
        val sink = FakeRecordSink()
        val long = "622610" + LONG_BLOCK
        var calls = 0
        // Short, short, then: long, long, short, long, long, short, ...
        val car = car(override = { cmd ->
            if (cmd != "222610") null else {
                calls++
                if (calls <= 2 || calls % 3 == 2) "6226100A0B0C" else long
            }
        })
        // A read that came back cut short counts as unanswered, so the block waits 30 s before its next turn.
        record(car, sink, config = quick, store = MemoryStore(mapOf(engineA to BlockClass.MOVING)), untilMs = 120_000)
        val stored = sink.samples.filter { it.key == "did_2610" }.map { it.raw }
        assertTrue(stored.all { it == "0A0B0C" || it == LONG_BLOCK }, "a cut-short reply was stored: ${stored.toSet()}")
        assertTrue(LONG_BLOCK in stored && "0A0B0C" in stored)
        assertEquals(3, sink.events.count { it.type == "quick_reply_dropped" }, "${sink.events.map { it.type }}")
        val off = sink.events.single { it.type == "quick_replies_off" }
        assertTrue("3 answers dropped" in off.detail, off.detail)
        assertTrue(car.log.none { it.first > off.tMs && lineCount(it.third) != null }, "a count was sent after quick replies were turned off")
        // The trip itself goes on.
        assertTrue(sink.samples.count { it.key == "rpm" && it.tMs > off.tMs } > 20)
        assertTrue(sink.events.single { it.type == "quick_replies" }.detail.contains("requests counted, 3 dropped"))
    }

    /**
     * A counted request answered by something else than its own positive answer (here the module refuses it once its
     * count is known) is dropped like a cut-short one: what the decoders get is only ever an answer to the request.
     */
    @Test fun aCountedReplyThatIsNotTheRequestsOwnAnswerIsDropped() = runTest {
        val sink = FakeRecordSink()
        var calls = 0
        val car = car(override = { cmd ->
            if (cmd != "222610") null else if (++calls == 2) "7F2231" else "6226100A0B0C"
        })
        record(car, sink, config = quick, store = MemoryStore(mapOf(engineA to BlockClass.MOVING)), untilMs = 90_000)
        assertEquals(1, sink.events.count { it.type == "quick_reply_dropped" })
        assertEquals(0, sink.events.count { it.type == "quick_replies_off" })
        assertTrue(sink.samples.filter { it.key == "did_2610" }.all { it.raw == "0A0B0C" })
        // Asked plain again after the drop, then counted again.
        val sent = car.afterTripStart().map { it.third }.filter { it.startsWith("222610") }
        assertEquals(listOf("222610", "2226101", "222610", "2226101"), sent.take(4), "$sent")
    }

    /**
     * An adapter that takes the digit to mean something else and waits longer than for a plain request: a request
     * whose counted reply was slower twice in a row goes back to plain for good, and the trip keeps its old pace.
     */
    @Test fun requestsWhoseCountedRepliesAreSlowerGoBackToPlain() = runTest {
        val sink = FakeRecordSink()
        val car = car(countedExtraMs = 150)
        record(car, sink, config = quick, untilMs = 60_000)
        val counted = car.counted().groupingBy { it.second to it.third }.eachCount()
        assertTrue(counted.size > 5 && counted.values.all { it <= 2 }, "no request was tried with a count more than twice: $counted")
        val gaveUp = counted.count { it.value == 2 }
        assertEquals(0, sink.events.count { it.type == "quick_reply_dropped" || it.type == "quick_replies_off" })
        val slower = sink.events.filter { it.type == "quick_reply_slower" }
        assertTrue(gaveUp > 5, "$counted")
        assertEquals(5, slower.size, "said for the first five requests only")
        val lastCounted = car.counted().maxOf { it.first }
        val start = sink.starts.single()
        val rpm = sink.samples.filter { it.key == "rpm" && it.tMs > lastCounted }.map { it.tMs }
        assertTrue(rpm.size >= 40 && rpm.zipWithNext { a, b -> b - a }.max() <= 1_000, "rpm ${rpm.size} after ${lastCounted - start} ms")
        assertTrue(sink.samples.count { it.key.startsWith("did_") && it.tMs > lastCounted } > 10, "block reads after ${lastCounted - start} ms")
        val end = sink.events.single { it.type == "quick_replies" }.detail
        assertTrue("$gaveUp back to plain for being slower" in end, end)
    }

    /** An adapter that does not know the digit answers `?`: the first such answer ends the counts, and nothing is lost. */
    @Test fun anAdapterThatRejectsALineCountEndsTheCountsAtOnce() = runTest {
        val sink = FakeRecordSink()
        val car = car(countedAnswer = "?")
        val statuses = record(car, sink, config = quick, untilMs = 60_000)
        assertEquals(1, car.counted().size, "${car.counted()}")
        val off = sink.events.single { it.type == "quick_replies_off" }
        assertTrue("did not accept a line count" in off.detail, off.detail)
        // Only the test's own stop ends the trip: never an engine-off or a lost adapter.
        assertTrue(sink.ends.all { it.reason == "stopped" } && sink.starts.size == 1, "the trip goes on: ${sink.ends.map { it.reason }}")
        assertTrue(statuses.last() is RecorderStatus.Recording)
        val rpm = sink.samples.filter { it.key == "rpm" && it.tMs > off.tMs }.map { it.tMs }
        assertTrue(rpm.size > 50 && rpm.zipWithNext { a, b -> b - a }.max() <= 1_000, "rpm ${rpm.size}")
        assertTrue("1 without an answer" in sink.events.single { it.type == "quick_replies" }.detail)
    }

    /**
     * An adapter that answers NO DATA to every counted request while the plain ones work: each request goes back to
     * plain after failing twice, the third such request ends the counts, and the trip never looks like an engine-off.
     */
    @Test fun countedRequestsThatGetNoAnswerGoBackToPlainAndThenEndTheCounts() = runTest {
        val sink = FakeRecordSink()
        val car = car(countedAnswer = "NO DATA")
        val statuses = record(car, sink, config = quick, untilMs = 90_000)
        val off = sink.events.single { it.type == "quick_replies_off" }
        assertTrue("3 requests got no answer with a line count" in off.detail, off.detail)
        assertEquals(2, sink.events.count { it.type == "quick_reply_failed" }, "the third one is the off event")
        assertTrue(car.counted().groupingBy { it.second to it.third }.eachCount().values.all { it <= 2 }, "${car.counted()}")
        assertTrue(car.log.none { it.first > off.tMs && lineCount(it.third) != null })
        // Only the test's own stop ends the trip: never an engine-off or a lost adapter.
        assertTrue(sink.ends.all { it.reason == "stopped" } && sink.starts.size == 1, "the trip goes on: ${sink.ends.map { it.reason }}")
        assertTrue(statuses.last() is RecorderStatus.Recording)
        val start = sink.starts.single()
        val rpm = sink.samples.filter { it.key == "rpm" && it.tMs >= start }.map { it.tMs }
        assertTrue(rpm.zipWithNext { a, b -> b - a }.max() <= 2_000, "largest rpm gap ${rpm.zipWithNext { a, b -> b - a }.max()}")
        assertEquals(0, sink.events.count { it.type == "quick_reply_dropped" })
    }

    /** One slow counted reply (a Bluetooth hiccup) changes nothing: it takes two in a row. */
    @Test fun oneSlowCountedReplyDoesNotEndTheCounts() = runTest {
        val sink = FakeRecordSink()
        var hiccups = 0
        val car = car(pollExtraMs = { cmd -> if (cmd.length % 2 == 1 && hiccups++ % 7 == 0) 200 else 0 })
        record(car, sink, config = quick, untilMs = 30_000)
        assertEquals(0, sink.events.count { it.type == "quick_reply_slower" })
        assertTrue("0 back to plain" in sink.events.single { it.type == "quick_replies" }.detail)
    }

    @Test fun largestRpmGapUnderOneSecondWhileStopped() = runTest { largestRpmGap(speedKmh = 0) }

    @Test fun silentBlockRetriedEventuallyUnderLoad() = runTest {
        val sink = FakeRecordSink()
        // Every block moves, far more than the moving budget reads per second; 2610 never answers.
        val car = car(speedKmh = 50, silent = setOf(0x2610))
        record(car, sink, blocks = HondaBlocks.data, untilMs = 100_000)
        val silent = car.mode22().filter { it.third == "222610" }.map { it.first }
        assertTrue(silent.size >= 3, "silent block read at $silent")
        assertTrue(silent.zipWithNext { a, b -> b - a }.all { it >= 30_000 }, "backed off between retries: $silent")
        // Classification progresses for every block, VSA included (each needs at least 3 reads); blocks that never
        // changed in the owner's trips start RARE and are read once.
        val reads = car.mode22().groupingBy { it.third }.eachCount()
        val (rare, others) = HondaBlocks.data.map { it to HondaBlocks.command(it) }.partition { it.first in HondaBlocks.neverChanged }
        val few = others.map { it.second }.filter { it != "222610" && (reads[it] ?: 0) < 3 }
        assertTrue(few.isEmpty(), "fewer than 3 reads: $few")
        val unread = rare.map { it.second }.filter { (reads[it] ?: 0) == 0 }
        assertTrue(unread.isEmpty(), "never read: $unread")
    }

    @Test fun failedHeaderSwitchDoesNotMisaddress() = runTest {
        val sink = FakeRecordSink()
        // The first switch to the VSA fails, and so does the second switch to the engine (the first is length learning).
        val car = car(failAtsh = { cmd, n -> (cmd == "ATSHDA28F1" && n == 1) || (cmd == "ATSHDA0EF1" && n == 2) })
        record(car, sink, untilMs = 10_000)
        val log = car.log
        val failedVsa = log.indexOfFirst { it.third == "ATSHDA28F1" }
        assertTrue(failedVsa >= 0)
        // The block request that needed the failed switch is not sent.
        assertTrue(!log[failedVsa + 1].third.startsWith("2240"), "${log.subList(failedVsa, failedVsa + 3)}")
        // Nothing is ever sent to the wrong module: the header is re-sent after each failure.
        val trip = car.afterTripStart()
        fun headerFor(cmd: String) = when {
            cmd.startsWith("2270") -> "DA60F1"
            cmd.startsWith("2240") -> "DA28F1"
            else -> "DA0EF1"
        }
        assertTrue(trip.filter { it.third.startsWith("22") }.all { it.second == headerFor(it.third) }, "$trip")
        assertTrue(trip.filter { it.third.startsWith("01") }.all { it.second == "DA0EF1" }, "$trip")
        assertTrue(log.count { it.third == "ATSHDA28F1" } >= 2 && log.count { it.third == "ATSHDA0EF1" } >= 3)
        assertTrue(sink.samples.any { it.key == "did_4000" }, "the VSA block is read once the switch works")
        assertTrue(sink.samples.count { it.key == "rpm" && it.tMs > 5_000 } > 10)
    }

    @Test fun noLearningAfterSlowTimingFallback() {
        val engine = EcuInfo(HondaBlocks.ENGINE_RESPONSE, setOf(0x0C), emptySet(), emptySet())
        val normal = DiscoveryReport(emptyMap(), listOf(engine), null, true, 40.0)
        assertTrue(learningApplies(on, normal))
        assertFalse(learningApplies(RecorderConfig(), normal))
        // Discovery needed ATSTFF (about 1 s): a silent block would stall a round, and a shorter reply timeout
        // would break the standard readings, so no learning on this connection.
        assertFalse(learningApplies(on, normal.copy(adapterInfo = mapOf("SLOW_TIMING" to "replied: 18DAF10E"))))
        assertFalse(learningApplies(on, normal.copy(ecus = listOf(engine.copy(responseHeader = 0x7E8)))))
    }

    @Test fun stoppedCarGetsMoreBlockReads() = runTest {
        fun FakeRecordSink.blockReads() = samples.count { it.key.startsWith("did_") }
        val stopped = FakeRecordSink()
        record(car(speedKmh = 0), stopped, blocks = HondaBlocks.data, untilMs = 60_000)
        val moving = FakeRecordSink()
        record(car(speedKmh = 50), moving, blocks = HondaBlocks.data, untilMs = testScheduler.currentTime + 60_000)
        assertTrue(moving.blockReads() > 100, "moving ${moving.blockReads()}")
        assertTrue(stopped.blockReads() >= 1.6 * moving.blockReads(), "stopped ${stopped.blockReads()}, moving ${moving.blockReads()}")
    }

    /**
     * Standard rounds of about 700 ms (e.g. single-PID fallback) with a VSA block leading the batch: the VSA read with
     * its two header switches does not fit the 800 ms floor, but the engine blocks behind it do and are still read.
     */
    @Test fun slowStandardRoundsStillReadEngineBlocksBehindAVsaBlock() = runTest {
        val sink = FakeRecordSink()
        // The VSA block is steady and never read yet, so its reserved slot leads every batch; the engine blocks move.
        val store = MemoryStore(mapOf(engineA to BlockClass.MOVING, engineB to BlockClass.MOVING, vsaA to BlockClass.STEADY))
        // The request carrying rpm (sent every round) takes 690 ms: rounds of 690–790 ms.
        val car = car(pollExtraMs = { cmd -> if ("0C" in cmd.drop(2).chunked(2)) 640L else 0L })
        // No priority blocks: they lead every turn and would use up these rounds' time before the scheduler's picks.
        record(car, sink, store = store, priority = emptyList(), untilMs = 30_000)
        val reads = car.afterTripStart().map { it.third }.filter { it.startsWith("22") && it != "22F110" }
        assertTrue(reads.count { it == "222610" || it == "222611" } >= 10, "engine blocks read: $reads")
        assertTrue(reads.none { it == "224000" }, "the VSA read never fits these rounds: $reads")
        assertTrue(sink.samples.any { it.key == "did_2610" } && sink.samples.any { it.key == "did_2611" })
    }

    /** The log index of each standard round's first request (the one carrying rpm), after trip start. */
    private fun LearningCar.roundStarts(): List<Int> {
        val trip = afterTripStart()
        return trip.indices.filter { i -> trip[i].third.startsWith("01") && "0C" in trip[i].third.drop(2).chunked(2) }
    }

    @Test fun priorityBlocksReadEveryRound() = runTest {
        val sink = FakeRecordSink()
        val car = car()
        record(car, sink, stop = { sink.starts.isNotEmpty() && testScheduler.currentTime >= sink.starts.single() + 6_000 })
        val start = sink.starts.single()
        // A round of priority reads every second: 5 rounds in the first 5 s of the trip (plus the one at the start).
        for (id in HondaBlocks.priority) {
            val key = "did_%04x".format(id.did)
            val times = sink.samples.filter { it.key == key && it.tMs >= start }.map { it.tMs }
            assertTrue(times.count { it < start + 5_500 } >= 5, "$key read at ${times.map { it - start }}")
            assertTrue(times.zipWithNext { a, b -> b - a }.all { it in 1_000..1_500 }, "$key read at ${times.map { it - start }}")
            val stat = sink.blockStat(id.did)
            assertEquals(stat.requests, stat.answered, "$stat")
        }
        // Priority blocks answer on their own module's header.
        val trip = car.afterTripStart()
        assertTrue(trip.filter { it.third == "224004" }.all { it.second == "DA28F1" }, "$trip")
        assertTrue(trip.filter { it.third == "222301" || it.third == "222322" }.all { it.second == "DA0EF1" }, "$trip")
    }

    @Test fun odometerReadAtStartAndStoredRaw() = runTest {
        val sink = FakeRecordSink()
        val car = car()
        val statuses = record(car, sink, untilMs = 20_000)
        val odo = sink.samples.filter { it.key == "did_7022" }
        assertEquals(1, odo.size, "$odo")
        assertEquals("18DAF160", odo.single().source)
        assertEquals(ODOMETER_DATA, odo.single().raw)
        assertNull(odo.single().value)
        // In the first round: after its standard request, before the second round's.
        val trip = car.afterTripStart()
        val rounds = car.roundStarts()
        val read = trip.indexOfFirst { it.third == "227022" }
        assertTrue(read in rounds[0]..rounds[1], "odometer at $read, rounds start at ${rounds.take(3)}")
        assertEquals("ATSHDA60F1", trip[read - 1].third)
        assertEquals("DA60F1", trip[read].second)
        // Back to the engine before the next standard request.
        assertTrue(trip.subList(read, rounds[1]).any { it.third == "ATSHDA0EF1" }, "${trip.subList(read, rounds[1])}")
        assertEquals(PollStat("18DAF160", 0x227022, 1, 1), sink.blockStat(0x7022))
        // The live screen sees the decoded odometer.
        val live = statuses.filterIsInstance<RecorderStatus.Recording>().last().latest
        assertEquals(123456.0, live["odometer_car"]?.first)
    }

    /**
     * While a Learning test runs (the boost) every cluster block comes round about every quarter of a minute instead
     * of every two minutes, and the once-a-second blocks still keep their turn.
     */
    @Test fun duringALearningTestTheClusterBlocksAreReadEveryFewSeconds() = runTest {
        val sink = FakeRecordSink()
        val car = car(speedKmh = 0)
        var boost = false
        val config = RecorderConfig(learning = true, clusterBoost = { boost })
        record(car, sink, config = config, stop = {
            if (sink.starts.isNotEmpty() && testScheduler.currentTime >= sink.starts.single() + 40_000) boost = true
            sink.starts.isNotEmpty() && testScheduler.currentTime >= sink.starts.single() + 100_000
        })
        val start = sink.starts.single()
        fun reads(did: Int, from: Long, to: Long) = sink.samples.count { it.key == "did_%04x".format(did) && it.tMs in start + from until start + to }
        // An undecoded block: once in the first 40 s, then at least three times in each of the next two half minutes.
        for (id in HondaBlocks.cluster.filter { it.did !in setOf(0x7022, 0x7029, 0x7028, 0x702A) }) {
            assertEquals(1, reads(id.did, 0, 40_000), "%04x before the boost".format(id.did))
            assertTrue(reads(id.did, 40_000, 70_000) >= 2, "%04x read ${reads(id.did, 40_000, 70_000)} times in the first boosted half minute".format(id.did))
            assertTrue(reads(id.did, 70_000, 100_000) >= 2, "%04x read ${reads(id.did, 70_000, 100_000)} times in the second".format(id.did))
        }
        val wheels = sink.samples.filter { it.key == "did_4004" && it.tMs >= start + 40_000 }.map { it.tMs }
        assertTrue(wheels.zipWithNext { a, b -> b - a }.all { it in 1_000..1_600 }, "did_4004 at ${wheels.map { it - start }}")
        val rpm = sink.samples.filter { it.key == "rpm" && it.tMs >= start + 40_000 }.map { it.tMs }
        assertTrue(rpm.zipWithNext { a, b -> b - a }.max() <= 1_000)
    }

    /** With Honda learning off only the odometer is read, and a boost changes nothing. */
    @Test fun theBoostDoesNothingWithLearningOff() = runTest {
        val sink = FakeRecordSink()
        val car = car()
        record(car, sink, config = RecorderConfig(learning = false, clusterBoost = { true }), untilMs = 70_000)
        assertTrue(car.mode22().all { it.third == "227022" }, "${car.mode22()}")
        assertTrue(car.mode22().size <= 2, "${car.mode22()}")
    }

    @Test fun learningTripReadsEveryClusterBlockSpacedOut() = runTest {
        val sink = FakeRecordSink()
        val car = car()
        record(car, sink, stop = { sink.starts.isNotEmpty() && testScheduler.currentTime >= sink.starts.single() + 100_000 })
        val start = sink.starts.single()
        val reads = car.mode22().filter { it.third.startsWith("2270") }
        // Each of the 14 once, in catalog order (the odometer first), before the fuel block comes round again.
        assertEquals(HondaBlocks.cluster.map { "22%04X".format(it.did) }, reads.take(14).map { it.third }, "$reads")
        assertTrue(reads.all { it.second == "DA60F1" }, "$reads")
        // Never two cluster reads within the gap, so the once-a-second blocks keep their turn.
        assertTrue(reads.zipWithNext { a, b -> b.first - a.first }.all { it >= ClusterSchedule.MIN_GAP_MS }, "${reads.map { it.first - start }}")
        val fuel = sink.samples.filter { it.key == "did_7029" }
        assertTrue(fuel.size >= 4 && fuel.all { it.source == "18DAF160" && it.raw != null && it.value == null }, "$fuel")
        // The second fuel read waits for the first round through all blocks (14 x 2 s); after that about every 15 s.
        val gaps = fuel.zipWithNext { a, b -> b.tMs - a.tMs }
        assertTrue(gaps.first() <= 32_000 && gaps.drop(1).all { it in 15_000..24_000 }, "${fuel.map { it.tMs - start }}")
        val wheels = sink.samples.filter { it.key == "did_4004" && it.tMs >= start }.map { it.tMs }
        assertTrue(wheels.zipWithNext { a, b -> b - a }.all { it in 1_000..1_500 }, "did_4004 at ${wheels.map { it - start }}")
    }

    @Test fun odometerReadWithLearningOff() = runTest {
        val sink = FakeRecordSink()
        val car = car()
        record(car, sink, config = RecorderConfig(), stop = { sink.starts.isNotEmpty() && testScheduler.currentTime >= sink.starts.single() + 61_000 })
        assertEquals(listOf("227022", "227022"), car.mode22().map { it.third }, "at start and a minute later")
        val odo = sink.samples.filter { it.key == "did_7022" }
        assertEquals(2, odo.size)
        assertTrue(odo[1].tMs - odo[0].tMs in 60_000..61_000, "${odo.map { it.tMs }}")
        assertTrue(odo.all { it.source == "18DAF160" && it.raw == ODOMETER_DATA })
    }

    @Test fun noOdometerWithoutTheHondaEngine() {
        val engine = EcuInfo(HondaBlocks.ENGINE_RESPONSE, setOf(0x0C), emptySet(), emptySet())
        val honda = DiscoveryReport(emptyMap(), listOf(engine), null, true, 40.0)
        assertTrue(odometerApplies(honda))
        // After the slow-timing fallback (ATSTFF) a silent cluster would cost about 1 s and stall the standard readings.
        assertFalse(odometerApplies(honda.copy(adapterInfo = mapOf("SLOW_TIMING" to "replied: 18DAF10E"))))
        assertFalse(odometerApplies(honda.copy(ecus = listOf(engine.copy(responseHeader = 0x7E8)))))
    }

    @Test fun noOdometerOnSlowTimingTrip() = runTest {
        val sink = FakeRecordSink()
        val car = car(slowTiming = true, silent = setOf(0x7022))
        record(car, sink, stop = { sink.starts.isNotEmpty() && testScheduler.currentTime >= sink.starts.single() + 20_000 })
        val start = sink.starts.single()
        assertTrue(car.log.any { it.third == "ATSTFF" }, "discovery needed the slow reply timeout")
        assertTrue(car.log.none { it.third == "227022" || it.third == "ATST32" }, "${car.mode22()}")
        val rpm = sink.samples.filter { it.key == "rpm" && it.tMs >= start }.map { it.tMs }
        assertTrue(rpm.size >= 20 && rpm.zipWithNext { a, b -> b - a }.max() <= 1_000, "rpm at ${rpm.map { it - start }}")
    }

    @Test fun odometerOnlyTripUsesShortReplyTimeout() = runTest {
        val sink = FakeRecordSink()
        val car = car()
        record(car, sink, config = RecorderConfig(), untilMs = 10_000)
        assertEquals("off", sink.events.single { it.type == "honda_learning" }.detail)
        val cmds = car.log.map { it.third }
        val timeout = cmds.indexOf("ATST32")
        assertTrue(timeout >= 0 && timeout < cmds.indexOf("227022"), "ATST32 at $timeout, first 227022 at ${cmds.indexOf("227022")}")
    }

    @Test fun silentClusterDoesNotStopTrip() = runTest {
        val sink = FakeRecordSink()
        val car = car(silent = setOf(0x7022))
        record(car, sink, stop = { sink.starts.isNotEmpty() && testScheduler.currentTime >= sink.starts.single() + 400_000 })
        val start = sink.starts.single()
        assertEquals(listOf("stopped"), sink.ends.map { it.reason }, "the trip ran until the test stopped it")
        // Misses at the start, a minute and two minutes in; then 5 minutes' wait, so none before 420 s.
        val odo = car.mode22().filter { it.third == "227022" }.map { it.first - start }
        assertEquals(3, odo.size, "$odo")
        assertTrue(odo.zipWithNext { a, b -> b - a }.all { it in 60_000..61_000 }, "$odo")
        assertEquals(PollStat("18DAF160", 0x227022, 3, 0), sink.blockStat(0x7022))
        assertTrue(sink.samples.none { it.key == "did_7022" })
        // Standard readings never wait for it.
        val rpm = sink.samples.filter { it.key == "rpm" && it.tMs >= start }.map { it.tMs }
        assertTrue(rpm.zipWithNext { a, b -> b - a }.max() <= 1_000, "largest rpm gap")
        assertTrue(rpm.last() >= start + 399_000)
    }

    @Test fun decodedValuesInLatestNotStored() = runTest {
        val sink = FakeRecordSink()
        // Wheel speed bytes 8-11 = 0x1F: 31 × 1.6 = 49.6 km/h each.
        val wheels = "62" + "4004" + "0000000000000000" + "1F1F1F1F"
        val statuses = record(car(override = { if (it == "224004") wheels else null }), sink, untilMs = 10_000)
        val live = statuses.filterIsInstance<RecorderStatus.Recording>().map { it.latest }
        assertTrue(live.any { it["wheel_speed_avg"]?.first == 49.6 }, "${live.lastOrNull()}")
        assertTrue(sink.samples.any { it.key == "did_4004" && it.raw == "00000000000000001F1F1F1F" })
        assertTrue(sink.samples.none { it.source == HondaDecoder.SOURCE || it.key.startsWith("wheel_speed") }, "decoded values not stored")
    }
}
