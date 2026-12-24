package com.fitlogger.app.auto

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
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

    /** Runs [t] through the policy and returns the line the Events sheet gets for it (null: nothing is written). */
    private fun logged(t: Trigger): String? = policy.on(t).let { autoStartLogDetail(t, it, policy.state) }

    @Test
    fun startTriggersAreLoggedWithWhatTheyLedTo() {
        assertEquals("in vehicle: search 900 s", logged(Trigger.InVehicleEnter))
        assertEquals("car Bluetooth: search 900 s", logged(Trigger.CarBtConnected))
        assertEquals("plugged in: search 180 s", logged(Trigger.ChargingStarted(onWifi = false)))
    }

    @Test
    fun ignoredStartTriggersSayWhy() {
        assertEquals("plugged in: ignored (on Wi-Fi)", logged(Trigger.ChargingStarted(onWifi = true)))
        policy.on(Trigger.ChargingStarted(onWifi = false))
        assertEquals("plugged in: ignored (this plug-in already counted)", logged(Trigger.ChargingStarted(onWifi = false)))
        policy.on(Trigger.ScanStarted)
        assertEquals("in vehicle: ignored (scan running)", logged(Trigger.InVehicleEnter))
        policy.on(Trigger.ScanEnded())
        policy.on(Trigger.Pause)
        assertEquals("car Bluetooth: ignored (paused)", logged(Trigger.CarBtConnected))
        // A pause wins over the other reasons, as it does in the policy.
        assertEquals("plugged in: ignored (paused)", logged(Trigger.ChargingStarted(onWifi = true)))
    }

    @Test
    fun leavingIsLoggedOnlyWhenItEndsSomething() {
        assertNull(logged(Trigger.InVehicleExit))
        policy.on(Trigger.InVehicleEnter)
        assertEquals("left the vehicle: search stopped", logged(Trigger.InVehicleExit))
        policy.on(Trigger.AdapterConnected)
        // A start trigger while the adapter is connected starts nothing: the line says so.
        assertEquals("in vehicle: already connected", logged(Trigger.InVehicleEnter))
        assertEquals("left the vehicle: asked to end the watch", logged(Trigger.InVehicleExit))
        assertEquals("car Bluetooth off: asked to end the watch", logged(Trigger.CarBtDisconnected))
    }

    @Test
    fun timedChecksAndInternalTriggersAreNotLogged() {
        // The timed check runs every 15 min: only a search that finds the adapter is written (adapter_found).
        assertNull(logged(Trigger.Periodic))
        assertNull(logged(Trigger.AdapterConnected))
        assertNull(logged(Trigger.RecorderIdle(connected = true, hadTrip = true)))
        assertNull(logged(Trigger.NotCharging))
        assertNull(logged(Trigger.Boot))
    }

    @Test
    fun aRepeatedIgnoredLineIsWrittenOncePerHour() {
        val wifi = "plugged in: ignored (on Wi-Fi)"
        assertTrue(shouldLogAutoStart(wifi, null, null, now))
        // At home the charging job looks again every 15 min: the same refusal is not written each time.
        assertFalse(shouldLogAutoStart(wifi, wifi, now - minutes(15), now))
        assertTrue(shouldLogAutoStart(wifi, wifi, now - minutes(60), now))
        assertTrue(shouldLogAutoStart(wifi, "plugged in: ignored (paused)", now - minutes(1), now))
        // A search is always written: two plug-ins a few minutes apart are two starts.
        assertTrue(shouldLogAutoStart("plugged in: search 180 s", "plugged in: search 180 s", now - minutes(5), now))
    }
}
