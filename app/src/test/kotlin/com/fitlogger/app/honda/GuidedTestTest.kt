package com.fitlogger.app.honda

import com.fitlogger.obd.record.TripSummarizer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GuidedTestTest {
    private val marks = mutableListOf<String>()

    private fun run(steps: List<GuidedStep>) = GuidedTestRun(steps) { marks += it }

    @Test fun stepsMatchSpec() {
        val ids = GUIDED_STEPS.map { it.id }
        val expected = listOf(
            "baseline",
            "ac_on", "ac_off",
            "fan_1", "fan_2", "fan_3", "fan_4", "fan_off",
            "lights_low", "lights_high", "lights_off",
            "defrost_on", "defrost_off",
            "seat_heat_on", "seat_heat_off",
            "steer_left", "steer_right", "steer_center",
            "brake_1", "brake_2", "brake_3",
            "gear_p", "gear_r", "gear_n", "gear_d", "gear_l", "gear_p2",
            "rev_1500", "rev_2000", "rev_2500", "rev_release",
            "blip_1", "blip_2", "blip_3",
            "loads_all_on", "loads_all_off",
            "dash_park_brake_off", "dash_park_brake_on", "dash_door_open", "dash_door_closed", "dash_belt_off", "dash_belt_on",
            "dash_signal_left", "dash_signal_right", "dash_signal_off", "dash_hazards_on", "dash_hazards_off",
            "dash_wipers_on", "dash_wipers_off",
            "final_idle",
        )
        assertEquals(expected, ids)
        // The 13 groups of the spec's table: the id up to its last part (fan_1 → fan) groups the steps.
        val groups = listOf(
            listOf("baseline"), listOf("ac_on", "ac_off"), ids.filter { it.startsWith("fan_") },
            ids.filter { it.startsWith("lights_") }, ids.filter { it.startsWith("defrost_") },
            ids.filter { it.startsWith("seat_heat_") }, ids.filter { it.startsWith("steer_") },
            ids.filter { it.startsWith("brake_") }, ids.filter { it.startsWith("gear_") }, ids.filter { it.startsWith("rev_") },
            ids.filter { it.startsWith("blip_") }, ids.filter { it.startsWith("loads_all_") },
            ids.filter { it.startsWith("dash_") }, listOf("final_idle"),
        )
        assertEquals(14, groups.size)
        // The dashboard steps last long enough for the cluster's blocks to come round twice.
        assertTrue(GUIDED_STEPS.filter { it.id.startsWith("dash_") }.all { (it.seconds ?: 0) >= 20 })
        assertEquals(ids, groups.flatten(), "every step belongs to exactly one group, in order")
        assertEquals("baseline", GUIDED_STEPS.first().id)
        assertEquals("final_idle", GUIDED_STEPS.last().id)

        val byId = GUIDED_STEPS.associateBy { it.id }
        val seconds = mapOf(
            "baseline" to 60, "ac_on" to 45, "ac_off" to 45, "fan_1" to 15, "fan_off" to 15,
            "lights_low" to 30, "lights_high" to 15, "lights_off" to 30, "defrost_on" to 45, "defrost_off" to 30,
            "seat_heat_on" to 30, "seat_heat_off" to 30, "steer_left" to 10, "steer_center" to 10,
            "rev_1500" to 15, "rev_release" to 15, "loads_all_on" to 30, "loads_all_off" to 30, "final_idle" to 60,
        )
        for ((id, s) in seconds) assertEquals(s, byId.getValue(id).seconds, id)
        assertEquals(30, ids.filter { it.startsWith("brake_") }.sumOf { byId.getValue(it).seconds ?: 0 }, "brake group 30 s")
        assertEquals(30, ids.filter { it.startsWith("blip_") }.sumOf { byId.getValue(it).seconds ?: 0 }, "blip group 30 s")
        for (id in ids.filter { it.startsWith("gear_") }) assertTrue(byId.getValue(id).seconds in 10..15, id)

        assertEquals(1500, byId.getValue("rev_1500").revTarget)
        assertEquals(2000, byId.getValue("rev_2000").revTarget)
        assertEquals(2500, byId.getValue("rev_2500").revTarget)
        assertEquals(listOf("rev_1500", "rev_2000", "rev_2500"), GUIDED_STEPS.filter { it.revTarget != null }.map { it.id })
        val inPark = GUIDED_STEPS.filter { it.askInPark }.map { it.id }
        assertEquals(ids.filter { it.startsWith("rev_") || it.startsWith("blip_") }, inPark, "groups 10 and 11 ask for P")
        for (st in GUIDED_STEPS) assertTrue(st.instruction.isNotBlank(), st.id)
        assertTrue(byId.getValue("rev_1500").instruction.contains("P"))
    }

    @Test fun precheckReasons() {
        assertEquals(
            Precheck.Refused("Tap Start logging now first"),
            precheck(recording = false, learningOn = true, tripLearning = false, speedKmh = 0.0, rpm = 750.0),
        )
        assertEquals(Precheck.Refused("Turn on Honda readings in Settings first"), precheck(true, false, false, 0.0, 750.0))
        assertEquals(Precheck.Refused("Turn on Honda readings in Settings first"), precheck(true, false, true, 0.0, 750.0), "switch off wins")
        assertEquals(Precheck.Refused("The car must be standing still"), precheck(true, true, true, 3.0, 750.0))
        assertEquals(Precheck.Refused("The car must be standing still"), precheck(true, true, true, null, 750.0), "unknown speed is not standing still")
        assertEquals(Precheck.Refused("Start the engine first"), precheck(true, true, true, 0.0, 0.0))
        assertEquals(Precheck.Refused("Start the engine first"), precheck(true, true, true, 0.0, null))
        assertEquals(Precheck.Ok, precheck(true, true, true, 0.0, 750.0))
        // The first failing check is the reason.
        assertEquals(Precheck.Refused("Tap Start logging now first"), precheck(false, false, false, 20.0, null))
    }

    @Test fun precheckUsesTheTripsLearningFlag() {
        // Switch on, but this trip reads no blocks (switch turned on mid-connection, or discovery ruled it out).
        assertEquals(
            Precheck.Refused("Learning starts from the next connection: stop and start logging, then try again"),
            precheck(recording = true, learningOn = true, tripLearning = false, speedKmh = 0.0, rpm = 750.0),
        )
        assertEquals(Precheck.Ok, precheck(recording = true, learningOn = true, tripLearning = true, speedKmh = 0.0, rpm = 750.0))
    }

    @Test fun stopWritesEndMarker() {
        val r = run(listOf(GuidedStep("a", "A", 60), GuidedStep("b", "B", 10)))
        r.start()
        r.tick(0, 0.0, 750.0)
        r.stop()
        assertEquals(listOf("a:start", "a:end stopped"), marks)
        assertTrue(r.finished)
        assertFalse(r.completed)
        r.tick(100_000, 0.0, 750.0)
        r.stop()
        assertEquals(2, marks.size, "nothing after the stop")
    }

    @Test fun completedOnlyWhenLastStepEnds() {
        val ended = run(listOf(GuidedStep("a", "A", 10), GuidedStep("final_idle", "F", 10)))
        ended.start(); ended.done(); ended.done()
        assertTrue(ended.finished && ended.completed)
        val skipped = run(listOf(GuidedStep("a", "A", 10), GuidedStep("final_idle", "F", 10)))
        skipped.start(); skipped.done(); skipped.skip()
        assertTrue(skipped.finished)
        assertFalse(skipped.completed)
    }

    @Test fun summaryRuleMatchesLastStep() {
        assertEquals(TripSummarizer.LEARNING_TEST_COMPLETE_MARKER, GUIDED_STEPS.last().id + ":end")
    }

    @Test fun timedStepEndsItself() {
        val r = run(listOf(GuidedStep("a", "A", 60), GuidedStep("b", "B", 10)))
        r.start()
        assertEquals(listOf("a:start"), marks)
        r.tick(1_000, 0.0, 750.0)
        assertEquals(60, r.remainingSeconds(1_000))
        r.tick(60_999, 0.0, 750.0)
        assertEquals("a", r.current?.id, "not yet 60 s")
        r.tick(61_000, 0.0, 750.0)
        assertEquals(listOf("a:start", "a:end", "b:start"), marks)
        assertEquals("b", r.current?.id)
        r.tick(62_000, 0.0, 750.0)
        r.tick(72_000, 0.0, 750.0)
        assertEquals(listOf("a:start", "a:end", "b:start", "b:end"), marks)
        assertTrue(r.finished)
        assertNull(r.current)
        r.tick(90_000, 0.0, 750.0)
        assertEquals(4, marks.size, "nothing after the end")
    }

    @Test fun doneEndsStepEarly() {
        val r = run(listOf(GuidedStep("a", "A", 60), GuidedStep("b", "B", null)))
        r.start()
        r.tick(0, 0.0, 750.0)
        r.done()
        assertEquals(listOf("a:start", "a:end", "b:start"), marks)
        r.tick(1_000_000, 0.0, 750.0)
        assertEquals("b", r.current?.id, "an untimed step waits for Done")
        r.done()
        assertTrue(r.finished)
    }

    @Test fun skipMarksSkipped() {
        val r = run(listOf(GuidedStep("seat_heat_on", "S", 30), GuidedStep("c", "C", 10)))
        r.start()
        r.skip()
        assertEquals(listOf("seat_heat_on:start", "seat_heat_on:skipped", "c:start"), marks)
        assertEquals("c", r.current?.id)
    }

    @Test fun movingAborts() {
        val r = run(listOf(GuidedStep("a", "A", 60), GuidedStep("b", "B", 10)))
        r.start()
        r.tick(0, 0.0, 750.0)
        r.tick(1_000, null, 750.0)
        assertFalse(r.finished, "unknown speed does not abort")
        r.tick(2_000, 1.0, 750.0)
        assertEquals(listOf("a:start", "aborted:moving"), marks)
        assertTrue(r.finished)
        assertTrue(r.abortedMoving)
        assertNull(r.current)
        r.done()
        r.skip()
        r.tick(3_000, 5.0, 750.0)
        assertEquals(2, marks.size, "nothing after the abort")
    }

    @Test fun movingAbortsWhileAskingForPark() {
        val r = run(listOf(GuidedStep("rev_1500", "R", 15, askInPark = true, revTarget = 1500)))
        r.start()
        assertTrue(r.askingPark)
        r.tick(0, 2.0, 750.0)
        assertEquals(listOf("aborted:moving"), marks)
        assertTrue(r.finished)
    }

    @Test fun parkQuestionComesFirst() {
        val r = run(listOf(GuidedStep("gear_p2", "G", 10), GuidedStep("rev_1500", "R", 15, askInPark = true, revTarget = 1500), GuidedStep("blip_1", "B", 10, askInPark = true)))
        r.start()
        r.tick(0, 0.0, 750.0)
        r.tick(10_000, 0.0, 750.0)
        assertEquals("rev_1500", r.current?.id)
        assertTrue(r.askingPark)
        assertEquals(listOf("gear_p2:start", "gear_p2:end"), marks, "no start before Yes")
        r.tick(500_000, 0.0, 750.0)
        assertEquals("rev_1500", r.current?.id, "the question has no countdown")
        r.done()
        assertTrue(r.askingPark, "Done does not answer the question")
        r.confirmPark()
        assertFalse(r.askingPark)
        assertEquals("rev_1500:start", marks.last())
        r.skip()
        assertEquals(listOf("gear_p2:start", "gear_p2:end", "rev_1500:start", "rev_1500:skipped"), marks)
        assertEquals("blip_1", r.current?.id)
        assertTrue(r.askingPark, "every in-P step asks again")
        r.skip()
        assertEquals("blip_1:skipped", marks.last())
        assertFalse(marks.contains("blip_1:start"), "skipped at the question: never started")
        assertTrue(r.finished)
    }

    @Test fun revStepRecordsAverageRpm() {
        val r = run(listOf(GuidedStep("rev_2000", "R", 15, askInPark = true, revTarget = 2000), GuidedStep("blip_1", "B", 10, askInPark = true)))
        r.start()
        r.tick(0, 0.0, 760.0) // while asking: not counted
        r.confirmPark()
        r.tick(1_000, 0.0, 1900.0)
        r.tick(2_000, 0.0, 2100.0)
        r.tick(3_000, 0.0, null)
        r.tick(4_000, 0.0, 2003.0)
        r.tick(16_000, 0.0, 2000.0)
        assertEquals(listOf("rev_2000:start", "rev_2000:end rpm=2001"), marks)
        // A step without a target writes a plain end.
        r.confirmPark()
        r.tick(17_000, 0.0, 3000.0)
        r.done()
        assertEquals("blip_1:end", marks.last())
    }

    @Test fun revStepWithNoReadingWritesPlainEnd() {
        val r = run(listOf(GuidedStep("rev_1500", "R", 15, askInPark = true, revTarget = 1500)))
        r.start()
        r.confirmPark()
        r.done()
        assertEquals(listOf("rev_1500:start", "rev_1500:end"), marks)
    }

    @Test fun onlyFreshReadingsCount() {
        val latest = mapOf("speed" to (0.0 to 10_000L), "rpm" to (800.0 to 4_000L))
        assertEquals(0.0, freshValue(latest, "speed", 15_000))
        assertNull(freshValue(latest, "speed", 15_001), "older than 5 s")
        assertNull(freshValue(latest, "rpm", 10_000))
        assertNull(freshValue(latest, "coolant_1", 10_000))
    }

    @Test fun easeOffAbove3200() {
        assertNull(revHint(null))
        assertNull(revHint(2500.0))
        assertNull(revHint(3200.0))
        assertEquals("Ease off", revHint(3201.0))
        assertEquals("Ease off", revHint(4500.0))
    }
}
