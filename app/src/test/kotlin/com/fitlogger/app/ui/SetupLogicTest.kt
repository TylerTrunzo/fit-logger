package com.fitlogger.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SetupLogicTest {
    private val all = SetupState(true, true, true, true, true, true, true, true)

    @Test fun `nothing granted starts at Bluetooth and lists every step`() {
        assertEquals(SetupStep.BLUETOOTH, firstStepToShow(SetupState()))
        assertEquals(SetupStep.entries, SetupState().remaining())
    }

    @Test fun `all done leaves nothing to show or summarise`() {
        assertNull(firstStepToShow(all))
        assertTrue(skippedSummary(all).isEmpty())
    }

    @Test fun `skipped steps carry what will not work`() {
        val s = all.copy(backgroundLocation = false, battery = false)
        assertEquals(listOf(SetupStep.BACKGROUND_LOCATION, SetupStep.BATTERY), skippedSummary(s).map { it.first })
        assertTrue(skippedSummary(s).all { it.second.isNotBlank() })
    }

    @Test fun `all-the-time location waits for while-using and lists wait for Bluetooth`() {
        assertFalse(SetupState().available(SetupStep.BACKGROUND_LOCATION))
        assertTrue(SetupState(location = true).available(SetupStep.BACKGROUND_LOCATION))
        assertFalse(SetupState().available(SetupStep.ADAPTER))
        assertTrue(SetupState(bluetooth = true).available(SetupStep.CAR_BLUETOOTH))
    }

    @Test fun `only the car device is optional`() {
        assertEquals(listOf(SetupStep.CAR_BLUETOOTH), SetupStep.entries.filter { it.optional })
    }
}
