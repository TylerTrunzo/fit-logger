package com.fitlogger.app.honda

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GuidedTestControllerTest {
    private var now = 0L
    private val marks = mutableListOf<String>()
    private var sendOk = true
    private var beeps = 0
    private val steps = listOf(GuidedStep("a", "A", 60), GuidedStep("b", "B", 30), GuidedStep("final_idle", "F", 10))
    /** startedMs of the trip recording now (null: none). */
    private var trip: Long? = 100L
    private val c = GuidedTestController(steps, clock = { now }, send = { marks += it; sendOk }, beep = { beeps++ }, currentTrip = { trip })

    /** A run that starts at a P question (like the rev and blip steps). */
    private val parkSteps = listOf(GuidedStep("rev_1500", "Rev", 15, askInPark = true, revTarget = 1500), GuidedStep("final_idle", "F", 10))
    private val pc = GuidedTestController(parkSteps, clock = { now }, send = { marks += it; sendOk }, beep = { beeps++ }, currentTrip = { trip })

    /** What a freshly created screen shows: it holds nothing of its own, only reads the holder's view. */
    private class Screen(private val c: GuidedTestController) {
        fun shows() = c.view.value
    }

    @Test fun refusedPrecheckShowsReasonAndStartsNothing() {
        assertFalse(c.start(Precheck.Refused("Start the engine first"), markRefusals = 0))
        assertEquals(GuidedNotice.Refused("Start the engine first"), c.view.value.notice)
        assertNull(c.view.value.step)
        assertTrue(marks.isEmpty())
    }

    @Test fun holderSurvivesScreenRecreation() {
        assertTrue(c.start(Precheck.Ok, markRefusals = 0))
        c.tick(0, 0.0, 750.0)
        now = 61_000
        c.tick(now, 0.0, 750.0) // a ends by itself
        now = 62_000
        c.tick(now, 0.0, 750.0) // b's countdown starts
        now = 72_000
        c.tick(now, 0.0, 750.0)
        val first = Screen(c)
        assertEquals("b", first.shows().step?.id)
        assertEquals(20, first.shows().remainingSeconds)
        // Rotation / dark mode / car mode: the old screen is gone, a new one is made.
        val second = Screen(c)
        assertEquals(first.shows(), second.shows())
        assertEquals(2, second.shows().number)
        assertTrue(second.shows().running)
        // Starting again while it runs changes nothing.
        assertFalse(c.start(Precheck.Ok, markRefusals = 0))
        now = 92_000
        c.tick(now, 0.0, 750.0)
        assertEquals("final_idle", second.shows().step?.id, "the countdown carried on across the recreation")
        assertEquals(listOf("a:start", "a:end", "b:start", "b:end", "final_idle:start"), marks)
        assertEquals(2, beeps, "a beep each time a timed step ended by itself")
    }

    @Test fun stopWritesEndMarkerAndSaysStopped() {
        c.start(Precheck.Ok, markRefusals = 0)
        c.tick(0, 0.0, 750.0)
        c.done()
        c.stop()
        assertEquals(listOf("a:start", "a:end", "b:start", "b:end stopped"), marks)
        assertFalse(c.view.value.running)
        assertEquals(GuidedNotice.Stopped, c.view.value.notice)
    }

    @Test fun finishNotices() {
        c.start(Precheck.Ok, markRefusals = 0)
        c.done(); c.done(); c.done()
        assertEquals(GuidedNotice.Complete, c.view.value.notice)
        assertTrue(c.start(Precheck.Ok, markRefusals = 0), "can run again")
        c.done(); c.done(); c.skip()
        assertEquals(GuidedNotice.FinishedWithSkips, c.view.value.notice, "final_idle skipped: the summary says partial")
        c.start(Precheck.Ok, markRefusals = 0)
        c.tick(1, 2.0, 750.0)
        assertEquals(GuidedNotice.Moved, c.view.value.notice)
        assertTrue(c.view.value.notice!!.isProblem)
        assertFalse(GuidedNotice.Complete.isProblem)
    }

    @Test fun refusedMarkerStopsTheRun() {
        c.start(Precheck.Ok, markRefusals = 3)
        c.onMarkRefusals(3)
        assertTrue(c.view.value.running, "refusals from before the start do not count")
        c.onMarkRefusals(4)
        assertFalse(c.view.value.running)
        assertEquals(GuidedNotice.NoTrip, c.view.value.notice)
        assertEquals("Tap Start logging now first", GuidedNotice.NoTrip.text)
    }

    @Test fun refusalAfterTheEndKeepsTheResult() {
        c.start(Precheck.Ok, markRefusals = 0)
        c.done(); c.done(); c.done()
        c.onMarkRefusals(1)
        assertEquals(GuidedNotice.Complete, c.view.value.notice)
    }

    @Test fun unsentMarkerStopsTheRun() {
        c.start(Precheck.Ok, markRefusals = 0)
        sendOk = false
        c.done()
        assertFalse(c.view.value.running)
        assertEquals(GuidedNotice.NoTrip, c.view.value.notice)
    }

    @Test fun runAtParkQuestionEndsWithItsTripAndNeverTouchesTheNextOne() {
        assertTrue(pc.start(Precheck.Ok, markRefusals = 0))
        pc.tick(now, 0.0, 750.0)
        assertTrue(pc.view.value.askingPark)
        // The owner gives up at the question and switches the engine off: the trip ends.
        trip = null
        now = 5_000
        pc.tick(now, null, null)
        now = TRIP_GONE_GRACE_MS + 5_000
        pc.tick(now, null, null)
        assertFalse(pc.running, "the run ended with its trip")
        assertFalse(pc.view.value.running)
        assertEquals(GuidedNotice.TripEnded, pc.view.value.notice)
        // Next drive: a new trip moves. Nothing is written to it and nothing beeps.
        trip = 200L
        now += 60_000
        pc.tick(now, 40.0, 2000.0)
        pc.confirmPark()
        pc.done()
        pc.skip()
        pc.stop()
        assertTrue(marks.isEmpty(), "no marker on any trip: $marks")
        assertEquals(0, beeps)
        assertEquals(GuidedNotice.TripEnded, pc.view.value.notice)
    }

    @Test fun anotherTripEndsTheRunAtOnceWithoutAMarker() {
        pc.start(Precheck.Ok, markRefusals = 0)
        pc.tick(now, 0.0, 750.0)
        trip = 200L // the old trip ended and a new one started between two ticks
        now = 1_000
        pc.tick(now, 30.0, 1500.0)
        assertFalse(pc.running)
        assertEquals(GuidedNotice.TripEnded, pc.view.value.notice)
        assertTrue(marks.isEmpty(), "no aborted:moving on the new trip: $marks")
        assertEquals(0, beeps)
    }

    @Test fun staleTapOnANewTripWritesNothing() {
        pc.start(Precheck.Ok, markRefusals = 0)
        trip = 200L
        pc.confirmPark() // "Yes" tapped the next day, before any tick noticed
        assertFalse(pc.running)
        assertTrue(marks.isEmpty(), "$marks")
        assertEquals(GuidedNotice.TripEnded, pc.view.value.notice)
    }

    @Test fun shortLinkLossKeepsTheRun() {
        c.start(Precheck.Ok, markRefusals = 0)
        c.tick(now, 0.0, 750.0)
        trip = null // reconnecting: the trip is still open, but not recording
        now = TRIP_GONE_GRACE_MS - 1_000
        c.tick(now, null, null)
        assertTrue(c.running, "within the grace period")
        trip = 100L // the same trip continues after the reconnect
        now += 2_000
        c.tick(now, 0.0, 750.0)
        assertTrue(c.running)
        trip = null
        now += TRIP_GONE_GRACE_MS - 1_000
        c.tick(now, null, null)
        assertTrue(c.running, "the grace period starts again at each loss")
        assertEquals(listOf("a:start"), marks.take(1))
    }
}
