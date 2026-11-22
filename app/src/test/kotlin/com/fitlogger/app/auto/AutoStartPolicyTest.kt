package com.fitlogger.app.auto

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AutoStartPolicyTest {
    private var now = 1_000_000_000L
    private val policy = AutoStartPolicy({ now })

    private fun minutes(m: Long) = m * 60_000L

    @Test
    fun inVehicleStartsProbe() {
        assertEquals(Decision.Probe(minutes(15), 20_000), policy.on(Trigger.InVehicleEnter))
        assertTrue(policy.state.probing)
    }

    @Test
    fun carBtStartsProbe() {
        assertEquals(Decision.Probe(minutes(15), 20_000), policy.on(Trigger.CarBtConnected))
    }

    @Test
    fun exitStopsProbe() {
        policy.on(Trigger.InVehicleEnter)
        assertEquals(Decision.StopProbe, policy.on(Trigger.InVehicleExit))
        assertFalse(policy.state.probing)
        // Nothing to stop any more, and a connected adapter is never stopped by leaving the vehicle.
        assertEquals(Decision.Ignore, policy.on(Trigger.CarBtDisconnected))
        policy.on(Trigger.CarBtConnected)
        policy.on(Trigger.AdapterConnected)
        assertEquals(Decision.Ignore, policy.on(Trigger.InVehicleExit))
        assertEquals(Decision.Ignore, policy.on(Trigger.CarBtDisconnected))
    }

    @Test
    fun periodicSkippedWhileProbing() {
        policy.on(Trigger.InVehicleEnter)
        now += minutes(14)
        assertEquals(Decision.Ignore, policy.on(Trigger.Periodic))
        policy.on(Trigger.AdapterConnected)
        now += minutes(30)
        assertEquals(Decision.Ignore, policy.on(Trigger.Periodic)) // connected
        policy.on(Trigger.RecorderIdle)
        assertEquals(Decision.SingleAttempt, policy.on(Trigger.Periodic))
    }

    @Test
    fun periodicRateLimited10min() {
        assertEquals(Decision.SingleAttempt, policy.on(Trigger.Periodic))
        policy.on(Trigger.RecorderIdle)
        now += minutes(10) - 1
        assertEquals(Decision.Ignore, policy.on(Trigger.Periodic))
        now += 1
        assertEquals(Decision.SingleAttempt, policy.on(Trigger.Periodic))
    }

    @Test
    fun pauseIgnoresTriggers() {
        policy.on(Trigger.Pause)
        assertTrue(policy.state.paused)
        for (t in listOf(Trigger.InVehicleEnter, Trigger.CarBtConnected, Trigger.Periodic, Trigger.Boot)) {
            now += minutes(20)
            assertEquals(Decision.Ignore, policy.on(t), "$t while paused")
        }
        assertTrue(policy.state.paused)
        assertEquals(Decision.Ignore, policy.on(Trigger.Resume))
        assertFalse(policy.state.paused)
        assertEquals(Decision.Probe(minutes(15), 20_000), policy.on(Trigger.InVehicleEnter))
    }

    @Test
    fun pauseEndsOnExit() {
        policy.on(Trigger.Pause)
        assertEquals(Decision.Ignore, policy.on(Trigger.InVehicleExit))
        assertFalse(policy.state.paused)
        assertEquals(Decision.Probe(minutes(15), 20_000), policy.on(Trigger.InVehicleEnter))

        policy.on(Trigger.Pause)
        assertEquals(Decision.Ignore, policy.on(Trigger.CarBtDisconnected))
        assertFalse(policy.state.paused)
    }

    @Test
    fun pauseEndsAfter4h() {
        policy.on(Trigger.Pause)
        now += minutes(4 * 60) - 1
        assertEquals(Decision.Ignore, policy.on(Trigger.InVehicleEnter))
        assertTrue(policy.state.paused)
        now += 1
        assertEquals(Decision.Probe(minutes(15), 20_000), policy.on(Trigger.InVehicleEnter))
        assertFalse(policy.state.paused)
    }

    @Test
    fun stateRoundTripsThroughCaller() {
        policy.on(Trigger.Pause)
        val restored = AutoStartPolicy({ now }, policy.state)
        assertEquals(Decision.Ignore, restored.on(Trigger.CarBtConnected))
        assertTrue(restored.state.paused)
    }
}
