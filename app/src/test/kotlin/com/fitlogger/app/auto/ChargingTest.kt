package com.fitlogger.app.auto

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ChargingTest {
    @Test
    fun rearmPlan() {
        assertEquals(ChargingJob.After(15 * 60_000L), nextChargingJob(onWifi = true))
        assertEquals(ChargingJob.WaitForUnplug, nextChargingJob(onWifi = false))
        assertEquals(ChargingJob.After(0), rearmOnNotCharging())
    }
}
