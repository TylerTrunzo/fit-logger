package com.fitlogger.obd.record

import com.fitlogger.obd.DiscoveryReport
import com.fitlogger.obd.EcuInfo
import com.fitlogger.obd.FakeAdapter
import com.fitlogger.obd.RecordingSink
import com.fitlogger.obd.honda.BlockClass
import com.fitlogger.obd.honda.BlockId
import com.fitlogger.obd.honda.HondaBlocks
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

/**
 * A 29-bit Honda with an engine ECU (requests `DA0EF1`, answers `18DAF10E`) and a VSA module (`DA28F1` / `18DAF128`).
 * Mode 01 is answered by the engine only (never while the VSA header is selected). Mode 22: the engine answers any
 * identifier outside 40xx, the VSA answers 40xx and F1xx; anything else is refused with `7F2231`. Block 2611 is
 * the constant [LONG_BLOCK] (multi-frame), 4000 a constant short one; every other block changes with time.
 * Every command takes 50 ms; a [slow] block 120 ms; a [silent] block gets NO DATA after the adapter's reply timeout
 * (`ATST` × 4 ms, default `32` = 200 ms).
 */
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
) {
    private var protocol = "6"
    private var adapterTimeout = 0x32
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
        else -> null
    }

    private val bitmaps = mapOf("0100" to "4100903C8001", "0120" to "412000008001", "0140" to "414080000001", "0160" to "416002000000")
    private val vinHex = "1HGTEST0000000001".map { "%02X".format(it.code) }.joinToString("")

    private fun block(module: String, did: Int, t: Long): String {
        val vsaDid = did in 0x4000..0x40FF
        val answers = if (module == "28") vsaDid || did in 0xF100..0xF1FF else !vsaDid
        if (!answers) return "7F2231"
        val data = when (did) {
            0x2611 -> LONG_BLOCK
            0x4000 -> "1234"
            0xF110 -> "3337383035"
            else -> "%08X".format(t)
        }
        return "62%04X".format(did) + data
    }

    fun reply(cmd: String, n: Int): List<String> {
        val t = now()
        log += Triple(t, header, cmd)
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
                val module = when (header) { "DA0EF1" -> "0E"; "DA28F1" -> "28"; else -> return ok("NO DATA") }
                val did = cmd.drop(2).toInt(16)
                val payload = override(cmd) ?: if (did in silent) "NO DATA" else block(module, did, t)
                if (payload == "NO DATA") ok(payload) else ok(*frames("18DAF1$module", payload))
            }
            header == "DA28F1" -> ok("NO DATA") // the VSA module does not answer OBD services
            cmd in bitmaps -> if (protocol == "7") ok(*frames("18DAF10E", bitmaps.getValue(cmd))) else ok("NO DATA")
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

    /** Time beyond the 50 ms every command takes. */
    private fun extraDelay(cmd: String): Long {
        if (cmd.startsWith("01") && cmd.length >= 4) return pollExtraMs(cmd)
        if (!cmd.startsWith("22") || cmd.length != 6) return 0
        val did = cmd.drop(2).toInt(16)
        return when {
            did in silent -> adapterTimeout * 4L - 50
            slow(did) -> 70
            else -> 0
        }
    }

    val adapter = FakeAdapter(emptyMap(), replyDelayMs = 50, replyOverride = ::reply, extraDelayMs = ::extraDelay)

    /** Log entries after the once-per-trip DTC reads at trip start (the last `0A`). */
    fun afterTripStart() = log.drop(log.indexOfFirst { it.third == "0A" } + 1)

    fun mode22() = log.filter { it.third.startsWith("22") }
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

    private fun TestScope.clock(): () -> Long = { testScheduler.currentTime }

    private fun TestScope.car(
        rpm: (Long) -> Int = { 800 },
        speedKmh: Int = 50,
        override: (String) -> String? = { null },
        slow: (Int) -> Boolean = { false },
        silent: Set<Int> = emptySet(),
        failAtsh: (String, Int) -> Boolean = { _, _ -> false },
        pollExtraMs: (String) -> Long = { 0 },
    ) = LearningCar(clock(), rpm, speedKmh, override, slow, silent, failAtsh, pollExtraMs)

    private suspend fun TestScope.record(
        car: LearningCar,
        sink: FakeRecordSink,
        config: RecorderConfig = on,
        store: BlockClassStore? = null,
        blocks: List<BlockId> = catalog,
        identification: List<BlockId> = ids,
        untilMs: Long = Long.MAX_VALUE,
        stop: () -> Boolean = { false },
    ): List<RecorderStatus> =
        TripRecorder.run(car.adapter, sink, RecordingSink(), clock(), null, config, store, blocks, identification)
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
        assertTrue(car.log.none { it.third.startsWith("22") || it.third == "ATSHDA28F1" }, "${car.mode22()}")
        assertEquals("off", sink.events.single { it.type == "honda_learning" }.detail)
        assertTrue(sink.once.none { it.kind == "honda_id" })
        assertTrue(sink.samples.none { it.key.startsWith("did_") })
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
            listOf(mapOf(engineA to BlockClass.MOVING, engineB to BlockClass.STEADY, vsaA to BlockClass.STEADY)),
            store.saved,
        )
        // The remembered class is used from the start: a steady block is read once, not three times.
        assertEquals(1, car.mode22().count { it.third == "224000" })
    }

    /**
     * Full catalog, every third block takes 120 ms, three blocks (one VSA) never answer (200 ms adapter timeout): the
     * fast tier is still read at least once per second, and VSA blocks are not starved by the header-switch reserve.
     */
    private suspend fun TestScope.largestRpmGap(speedKmh: Int) {
        val sink = FakeRecordSink()
        val silent = setOf(0x2620, 0x2630, 0x4005)
        val car = car(speedKmh = speedKmh, slow = { it % 3 == 0 }, silent = silent)
        record(car, sink, blocks = HondaBlocks.data, identification = HondaBlocks.identification, untilMs = 70_000)
        val start = sink.starts.single()
        val rpm = sink.samples.filter { it.key == "rpm" && it.tMs >= start }.map { it.tMs }
        val gap = rpm.zipWithNext { a, b -> b - a }.max()
        assertTrue(gap <= 1_000, "largest rpm gap $gap ms")
        assertTrue(rpm.size >= 60, "rpm samples ${rpm.size}")
        val silentCmds = silent.map { "22%04X".format(it) }
        assertEquals(silentCmds.toSet(), car.mode22().map { it.third }.filter { it in silentCmds }.toSet(), "silent blocks read")
        assertTrue(car.log.any { it.third == "ATST32" }, "block reads use the 200 ms adapter reply timeout")
        assertTrue(car.mode22().count { it.third.startsWith("2240") } > 20, "VSA blocks read")
        assertTrue(sink.samples.count { it.key.startsWith("did_") } > 300)
    }

    @Test fun largestRpmGapUnderOneSecondWhileMoving() = runTest { largestRpmGap(speedKmh = 50) }

    @Test fun largestRpmGapUnderOneSecondWhileStopped() = runTest { largestRpmGap(speedKmh = 0) }

    @Test fun silentBlockRetriedEventuallyUnderLoad() = runTest {
        val sink = FakeRecordSink()
        // Every block moves, far more than the moving budget reads per second; 2620 never answers.
        val car = car(speedKmh = 50, silent = setOf(0x2620))
        record(car, sink, blocks = HondaBlocks.data, untilMs = 100_000)
        val silent = car.mode22().filter { it.third == "222620" }.map { it.first }
        assertTrue(silent.size >= 3, "silent block read at $silent")
        assertTrue(silent.zipWithNext { a, b -> b - a }.all { it >= 30_000 }, "backed off between retries: $silent")
        // Classification progresses for every block, VSA included (each needs at least 3 reads).
        val reads = car.mode22().groupingBy { it.third }.eachCount()
        val few = HondaBlocks.data.map { HondaBlocks.command(it) }.filter { it != "222620" && (reads[it] ?: 0) < 3 }
        assertTrue(few.isEmpty(), "fewer than 3 reads: $few")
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
        assertTrue(log[failedVsa + 1].third != "224000", "${log.subList(failedVsa, failedVsa + 3)}")
        // Nothing is ever sent to the wrong module: the header is re-sent after each failure.
        val trip = car.afterTripStart()
        assertTrue(trip.filter { it.third == "224000" }.all { it.second == "DA28F1" }, "$trip")
        assertTrue(trip.filter { it.third.startsWith("22") && it.third != "224000" }.all { it.second == "DA0EF1" }, "$trip")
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
        record(car, sink, store = store, untilMs = 30_000)
        val reads = car.afterTripStart().map { it.third }.filter { it.startsWith("22") && it != "22F110" }
        assertTrue(reads.count { it == "222610" || it == "222611" } >= 10, "engine blocks read: $reads")
        assertTrue(reads.none { it == "224000" }, "the VSA read never fits these rounds: $reads")
        assertTrue(sink.samples.any { it.key == "did_2610" } && sink.samples.any { it.key == "did_2611" })
    }
}
