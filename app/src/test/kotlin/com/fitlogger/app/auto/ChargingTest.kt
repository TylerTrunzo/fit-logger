package com.fitlogger.app.auto

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ChargingTest {
    @Test
    fun rearmPlan() {
        assertEquals(ChargingJob.After(15 * 60_000L), nextChargingJob(onWifi = true))
        assertEquals(ChargingJob.WaitForUnplug, nextChargingJob(onWifi = false))
        assertEquals(ChargingJob.After(0), rearmOnNotCharging())
    }

    @Test
    fun switchOffSendsNoChargingTrigger() {
        assertEquals(Trigger.ChargingStarted(onWifi = false), chargingTrigger(onWifi = false, enabled = true))
        assertEquals(Trigger.ChargingStarted(onWifi = true), chargingTrigger(onWifi = true, enabled = true))
        assertNull(chargingTrigger(onWifi = false, enabled = false))
    }

    @Test
    fun openingTheAppArmsChargingOnlyWhileNotCharging() {
        assertEquals(ChargingJob.After(0), chargingJobOnRegister(charging = false))
        assertEquals(ChargingJob.WaitForUnplug, chargingJobOnRegister(charging = true))
    }
}
