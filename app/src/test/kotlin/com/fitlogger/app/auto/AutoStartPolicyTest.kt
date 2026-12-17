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
        assertEquals(Decision.EndWatch, policy.on(Trigger.InVehicleExit))
        assertEquals(Decision.EndWatch, policy.on(Trigger.CarBtDisconnected))
    }

    @Test
    fun periodicSkippedWhileProbing() {
        policy.on(Trigger.InVehicleEnter)
        now += minutes(14)
        assertEquals(Decision.Ignore, policy.on(Trigger.Periodic))
        policy.on(Trigger.AdapterConnected)
        now += minutes(30)
        assertEquals(Decision.Ignore, policy.on(Trigger.Periodic)) // connected
        policy.on(Trigger.RecorderIdle())
        assertEquals(Decision.SingleAttempt, policy.on(Trigger.Periodic))
    }

    @Test
    fun periodicRateLimited10min() {
        assertEquals(Decision.SingleAttempt, policy.on(Trigger.Periodic))
        policy.on(Trigger.RecorderIdle())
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

    private val hour = minutes(60)

    private fun connectedIdle(hadTrip: Boolean) {
        policy.on(Trigger.AdapterConnected)
        policy.on(Trigger.RecorderIdle(connected = true, hadTrip = hadTrip))
    }

    @Test
    fun periodicQuietHourAfterTrip() {
        connectedIdle(hadTrip = true)
        now += hour - 1
        assertEquals(Decision.Ignore, policy.on(Trigger.Periodic))
        now += 1
        assertEquals(Decision.SingleAttempt, policy.on(Trigger.Periodic))
    }

    @Test
    fun backoffDoublesUpToFourHours() {
        for (h in listOf(1L, 2L, 4L, 4L)) {
            connectedIdle(hadTrip = false)
            now += h * hour - 1
            assertEquals(Decision.Ignore, policy.on(Trigger.Periodic), "before ${h}h")
            now += 1
            assertEquals(Decision.SingleAttempt, policy.on(Trigger.Periodic), "at ${h}h")
        }
        assertEquals(2, policy.state.backoffStep)
    }

    @Test
    fun tripResetsBackoff() {
        connectedIdle(hadTrip = false)
        now += hour
        policy.on(Trigger.Periodic)
        connectedIdle(hadTrip = false)
        assertEquals(2, policy.state.backoffStep)
        connectedIdle(hadTrip = true)
        assertEquals(0, policy.state.backoffStep)
        now += hour
        assertEquals(Decision.SingleAttempt, policy.on(Trigger.Periodic))
        connectedIdle(hadTrip = false)
        now += hour - 1
        assertEquals(Decision.Ignore, policy.on(Trigger.Periodic))
        now += 1
        assertEquals(Decision.SingleAttempt, policy.on(Trigger.Periodic))
    }

    @Test
    fun idleWithoutConnectionKeepsBackoffFields() {
        connectedIdle(hadTrip = false)
        val before = policy.state
        policy.on(Trigger.RecorderIdle())
        assertEquals(before.periodicNotBeforeMs, policy.state.periodicNotBeforeMs)
        assertEquals(before.backoffStep, policy.state.backoffStep)
    }

    @Test
    fun inVehicleNotBlockedByQuietHour() {
        connectedIdle(hadTrip = true)
        assertEquals(Decision.Probe(minutes(15), 20_000), policy.on(Trigger.InVehicleEnter))
        policy.on(Trigger.RecorderIdle())
        assertEquals(Decision.Probe(minutes(15), 20_000), policy.on(Trigger.CarBtConnected))
    }

    @Test
    fun exitWhileConnectedEndsWatch() {
        policy.on(Trigger.AdapterConnected)
        assertEquals(Decision.EndWatch, policy.on(Trigger.InVehicleExit))
        assertEquals(Decision.EndWatch, policy.on(Trigger.CarBtDisconnected))
        assertTrue(policy.state.connected)
    }

    @Test
    fun chargingOffWifiProbes() {
        assertEquals(Decision.Probe(minutes(3), 20_000), policy.on(Trigger.ChargingStarted(onWifi = false)))
        assertTrue(policy.state.probing)
        assertTrue(policy.state.chargingHandled)
    }

    @Test
    fun chargingProbeWindowIsThreeMinutes() {
        assertEquals(180_000L, AutoStartPolicy.CHARGING_PROBE_WINDOW_MS)
        assertEquals(15 * 60_000L, AutoStartPolicy.PROBE_WINDOW_MS)
        policy.on(Trigger.ChargingStarted(onWifi = false)) // does not shorten the in-vehicle probe
        policy.on(Trigger.RecorderIdle())
        assertEquals(Decision.Probe(minutes(15), 20_000), policy.on(Trigger.InVehicleEnter))
    }

    @Test
    fun chargingOffWifiProbesInQuietHour() {
        connectedIdle(hadTrip = true)
        assertEquals(Decision.Probe(minutes(3), 20_000), policy.on(Trigger.ChargingStarted(onWifi = false)))
    }

    @Test
    fun chargingOnWifiIgnored() {
        assertEquals(Decision.Ignore, policy.on(Trigger.ChargingStarted(onWifi = true)))
        assertFalse(policy.state.probing)
        assertFalse(policy.state.chargingHandled)
    }

    @Test
    fun wifiThenCarPlugInProbes() {
        assertEquals(Decision.Ignore, policy.on(Trigger.ChargingStarted(onWifi = true)))
        now += minutes(15)
        assertEquals(Decision.Probe(minutes(3), 20_000), policy.on(Trigger.ChargingStarted(onWifi = false)))
        assertTrue(policy.state.chargingHandled)
    }

    @Test
    fun secondChargingFireWhileHandledIgnored() {
        policy.on(Trigger.ChargingStarted(onWifi = false))
        policy.on(Trigger.RecorderIdle())
        now += minutes(30)
        assertEquals(Decision.Ignore, policy.on(Trigger.ChargingStarted(onWifi = false)))
    }

    @Test
    fun notChargingRearms() {
        policy.on(Trigger.ChargingStarted(onWifi = false))
        assertEquals(Decision.Ignore, policy.on(Trigger.NotCharging))
        assertFalse(policy.state.chargingHandled)
        policy.on(Trigger.RecorderIdle())
        assertEquals(Decision.Probe(minutes(3), 20_000), policy.on(Trigger.ChargingStarted(onWifi = false)))
    }

    @Test
    fun chargingPausedIgnored() {
        policy.on(Trigger.Pause)
        assertEquals(Decision.Ignore, policy.on(Trigger.ChargingStarted(onWifi = false)))
        assertFalse(policy.state.chargingHandled)
    }

    @Test
    fun scanningIgnoresEverything() {
        policy.on(Trigger.InVehicleEnter)
        assertEquals(Decision.Ignore, policy.on(Trigger.ScanStarted))
        assertTrue(policy.state.scanning)
        assertFalse(policy.state.probing)
        now += hour
        for (t in listOf(
            Trigger.InVehicleEnter, Trigger.InVehicleExit, Trigger.CarBtConnected, Trigger.CarBtDisconnected,
            Trigger.Periodic, Trigger.ChargingStarted(onWifi = false),
        )) {
            assertEquals(Decision.Ignore, policy.on(t), "$t while scanning")
        }
        assertFalse(policy.state.probing)
        policy.on(Trigger.ScanEnded())
        assertFalse(policy.state.scanning)
        assertEquals(Decision.Probe(minutes(15), 20_000), policy.on(Trigger.InVehicleEnter))
    }

    @Test
    fun bootClearsScanning() {
        policy.on(Trigger.ScanStarted)
        policy.on(Trigger.Boot)
        assertFalse(policy.state.scanning)
    }

    @Test
    fun scanEndedClearsQuietHourAndBackoff() {
        // The scan's own stop of TripService ends a connected session without a trip: that must not cost anything.
        policy.on(Trigger.RecorderIdle(connected = true, hadTrip = false))
        policy.on(Trigger.RecorderIdle(connected = true, hadTrip = false))
        assertEquals(2, policy.state.backoffStep)
        policy.on(Trigger.ScanStarted)
        assertEquals(Decision.Ignore, policy.on(Trigger.ScanEnded()))
        assertEquals(null, policy.state.periodicNotBeforeMs)
        assertEquals(0, policy.state.backoffStep)
        assertEquals(Decision.SingleAttempt, policy.on(Trigger.Periodic))
    }

    @Test
    fun scanEndedClearsQuietHourAfterTrip() {
        policy.on(Trigger.RecorderIdle(connected = true, hadTrip = true))
        policy.on(Trigger.ScanStarted)
        policy.on(Trigger.ScanEnded())
        assertEquals(null, policy.state.periodicNotBeforeMs)
        assertEquals(Decision.SingleAttempt, policy.on(Trigger.Periodic))
    }

    @Test
    fun scanEndedWithProbeProbes() {
        policy.on(Trigger.ScanStarted)
        assertEquals(Decision.Probe(minutes(15), 20_000), policy.on(Trigger.ScanEnded(probe = true)))
        assertFalse(policy.state.scanning)
        assertTrue(policy.state.probing)
        assertEquals(now, policy.state.lastAttemptMs)
    }

    @Test
    fun scanEndedWithProbeWhilePausedDoesNotProbe() {
        policy.on(Trigger.RecorderIdle(connected = true, hadTrip = true))
        policy.on(Trigger.Pause)
        policy.on(Trigger.ScanStarted)
        assertEquals(Decision.Ignore, policy.on(Trigger.ScanEnded(probe = true)))
        assertFalse(policy.state.probing)
        assertFalse(policy.state.scanning)
        assertEquals(null, policy.state.periodicNotBeforeMs)
    }

    @Test
    fun linkLostProbesAgainWithoutQuietHour() {
        policy.on(Trigger.InVehicleEnter)
        policy.on(Trigger.AdapterConnected)
        val step = policy.state.backoffStep
        assertEquals(
            Decision.Probe(minutes(15), 20_000),
            policy.on(Trigger.RecorderIdle(connected = true, hadTrip = true, linkLost = true)),
        )
        assertTrue(policy.state.probing)
        assertFalse(policy.state.connected)
        assertEquals(step, policy.state.backoffStep)
        assertEquals(null, policy.state.periodicNotBeforeMs)
        // Once that probe has ended, a periodic attempt is not held back by a quiet hour.
        now += minutes(20)
        policy.on(Trigger.RecorderIdle(connected = false, hadTrip = false))
        assertEquals(Decision.SingleAttempt, policy.on(Trigger.Periodic))
    }

    @Test
    fun linkLostIgnoredWhilePausedOrScanning() {
        policy.on(Trigger.Pause)
        assertEquals(
            Decision.Ignore,
            policy.on(Trigger.RecorderIdle(connected = true, hadTrip = true, linkLost = true)),
        )
        assertFalse(policy.state.probing)
        policy.on(Trigger.Resume)
        policy.on(Trigger.ScanStarted)
        assertEquals(
            Decision.Ignore,
            policy.on(Trigger.RecorderIdle(connected = true, hadTrip = true, linkLost = true)),
        )
        assertFalse(policy.state.probing)
    }

    @Test
    fun idleAfterTripWithoutLinkLossKeepsQuietHour() {
        assertEquals(Decision.Ignore, policy.on(Trigger.RecorderIdle(connected = true, hadTrip = true)))
        assertEquals(now + minutes(60), policy.state.periodicNotBeforeMs)
        assertFalse(policy.state.probing)
    }
}
