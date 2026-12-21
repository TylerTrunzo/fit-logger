package com.fitlogger.obd.scan

import com.fitlogger.obd.FakeAdapter
import com.fitlogger.obd.NullSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScanRunnerTest {
    private companion object {
        const val ENG = "18DAF10E"
    }

    private fun ok(vararg lines: String) = listOf(lines.joinToString("\r") + "\r\r>")
    private fun sf(header: String, payloadHex: String) = "%s%02X%s".format(header, payloadHex.length / 2, payloadHex)
    private fun TestScope.clock(): () -> Long = { testScheduler.currentTime }

    /** A small plan with the same shape as the real one: 4 discovery targets, [engineDids] mode 22 DIDs, ... */
    private class TinyPlan(val engineDids: Int = 50, val extraEngine: List<ScanRequest> = emptyList()) : ScanPlanSource {
        private fun eng(service: Int, ident: String) =
            ScanRequest(ScanStep.ENGINE, "0E", "DA0EF1", service, ident, "%02X".format(service) + ident)

        val mode19Calls = mutableListOf<List<String>>()
        val smartCalls = mutableListOf<String>()

        override fun discovery() =
            listOf("0E", "28", "30").map { ScanRequest(ScanStep.DISCOVER, it, "DA${it}F1", 0x22, "F190", "22F190") } +
                ScanRequest(ScanStep.DISCOVER, "func", "DB33F1", 0x22, "F190", "22F190")

        override fun engineBase() = (0 until engineDids).map { eng(0x22, "%04X".format(it)) } + extraEngine
        override fun engineDtcReads() = ScanPlan.engineDtcReads()
        override fun engineMode19(dtcs: List<String>): List<ScanRequest> {
            mode19Calls += dtcs
            return listOf(eng(0x19, "02FF")) + dtcs.map { eng(0x19, "04${it}FF") }
        }
        override fun engineMode24(positiveDids: List<Int>) = ScanPlan.engineMode24(positiveDids)
        override fun moduleSmart(module: String) = listOf(0x0000, 0x0001, 0x0002, 0xF190).also { smartCalls += module }.map {
            ScanRequest(ScanStep.MODULES, module, "DA${module}F1", 0x22, "%04X".format(it), "22%04X".format(it))
        }

        val fullCalls = mutableListOf<String>()

        /** [fullDids] identifiers 0000.. plus F190, like the real 65,536-identifier sweep in small. */
        var fullDids = 50
        override fun moduleFull(module: String) = ((0 until fullDids) + 0xF190).also { fullCalls += module }.map {
            ScanRequest(ScanStep.MODULES, module, "DA${module}F1", 0x22, "%04X".format(it), "22%04X".format(it))
        }
    }

    /** In-memory sink that derives modules, positive DIDs and DTCs from what it stored, as the app's will. */
    private class MemSink(pre: List<ScanRecord> = emptyList()) : ScanSink {
        val stored = pre.toMutableList()
        val batches = mutableListOf<Int>()
        override fun done() = stored.map { it.module to it.request }.toSet()
        override fun records(batch: List<ScanRecord>) {
            stored += batch
            batches += batch.size
        }
        override fun modules() =
            stored.filter { ScanPlan.isDiscoveryProbe(it.module, it.request) }.flatMap { ScanRunner.respondingModules(it.response) }.distinct()
        override fun positiveDids(module: String) =
            stored.filter { it.module == module && it.service == 0x22 && it.outcome == "positive" }.map { it.ident.toInt(16) }
        override fun dtcs() =
            stored.filter { it.module == "0E" && it.service in setOf(0x03, 0x07, 0x0A) && it.outcome == "positive" }
                .flatMap { ScanRunner.engineDtcs(it.response) }
    }

    /**
     * The simulated car. [rpm] and [speed] answer the precondition check (null: the reply is lost, NO DATA);
     * [special] overrides a (header, command, count) reply before the default behaviour below.
     */
    private class Car(
        val rpm: () -> Int? = { 800 },
        val speed: () -> Int? = { 0 },
        val special: (String, String, Int) -> List<String>? = { _, _, _ -> null },
    )

    private fun defaultReply(header: String, cmd: String): List<String> {
        val m = header.substring(2, 4)
        val resp = "18DAF1$m"
        return when {
            cmd == "22F190" && header == "DA0EF1" -> ok(sf(ENG, "62F19041"))
            cmd == "22F190" && header == "DA28F1" -> ok(sf("18DAF128", "7F2231"))
            cmd == "22F190" && header == "DB33F1" -> ok(sf(ENG, "62F19041"), sf("18DAF140", "62F19042"))
            header == "DA0EF1" && cmd.startsWith("22") ->
                if (cmd.substring(2).toInt(16) % 2 == 0) ok(sf(ENG, "62" + cmd.substring(2) + "AA")) else ok(sf(ENG, "7F2231"))
            header == "DA0EF1" && cmd == "03" -> ok(sf(ENG, "43010301"))
            header == "DA0EF1" && cmd == "07" -> ok(sf(ENG, "47010301"))
            header == "DA0EF1" && cmd == "0A" -> ok(sf(ENG, "4A00"))
            header == "DA0EF1" && cmd.startsWith("19") -> ok(sf(ENG, "59" + cmd.substring(2)))
            header == "DA0EF1" && cmd.startsWith("24") -> ok(sf(ENG, "64" + cmd.substring(2) + "00"))
            (m == "28" || m == "40") && cmd.startsWith("22") -> ok(sf(resp, "7F2231"))
            // the cluster: 0005 and F190 answer, everything else is out of range
            m == "60" && (cmd == "220005" || cmd == "22F190") -> ok(sf(resp, "62" + cmd.substring(2) + "0102"))
            m == "60" && cmd.startsWith("22") -> ok(sf(resp, "7F2231"))
            else -> ok("NO DATA")
        }
    }

    private fun fake(car: Car = Car(), delayMs: Long = 0): FakeAdapter {
        var header = ""
        val counts = HashMap<Pair<String, String>, Int>()
        return FakeAdapter(emptyMap(), replyDelayMs = delayMs, replyOverride = { key, _ ->
            if (key.startsWith("ATSH")) header = key.removePrefix("ATSH")
            when {
                key.startsWith("AT") -> ok("OK")
                header == "DA0EF1" && key == "010C" -> car.rpm()?.let { ok(sf(ENG, "410C%04X".format(it * 4))) } ?: ok("NO DATA")
                header == "DA0EF1" && key == "010D" -> car.speed()?.let { ok(sf(ENG, "410D%02X".format(it))) } ?: ok("NO DATA")
                else -> {
                    val n = counts.merge(header to key, 1, Int::plus)!!
                    car.special(header, key, n) ?: defaultReply(header, key)
                }
            }
        })
    }

    private fun sent(fake: FakeAdapter) = fake.written.map { it.trimEnd('\r') }

    /** Scan requests as (header, command), leaving out adapter commands and the precondition check. */
    private fun scanRequests(fake: FakeAdapter): List<Pair<String, String>> {
        var header = ""
        val out = mutableListOf<Pair<String, String>>()
        for (c in sent(fake)) {
            when {
                c.startsWith("ATSH") -> header = c.removePrefix("ATSH")
                c.startsWith("AT") -> {}
                header == "DA0EF1" && (c == "010C" || c == "010D") -> {}
                else -> out += header to c
            }
        }
        return out
    }

    private fun rec(sink: MemSink, module: String, command: String) =
        sink.stored.single { it.module == module && it.request == command }

    @Test fun storesEveryReply() = runTest {
        val sink = MemSink()
        val statuses = ScanRunner.run(fake(), sink, NullSink, clock(), TinyPlan()).toList()

        assertEquals(ScanStatus.Finished, statuses.last())
        // 4 discovery + 50 engine + 3 DTC reads + 2 mode 19 + 26 mode 24 (even DIDs 0..48 and F190)
        // + modules 28 (3: F190 already asked in discovery) and 40 (4)
        assertEquals(92, sink.stored.size)
        assertEquals(sink.stored.size, sink.stored.map { it.module to it.request }.toSet().size)
        assertTrue(sink.batches.all { it in 1..200 })

        val pos = rec(sink, "0E", "220002")
        assertEquals("positive", pos.outcome)
        assertNull(pos.nrc)
        assertEquals(0x22, pos.service)
        assertEquals("0002", pos.ident)
        assertTrue(pos.response.contains("18DAF10E0462" + "0002AA"), pos.response)
        val neg = rec(sink, "0E", "220003")
        assertEquals("negative", neg.outcome)
        assertEquals(0x31, neg.nrc)
        assertEquals("no_reply", rec(sink, "30", "22F190").outcome)
        assertEquals("positive", rec(sink, "func", "22F190").outcome)
        assertEquals("positive", rec(sink, "0E", "03").outcome)
        assertEquals("positive", rec(sink, "0E", "24F190").outcome)
        // tMs is the clock, request is the command, records arrive in run order
        assertTrue(sink.stored.zipWithNext().all { (a, b) -> a.tMs <= b.tMs })
    }

    @Test fun eachRequestSentOnce() = runTest {
        val sink = MemSink()
        val f = fake()
        ScanRunner.run(f, sink, NullSink, clock(), TinyPlan()).toList()
        val reqs = scanRequests(f)
        assertEquals(sink.stored.size, reqs.size)
        assertEquals(reqs.size, reqs.toSet().size)
    }

    @Test fun initAndPreconditionComeFirst() = runTest {
        val f = fake()
        ScanRunner.run(f, MemSink(), NullSink, clock(), TinyPlan()).toList()
        val s = sent(f)
        assertEquals(listOf("ATZ", "ATE0", "ATL0", "ATS0", "ATH1", "ATSP7"), s.take(6))
        assertEquals(listOf("ATST32", "ATSHDA0EF1", "010C", "010D"), s.drop(6).take(4))
        // a short timing for discovery, the normal one after
        val firstScan = s.indexOf("22F190")
        assertTrue(s.subList(0, firstScan).contains("ATST19"))
        val engineStart = s.indexOf("220000")
        assertTrue(s.subList(firstScan, engineStart).contains("ATST32"))
        assertFalse(s.any { it.startsWith("ATCP") })
    }

    @Test fun pendingThenPositive() = runTest {
        lateinit var f: FakeAdapter
        val scope: CoroutineScope = backgroundScope
        val car = Car(special = { h, c, _ ->
            when {
                h != "DA0EF1" -> null
                // final reply in the same adapter reply
                c == "220003" -> ok(sf(ENG, "7F2278"), sf(ENG, "620003AA"))
                // adapter gives up without a prompt; the final reply arrives 3 s later
                c == "220005" -> {
                    scope.launch {
                        delay(3_000)
                        f.inject(sf(ENG, "620005BB") + "\r\r>")
                    }
                    listOf(sf(ENG, "7F2278") + "\r")
                }
                // never a final reply
                c == "220007" -> listOf(sf(ENG, "7F2278") + "\r")
                else -> null
            }
        })
        f = fake(car)
        val sink = MemSink()
        ScanRunner.run(f, sink, NullSink, clock(), TinyPlan(engineDids = 10)).toList()

        val a = rec(sink, "0E", "220003")
        assertEquals("positive", a.outcome)
        assertTrue(a.response.contains("7F2278") && a.response.contains("620003AA"), a.response)
        val b = rec(sink, "0E", "220005")
        assertEquals("positive", b.outcome)
        assertTrue(b.response.contains("7F2278") && b.response.contains("620005BB"), b.response)
        val c = rec(sink, "0E", "220007")
        assertEquals("negative", c.outcome)
        assertEquals(0x78, c.nrc)
        val next = rec(sink, "0E", "220008")
        assertTrue(next.tMs - c.tMs >= 5_000, "waited ${next.tMs - c.tMs} ms")
        assertTrue(next.tMs - c.tMs < 9_000, "waited ${next.tMs - c.tMs} ms")
        // pending DIDs were sent once each, never repeated
        assertEquals(1, scanRequests(f).count { it == "DA0EF1" to "220005" })
        assertEquals(1, scanRequests(f).count { it == "DA0EF1" to "220007" })
    }

    @Test fun busyRetriesThreeTimes() = runTest {
        val car = Car(special = { h, c, n ->
            when {
                h == "DA0EF1" && c == "220009" -> ok(sf(ENG, "7F2221"))
                h == "DA0EF1" && c == "220004" && n == 1 -> ok(sf(ENG, "7F2221"))
                else -> null
            }
        })
        val f = fake(car)
        val sink = MemSink()
        ScanRunner.run(f, sink, NullSink, clock(), TinyPlan(engineDids = 12)).toList()

        val busy = rec(sink, "0E", "220009")
        assertEquals("negative", busy.outcome)
        assertEquals(0x21, busy.nrc)
        assertEquals(4, scanRequests(f).count { it == "DA0EF1" to "220009" })
        assertEquals(4, Regex("7F2221").findAll(busy.response).count())
        val after = rec(sink, "0E", "22000A")
        assertTrue(after.tMs - busy.tMs >= 300, "retries 100 ms apart, took ${after.tMs - busy.tMs}")

        val once = rec(sink, "0E", "220004")
        assertEquals("positive", once.outcome)
        assertEquals(2, scanRequests(f).count { it == "DA0EF1" to "220004" })
        assertTrue(once.response.contains("7F2221") && once.response.contains("620004AA"), once.response)
    }

    @Test fun echoMismatchRetriedOnce() = runTest {
        val car = Car(special = { h, c, n ->
            when {
                // a late reply to the previous DID, then the right one
                h == "DA0EF1" && c == "220006" && n == 1 -> ok(sf(ENG, "620005AA"))
                // always the wrong DID
                h == "DA0EF1" && c == "220008" -> ok(sf(ENG, "620007AA"))
                else -> null
            }
        })
        val f = fake(car)
        val sink = MemSink()
        ScanRunner.run(f, sink, NullSink, clock(), TinyPlan(engineDids = 10)).toList()

        assertEquals("positive", rec(sink, "0E", "220006").outcome)
        assertEquals(2, scanRequests(f).count { it == "DA0EF1" to "220006" })
        val bad = rec(sink, "0E", "220008")
        assertEquals("adapter_error", bad.outcome)
        assertNull(bad.nrc)
        assertEquals(2, scanRequests(f).count { it == "DA0EF1" to "220008" })
        // a mismatched DID never counts as positive for mode 24
        assertFalse(sink.stored.any { it.request == "240008" })
        assertTrue(sink.stored.any { it.request == "240006" })
    }

    /** Runs a plan whose engine list holds [extra], answering [cmd] on the engine with [replyPayload]; returns the stored record. */
    private suspend fun TestScope.echoCase(extra: ScanRequest, replyPayload: String): ScanRecord {
        val car = Car(special = { h, c, _ -> if (h == "DA0EF1" && c == extra.command) ok(sf(ENG, replyPayload)) else null })
        val sink = MemSink()
        ScanRunner.run(fake(car), sink, NullSink, clock(), TinyPlan(engineDids = 2, extraEngine = listOf(extra))).toList()
        return rec(sink, "0E", extra.command)
    }

    private fun eng(service: Int, ident: String) =
        ScanRequest(ScanStep.ENGINE, "0E", "DA0EF1", service, ident, "%02X".format(service) + ident)

    @Test fun mode19SubFunctionEchoChecked() = runTest {
        assertEquals("adapter_error", echoCase(eng(0x19, "0FFF"), "590EFF").outcome)
        assertEquals("positive", echoCase(eng(0x19, "0FFF"), "590FFF").outcome)
    }

    @Test fun mode19DtcEchoChecked() = runTest {
        val req = eng(0x19, "04030100FF")
        assertEquals("adapter_error", echoCase(req, "5904C12300FF").outcome)
        assertEquals("positive", echoCase(req, "590403010000").outcome)
    }

    @Test fun mode1AEchoChecked() = runTest {
        assertEquals("adapter_error", echoCase(eng(0x1A, "87"), "5A88").outcome)
        assertEquals("positive", echoCase(eng(0x1A, "87"), "5A87").outcome)
    }

    @Test fun refusedCommandIsRecordedAndSkipped() = runTest {
        val forbidden = ScanRequest(ScanStep.ENGINE, "0E", "DA0EF1", 0x2E, "F190", "2EF190")
        val f = fake()
        val sink = MemSink()
        val statuses = ScanRunner.run(f, sink, NullSink, clock(), TinyPlan(engineDids = 4, extraEngine = listOf(forbidden))).toList()

        val r = rec(sink, "0E", "2EF190")
        assertEquals("refused", r.outcome)
        assertNull(r.nrc)
        assertFalse(sent(f).any { it.startsWith("2E") })
        assertEquals(ScanStatus.Finished, statuses.last())
        assertTrue(sink.stored.any { it.request == "03" })
    }

    @Test fun pausesWhenMoving() = runTest {
        val car = Car(speed = { if (testScheduler.currentTime >= 30_000) 5 else 0 })
        val f = fake(car, delayMs = 1_000)
        val sink = MemSink()
        val statuses = ScanRunner.run(f, sink, NullSink, clock(), TinyPlan()).toList()

        assertEquals(ScanStatus.Paused("moving"), statuses.last())
        assertFalse(statuses.contains(ScanStatus.Finished))
        val s = sent(f)
        assertEquals("010D", s.last(), "nothing sent after the check: ${s.takeLast(4)}")
        assertEquals(2, s.count { it == "010D" })
        // what was asked before the pause was stored
        assertEquals(scanRequests(f).size, sink.stored.size)
        assertTrue(sink.stored.size in 10 until 92)
    }

    @Test fun pausesWhenEngineOff() = runTest {
        val car = Car(rpm = { if (testScheduler.currentTime >= 30_000) 0 else 750 })
        val f = fake(car, delayMs = 1_000)
        val sink = MemSink()
        val statuses = ScanRunner.run(f, sink, NullSink, clock(), TinyPlan()).toList()

        assertEquals(ScanStatus.Paused("engine_off"), statuses.last())
        val s = sent(f)
        assertEquals("010C", s.last(), "RPM 0: speed is not asked")
        assertEquals(scanRequests(f).size, sink.stored.size)
    }

    @Test fun refusesToStartWhileMoving() = runTest {
        val f = fake(Car(speed = { 5 }))
        val sink = MemSink()
        val statuses = ScanRunner.run(f, sink, NullSink, clock(), TinyPlan()).toList()

        assertEquals(listOf<ScanStatus>(ScanStatus.Paused("moving")), statuses)
        assertEquals(emptyList<Pair<String, String>>(), scanRequests(f))
        assertTrue(sink.stored.isEmpty())
        assertEquals(listOf("ATSHDA0EF1", "010C", "010D"), sent(f).takeLast(3))
        assertEquals(1, sent(f).count { it == "010D" }, "a real speed is not retried")
    }

    @Test fun droppedCheckReplyIsRetried() = runTest {
        // the first check passes; at the 30 s check one 010C and one 010D reply are lost, then answered
        var rpmCalls = 0
        var speedCalls = 0
        val car = Car(
            rpm = { if (++rpmCalls == 2) null else 800 },
            speed = { if (++speedCalls == 2) null else 0 },
        )
        val f = fake(car, delayMs = 1_000)
        val sink = MemSink()
        val statuses = ScanRunner.run(f, sink, NullSink, clock(), TinyPlan()).toList()

        assertEquals(ScanStatus.Finished, statuses.last())
        assertFalse(statuses.any { it is ScanStatus.Paused })
        assertEquals(92, sink.stored.size)
    }

    @Test fun unansweredSpeedPausesWithNoAnswer() = runTest {
        val f = fake(Car(speed = { null }))
        val sink = MemSink()
        val statuses = ScanRunner.run(f, sink, NullSink, clock(), TinyPlan()).toList()

        assertEquals(listOf<ScanStatus>(ScanStatus.Paused("no_answer")), statuses)
        assertEquals(3, sent(f).count { it == "010D" }, "tried three times")
        assertEquals(emptyList<Pair<String, String>>(), scanRequests(f))
        assertTrue(sink.stored.isEmpty())
    }

    @Test fun unansweredRpmPausesWithEngineOff() = runTest {
        val f = fake(Car(rpm = { null }))
        val statuses = ScanRunner.run(f, MemSink(), NullSink, clock(), TinyPlan()).toList()

        assertEquals(listOf<ScanStatus>(ScanStatus.Paused("engine_off")), statuses)
        assertEquals(3, sent(f).count { it == "010C" })
    }

    @Test fun checkDuringDiscoveryUsesScanTimingThenRestores() = runTest {
        // 10 s per reply: the 30 s check falls inside the 4-target discovery
        val f = fake(delayMs = 10_000)
        val statuses = ScanRunner.run(f, MemSink(), NullSink, clock(), TinyPlan(engineDids = 2)).toList()

        assertEquals(ScanStatus.Finished, statuses.last())
        val s = sent(f)
        val firstScan = s.indexOf("22F190")
        val midCheck = s.withIndex().first { it.index > firstScan && it.value == "010C" }.index
        val nextDiscovery = s.withIndex().first { it.index > midCheck && it.value == "22F190" }.index
        assertEquals("ATST32", s.subList(0, midCheck).last { it.startsWith("ATST") }, "check at the normal timing")
        assertEquals("ATST19", s.subList(midCheck, nextDiscovery).last { it.startsWith("ATST") }, "discovery timing back")
    }

    @Test fun resumesFromLastStoredRow() = runTest {
        val full = MemSink()
        ScanRunner.run(fake(), full, NullSink, clock(), TinyPlan()).toList()
        val half = full.stored.size / 2

        val sink = MemSink(full.stored.take(half))
        val f = fake()
        val statuses = ScanRunner.run(f, sink, NullSink, clock(), TinyPlan()).toList()

        assertEquals(ScanStatus.Finished, statuses.last())
        assertEquals(full.stored.drop(half).map { it.request }, scanRequests(f).map { it.second })
        assertEquals(full.stored.map { it.module to it.request }, sink.stored.map { it.module to it.request })
        // a resume re-runs the adapter init and the precondition check before any scan request
        val s = sent(f)
        assertEquals("ATZ", s.first())
        assertEquals(listOf("ATST32", "ATSHDA0EF1", "010C", "010D"), s.drop(6).take(4))
    }

    @Test fun clusterKindAsksOnlyModule60() = runTest {
        val plan = TinyPlan()
        val sink = MemSink()
        val f = fake()
        val statuses = ScanRunner.run(f, sink, NullSink, clock(), plan, ScanKind.CLUSTER_FULL).toList()

        assertEquals(ScanStatus.Finished, statuses.last())
        assertEquals(listOf("60"), plan.fullCalls)
        // no discovery, engine sweep, DTC reads, mode 19 / 24 or smart scan
        assertTrue(plan.smartCalls.isEmpty())
        assertTrue(plan.mode19Calls.isEmpty())
        assertEquals(plan.moduleFull("60").map { "DA60F1" to it.command }, scanRequests(f))
        assertTrue(sink.stored.all { it.module == "60" && it.service == 0x22 })
        assertEquals(51, sink.stored.size)
        assertEquals("positive", rec(sink, "60", "220005").outcome)
        assertEquals("positive", rec(sink, "60", "22F190").outcome)
        assertEquals(0x31, rec(sink, "60", "220001").nrc)
        // same preconditions as the standard scan: init, then RPM and speed from the engine before the first request
        val s = sent(f)
        assertEquals("ATZ", s.first())
        assertEquals(listOf("ATST32", "ATSHDA0EF1", "010C", "010D", "ATSHDA60F1", "220000"), s.drop(6).take(6))
        assertTrue(statuses.filterIsInstance<ScanStatus.Progress>().all { it.step == ScanStep.MODULES && it.module == "60" })

        // the standard kind (the default) never asks for the full sweep
        val standard = TinyPlan()
        ScanRunner.run(fake(), MemSink(), NullSink, clock(), standard).toList()
        assertTrue(standard.fullCalls.isEmpty())
    }

    @Test fun clusterKindResumes() = runTest {
        // the car moves 30 s in: the cluster scan pauses like the standard one, keeping what it asked
        val moving = Car(speed = { if (testScheduler.currentTime >= 30_000) 5 else 0 })
        val sink = MemSink()
        val first = ScanRunner.run(fake(moving, delayMs = 1_000), sink, NullSink, clock(), TinyPlan(), ScanKind.CLUSTER_FULL).toList()
        assertEquals(ScanStatus.Paused("moving"), first.last())
        val asked = sink.stored.map { it.request }
        assertTrue(asked.size in 10 until 51, "${asked.size}")

        // resumed parked: only the rest is asked, and the run ends with every identifier stored once
        val f = fake()
        val plan = TinyPlan()
        val second = ScanRunner.run(f, sink, NullSink, clock(), plan, ScanKind.CLUSTER_FULL).toList()
        assertEquals(ScanStatus.Finished, second.last())
        val all = plan.moduleFull("60").map { it.command }
        assertEquals(all.drop(asked.size), scanRequests(f).map { it.second })
        assertEquals(all, sink.stored.map { it.request })
    }

    @Test fun discoveredModulesGetSmartScan() = runTest {
        val sink = MemSink()
        val f = fake()
        val plan = TinyPlan()
        ScanRunner.run(f, sink, NullSink, clock(), plan).toList()

        // in address order; never the engine (it had the full sweep), the tester, or the functional "func"
        assertEquals(listOf("28", "40"), plan.smartCalls)

        // 28 answered (negatively) and 40 only via the functional address; 30 never answered; 0E and func skipped
        val others = sink.stored.filter { it.module in setOf("28", "30", "40") }
        assertEquals(
            listOf(
                "28" to "22F190", "30" to "22F190", // discovery
                "28" to "220000", "28" to "220001", "28" to "220002", // F190 already asked
                "40" to "220000", "40" to "220001", "40" to "220002", "40" to "22F190",
            ),
            others.map { it.module to it.request },
        )
        val headers = scanRequests(f).map { it.first }.toSet()
        assertEquals(setOf("DA0EF1", "DA28F1", "DA30F1", "DB33F1", "DA40F1"), headers)
        assertEquals(listOf("22F190"), sink.stored.filter { it.module.equals("func", ignoreCase = true) }.map { it.request })
    }

    @Test fun dtcsAreDedupedForMode19() = runTest {
        val plan = TinyPlan(engineDids = 2)
        val sink = MemSink()
        ScanRunner.run(fake(), sink, NullSink, clock(), plan).toList()

        assertEquals(listOf(listOf("030100")), plan.mode19Calls)
        assertEquals("positive", rec(sink, "0E", "1904030100FF").outcome)
    }

    @Test fun respondingModulesAndEngineDtcs() {
        val raw = sf(ENG, "62F19041") + "\r" + sf("18DAF128", "7F2231") + "\r" + sf("7E8", "4100") + "\r\r>"
        assertEquals(listOf("0E", "28"), ScanRunner.respondingModules(raw))
        assertEquals(emptyList<String>(), ScanRunner.respondingModules("NO DATA\r\r>"))
        assertEquals(listOf("030100", "C12300"), ScanRunner.engineDtcs(sf(ENG, "43020301C123") + "\r\r>"))
        assertEquals(emptyList<String>(), ScanRunner.engineDtcs(sf(ENG, "4300") + "\r\r>"))
    }

    /** Module scan car: 30 answers only the 1A87 probe, the engine answers both, 28 and 40 as in [defaultReply]. */
    private val moduleCar = Car(special = { header, cmd, _ ->
        when {
            header == "DA30F1" && cmd == "1A87" -> ok(sf("18DAF130", "5A870102"))
            header == "DA0EF1" && cmd == "1A87" -> ok(sf(ENG, "5A870304"))
            header == "DA28F1" && cmd == "1A87" -> ok(sf("18DAF128", "7F1A11"))
            else -> null
        }
    })

    @Test fun moduleKindFindsModulesByEitherProbe() = runTest {
        val plan = TinyPlan()
        val sink = MemSink()
        val f = fake(moduleCar)
        val statuses = ScanRunner.run(f, sink, NullSink, clock(), plan, ScanKind.MODULES).toList()

        assertEquals(ScanStatus.Finished, statuses.last())
        // 30 was found by 1A87 only, 40 by the functional 22F190; never the engine 0E, the tester or "func"
        assertEquals(listOf("28", "30", "40"), plan.smartCalls)
        // discovery: 22F190 to each target, then 1A87 to each physical one; no engine sweep, DTC reads or mode 19/24
        assertEquals(
            listOf(
                "DA0EF1" to "22F190", "DA28F1" to "22F190", "DA30F1" to "22F190", "DB33F1" to "22F190",
                "DA0EF1" to "1A87", "DA28F1" to "1A87", "DA30F1" to "1A87",
            ),
            scanRequests(f).take(7),
        )
        assertTrue(plan.mode19Calls.isEmpty())
        assertTrue(scanRequests(f).filter { it.first == "DA0EF1" }.map { it.second } == listOf("22F190", "1A87"))
        assertTrue(scanRequests(f).drop(7).all { it.second.startsWith("22") })
        assertEquals(listOf("DA28F1", "DA30F1", "DA40F1"), scanRequests(f).drop(7).map { it.first }.distinct())
        assertEquals("positive", rec(sink, "30", "1A87").outcome)
        assertEquals("no_reply", rec(sink, "30", "22F190").outcome)
        assertEquals(0x11, rec(sink, "28", "1A87").nrc)
        assertEquals("positive", rec(sink, "0E", "1A87").outcome)
        // F190 of 30 was already asked in discovery, so its sweep does not ask it again
        assertEquals(listOf("22F190", "1A87", "220000", "220001", "220002"), sink.stored.filter { it.module == "30" }.map { it.request })
        // the same init and parked check first; the short timing for both probes, the normal one for the sweep
        val s = sent(f)
        assertEquals(listOf("ATZ", "ATE0", "ATL0", "ATS0", "ATH1", "ATSP7"), s.take(6))
        assertEquals(listOf("ATST32", "ATSHDA0EF1", "010C", "010D"), s.drop(6).take(4))
        val firstProbe = s.indexOf("1A87")
        val sweep = s.indexOf("220000")
        assertTrue(s.subList(0, firstProbe).contains("ATST19"))
        assertFalse(s.subList(s.indexOf("22F190"), firstProbe).contains("ATST32"))
        assertTrue(s.subList(firstProbe, sweep).contains("ATST32"))
        val steps = statuses.filterIsInstance<ScanStatus.Progress>().map { it.step }.distinct()
        assertEquals(listOf(ScanStep.DISCOVER, ScanStep.MODULES), steps)
        assertEquals(sink.stored.size, sink.stored.map { it.module to it.request }.toSet().size)
    }

    @Test fun moduleKindResumes() = runTest {
        val full = MemSink()
        ScanRunner.run(fake(moduleCar), full, NullSink, clock(), TinyPlan(), ScanKind.MODULES).toList()
        // stop inside discovery (after the first 1A87) and inside a module sweep
        for (cut in listOf(5, full.stored.size - 3)) {
            val sink = MemSink(full.stored.take(cut))
            val f = fake(moduleCar)
            val plan = TinyPlan()
            val statuses = ScanRunner.run(f, sink, NullSink, clock(), plan, ScanKind.MODULES).toList()
            assertEquals(ScanStatus.Finished, statuses.last())
            assertEquals(full.stored.drop(cut).map { it.request }, scanRequests(f).map { it.second })
            assertEquals(full.stored.map { it.module to it.request }, sink.stored.map { it.module to it.request })
            assertEquals("ATZ", sent(f).first())
        }

        // paused by moving mid-run, then resumed parked: every request ends up stored once
        val moving = Car(speed = { if (testScheduler.currentTime >= 25_000) 5 else 0 }, special = moduleCar.special)
        val sink = MemSink()
        val first = ScanRunner.run(fake(moving, delayMs = 2_000), sink, NullSink, clock(), TinyPlan(), ScanKind.MODULES).toList()
        assertEquals(ScanStatus.Paused("moving"), first.last())
        assertTrue(sink.stored.size in 1 until full.stored.size, "${sink.stored.size} of ${full.stored.size}")
        val second = ScanRunner.run(fake(moduleCar), sink, NullSink, clock(), TinyPlan(), ScanKind.MODULES).toList()
        assertEquals(ScanStatus.Finished, second.last())
        assertEquals(full.stored.map { it.module to it.request }.toSet(), sink.stored.map { it.module to it.request }.toSet())
        assertEquals(full.stored.size, sink.stored.size)
    }

    @Test fun standardScanIgnoresEngine1A87ForModules() = runTest {
        // the engine's 1A87 (its 1A byte sweep) carries a stray frame from another address: it is not a probe
        val plan = TinyPlan(engineDids = 2, extraEngine = listOf(eng(0x1A, "87")))
        val car = Car(special = { header, cmd, _ ->
            if (header == "DA0EF1" && cmd == "1A87") ok(sf(ENG, "5A870304"), sf("18DAF150", "5A870506")) else null
        })
        val sink = MemSink()
        val f = fake(car)
        assertEquals(ScanStatus.Finished, ScanRunner.run(f, sink, NullSink, clock(), plan).toList().last())
        assertTrue(rec(sink, "0E", "1A87").response.contains("18DAF150"))
        assertEquals(listOf("28", "40"), plan.smartCalls)
        // the standard discovery never sends 1A87 to another module
        assertEquals(listOf("DA0EF1"), scanRequests(f).filter { it.second == "1A87" }.map { it.first })
    }

    @Test fun modulesKindName() {
        assertEquals("modules", ScanKind.MODULES.dbName)
        assertEquals(ScanKind.MODULES, ScanKind.of("modules"))
        assertEquals(ScanKind.STANDARD, ScanKind.of(null))
    }

    /** [moduleCar], plus the cluster 60 answering the functional 22F190 (so it is found like any module). */
    private val fullModuleCar = Car(special = { header, cmd, n ->
        if (header == "DB33F1" && cmd == "22F190") {
            ok(sf(ENG, "62F19041"), sf("18DAF140", "62F19042"), sf("18DAF160", "62F19043"))
        } else {
            moduleCar.special(header, cmd, n)
        }
    })

    @Test fun modulesFullKindName() {
        assertEquals("modules_full", ScanKind.MODULES_FULL.dbName)
        assertEquals(ScanKind.MODULES_FULL, ScanKind.of("modules_full"))
    }

    @Test fun modulesFullKindSweepsEveryModuleButEngineAndClusterWithVsaLast() = runTest {
        val plan = TinyPlan()
        val sink = MemSink()
        val f = fake(fullModuleCar)
        val statuses = ScanRunner.run(f, sink, NullSink, clock(), plan, ScanKind.MODULES_FULL).toList()

        assertEquals(ScanStatus.Finished, statuses.last())
        // 28, 30, 40 and 60 answered discovery: never the engine 0E or the cluster 60; 28 (VSA) after the higher 30 and 40
        assertTrue(sink.modules().containsAll(listOf("0E", "28", "30", "40", "60")))
        assertEquals(listOf("30", "40", "28"), plan.fullCalls)
        assertTrue(plan.smartCalls.isEmpty())
        assertTrue(plan.mode19Calls.isEmpty())
        // the same wide discovery as the module scan first
        assertEquals(
            listOf(
                "DA0EF1" to "22F190", "DA28F1" to "22F190", "DA30F1" to "22F190", "DB33F1" to "22F190",
                "DA0EF1" to "1A87", "DA28F1" to "1A87", "DA30F1" to "1A87",
            ),
            scanRequests(f).take(7),
        )
        assertEquals(listOf("DA30F1", "DA40F1", "DA28F1"), scanRequests(f).drop(7).map { it.first }.distinct())
        assertTrue(scanRequests(f).none { it.first == "DA60F1" })
        assertEquals(listOf("22F190", "1A87"), scanRequests(f).filter { it.first == "DA0EF1" }.map { it.second })
        // read-only: only service 22 and the 1A87 probe, besides the AT setup and the 010C / 010D parked checks
        assertTrue(scanRequests(f).all { it.second.startsWith("22") || it.second == "1A87" }, "${scanRequests(f)}")
        assertTrue(sent(f).all { it.startsWith("AT") || it.startsWith("22") || it == "1A87" || it == "010C" || it == "010D" })
        // every planned identifier of each swept module stored once (F190 of 28 and 30 already came from discovery)
        for (m in listOf("28", "30", "40")) {
            val planned = plan.moduleFull(m).map { it.command }.toSet()
            assertTrue(sink.stored.filter { it.module == m }.map { it.request }.toSet().containsAll(planned), m)
        }
        assertEquals(sink.stored.size, sink.stored.map { it.module to it.request }.toSet().size)
        assertEquals(listOf(ScanStep.DISCOVER, ScanStep.MODULES), statuses.filterIsInstance<ScanStatus.Progress>().map { it.step }.distinct())
    }

    @Test fun modulesFullKindResumes() = runTest {
        val full = MemSink()
        ScanRunner.run(fake(fullModuleCar), full, NullSink, clock(), TinyPlan(), ScanKind.MODULES_FULL).toList()

        // a second run on the same sink sends nothing new
        val again = fake(fullModuleCar)
        val repeat = ScanRunner.run(again, full, NullSink, clock(), TinyPlan(), ScanKind.MODULES_FULL).toList()
        assertEquals(ScanStatus.Finished, repeat.last())
        assertTrue(scanRequests(again).isEmpty(), "${scanRequests(again)}")

        // paused by moving mid-run, then resumed parked: every request ends up stored once
        val moving = Car(speed = { if (testScheduler.currentTime >= 60_000) 5 else 0 }, special = fullModuleCar.special)
        val sink = MemSink()
        val first = ScanRunner.run(fake(moving, delayMs = 2_000), sink, NullSink, clock(), TinyPlan(), ScanKind.MODULES_FULL).toList()
        assertEquals(ScanStatus.Paused("moving"), first.last())
        assertTrue(sink.stored.size in 1 until full.stored.size, "${sink.stored.size} of ${full.stored.size}")
        val f = fake(fullModuleCar)
        val second = ScanRunner.run(f, sink, NullSink, clock(), TinyPlan(), ScanKind.MODULES_FULL).toList()
        assertEquals(ScanStatus.Finished, second.last())
        assertEquals(full.stored.map { it.module to it.request }.toSet(), sink.stored.map { it.module to it.request }.toSet())
        assertEquals(full.stored.size, sink.stored.size)
    }

    /** The car for the listen test: [heard11] / [heard29] is what `ATMA` prints on ATSP6 / ATSP7; a lone CR stops it. */
    /** [stop] is the reply to the lone stop CR; a command in [refuse] is answered `?`. */
    private fun listenFake(
        car: Car = Car(),
        heard11: String = "1A00102\r3B4AA\r1A00103\r",
        heard29: String = "",
        stop: List<String> = ok("STOPPED"),
        refuse: Set<String> = emptySet(),
    ): FakeAdapter {
        var header = ""
        var protocol = ""
        return FakeAdapter(emptyMap(), replyOverride = { key, _ ->
            if (key.startsWith("ATSH")) header = key.removePrefix("ATSH")
            if (key.startsWith("ATSP")) protocol = key
            when {
                key == "ATMA" -> listOf(if (protocol == "ATSP6") heard11 else heard29).filter { it.isNotEmpty() }
                key == "" -> stop
                key in refuse -> ok("?")
                key.startsWith("AT") -> ok("OK")
                header == "DA0EF1" && key == "010C" -> car.rpm()?.let { ok(sf(ENG, "410C%04X".format(it * 4))) } ?: ok("NO DATA")
                header == "DA0EF1" && key == "010D" -> car.speed()?.let { ok(sf(ENG, "410D%02X".format(it))) } ?: ok("NO DATA")
                else -> ok("NO DATA")
            }
        })
    }

    private val listenInit = listOf("ATZ", "ATE0", "ATL0", "ATS0", "ATH1", "ATSP7", "ATST32", "ATSHDA0EF1", "010C", "010D")

    @Test fun listenKindOnlyListens() = runTest {
        val sink = MemSink()
        val f = listenFake()
        val statuses = ScanRunner.run(f, sink, NullSink, clock(), TinyPlan(), ScanKind.LISTEN).toList()

        assertEquals(ScanStatus.Finished, statuses.last())
        assertEquals(listenInit + listOf("ATCSM1", "ATSP6", "ATMA", "", "ATSP7", "ATMA", ""), sent(f))
        // 15 s per protocol, nothing else waited for
        assertEquals(2 * BusListen.LISTEN_MS, testScheduler.currentTime)

        assertEquals(2, sink.stored.size)
        val (a, b) = sink.stored
        assertEquals(ScanRecord("bus", 0, "listen_11bit", 0, "ATSP6 ATMA", a.response, "positive", null), a)
        assertTrue(a.response.contains("1A00102\r3B4AA") && a.response.contains("STOPPED"), a.response)
        assertEquals(ScanRecord("bus", 0, "listen_29bit", BusListen.LISTEN_MS, "ATSP7 ATMA", b.response, "no_reply", null), b)
        assertEquals(3, BusListen.parse(a.response, 3).frames)

        val progress = statuses.filterIsInstance<ScanStatus.Progress>()
        assertTrue(progress.all { it.step == ScanStep.LISTEN && it.total == 2 })
        assertEquals(listOf("11-bit" to 0, "29-bit" to 1, "29-bit" to 2), progress.map { it.module to it.done })
    }

    @Test fun listenKindResumesSkippingAStoredProtocol() = runTest {
        val first = ScanRecord("bus", 0, "listen_11bit", 0, "ATSP6 ATMA", "1A00102\r\r>", "positive", null)
        val sink = MemSink(listOf(first))
        val f = listenFake(heard29 = "18DAF10E0641000102\r")
        val statuses = ScanRunner.run(f, sink, NullSink, clock(), TinyPlan(), ScanKind.LISTEN).toList()

        assertEquals(ScanStatus.Finished, statuses.last())
        assertEquals(listenInit + listOf("ATCSM1", "ATSP7", "ATMA", ""), sent(f))
        assertEquals(listOf("ATSP6 ATMA", "ATSP7 ATMA"), sink.stored.map { it.request })
        assertEquals("positive", sink.stored[1].outcome)

        // both stored: only the start and the parked check, then finished
        val again = listenFake()
        assertEquals(ScanStatus.Finished, ScanRunner.run(again, sink, NullSink, clock(), TinyPlan(), ScanKind.LISTEN).toList().last())
        assertEquals(listenInit, sent(again))
        assertEquals(2, sink.stored.size)
    }

    @Test fun listenKindNeedsTheEngineRunningAndParked() = runTest {
        val sink = MemSink()
        val f = listenFake(Car(rpm = { 0 }))
        val statuses = ScanRunner.run(f, sink, NullSink, clock(), TinyPlan(), ScanKind.LISTEN).toList()
        assertEquals(ScanStatus.Paused("engine_off"), statuses.last())
        assertFalse(sent(f).any { it == "ATMA" || it == "ATCSM1" })
        assertTrue(sink.stored.isEmpty())

        val moving = listenFake(Car(speed = { 20 }))
        assertEquals(ScanStatus.Paused("moving"), ScanRunner.run(moving, sink, NullSink, clock(), TinyPlan(), ScanKind.LISTEN).toList().last())
        assertFalse(sent(moving).any { it == "ATMA" })
    }

    @Test fun listenStoppedEarlyByBufferFullSendsNoStop() = runTest {
        val sink = MemSink()
        val f = listenFake(heard11 = "1A00102\r3B4AA\rBUFFER FULL\r\r>", heard29 = "18DAF10E0641000102\r")
        val statuses = ScanRunner.run(f, sink, NullSink, clock(), TinyPlan(), ScanKind.LISTEN).toList()

        assertEquals(ScanStatus.Finished, statuses.last())
        // no lone CR after the 11-bit ATMA (it would repeat ATMA); the 29-bit one is stopped as usual
        assertEquals(listenInit + listOf("ATCSM1", "ATSP6", "ATMA", "ATSP7", "ATMA", ""), sent(f))
        assertEquals(BusListen.LISTEN_MS, testScheduler.currentTime)
        val (a, b) = sink.stored
        assertEquals("ATSP6 ATMA", a.request)
        assertEquals("positive", a.outcome)
        assertTrue("BUFFER FULL" in a.response, a.response)
        assertEquals("ATSP7 ATMA", b.request)
        assertEquals("positive", b.outcome)
        assertTrue("18DAF10E0641000102" in b.response && "1A00102" !in b.response, b.response)
    }

    @Test fun listenWithNoStopPromptStillFinishes() = runTest {
        val sink = MemSink()
        val f = listenFake(stop = emptyList())
        val statuses = ScanRunner.run(f, sink, NullSink, clock(), TinyPlan(), ScanKind.LISTEN).toList()

        assertEquals(ScanStatus.Finished, statuses.last())
        assertEquals(listenInit + listOf("ATCSM1", "ATSP6", "ATMA", "", "ATSP7", "ATMA", ""), sent(f))
        assertEquals(listOf("ATSP6 ATMA", "ATSP7 ATMA"), sink.stored.map { it.request })
        assertEquals("positive", sink.stored[0].outcome)
    }

    @Test fun listenRefusedProtocolIsNotListenedOrStored() = runTest {
        val sink = MemSink()
        val f = listenFake(refuse = setOf("ATSP7"))
        val statuses = ScanRunner.run(f, sink, NullSink, clock(), TinyPlan(), ScanKind.LISTEN).toList()

        assertEquals(ScanStatus.Paused(ScanRunner.ADAPTER_ERROR), statuses.last())
        assertEquals(listenInit + listOf("ATCSM1", "ATSP6", "ATMA", "", "ATSP7"), sent(f))
        assertEquals(listOf("ATSP6 ATMA"), sink.stored.map { it.request })

        // a resume asks the refused protocol again
        val again = listenFake(heard29 = "18DAF10E0641000102\r")
        assertEquals(ScanStatus.Finished, ScanRunner.run(again, sink, NullSink, clock(), TinyPlan(), ScanKind.LISTEN).toList().last())
        assertEquals(listenInit + listOf("ATCSM1", "ATSP7", "ATMA", ""), sent(again))
        assertEquals(listOf("ATSP6 ATMA", "ATSP7 ATMA"), sink.stored.map { it.request })
    }

    @Test fun listenRefusedSilentModeListensToNothing() = runTest {
        val sink = MemSink()
        val f = listenFake(refuse = setOf("ATCSM1"))
        val statuses = ScanRunner.run(f, sink, NullSink, clock(), TinyPlan(), ScanKind.LISTEN).toList()

        assertEquals(ScanStatus.Paused(ScanRunner.ADAPTER_ERROR), statuses.last())
        assertEquals(listenInit + "ATCSM1", sent(f))
        assertTrue(sink.stored.isEmpty())
    }
}
