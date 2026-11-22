package com.fitlogger.app.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.io.IOException

class CorruptionSetAsideTest {
    private val quiet: (String, Throwable?) -> Unit = { _, _ -> }

    @Test
    fun setAsideSucceeds_closesFirstThenReportsTrue() {
        val steps = mutableListOf<String>()
        val moved = SetAsideOnCorruptionFactory.handleCorruption(
            "/data/fitlogger.db", { steps += "close" }, { steps += "aside:${it.name}" }, quiet,
        )
        assertTrue(moved)
        assertEquals(listOf("close", "aside:fitlogger.db"), steps)
    }

    @Test
    fun setAsideFails_reportsFalse_soNoRestart() {
        val moved = SetAsideOnCorruptionFactory.handleCorruption(
            "/data/fitlogger.db", {}, { _: File -> throw IOException("rename refused") }, quiet,
        )
        assertFalse(moved)
    }

    @Test
    fun inMemoryOrNoPath_isNotSetAside() {
        var calls = 0
        for (p in listOf(null, ":memory:", " ")) {
            assertFalse(SetAsideOnCorruptionFactory.handleCorruption(p, {}, { calls++ }, quiet))
        }
        assertEquals(0, calls)
    }

    @Test
    fun closeThrowing_stillSetsAside() {
        assertTrue(SetAsideOnCorruptionFactory.handleCorruption("/d/fitlogger.db", { error("closed") }, {}, quiet))
    }

    @Test
    fun afterSetAside_databaseIsBlocked() {
        assertNull(FitDatabase.blockReason(swapping = false, damaged = false))
        assertNotNull(FitDatabase.blockReason(swapping = true, damaged = false))
        val reason = FitDatabase.blockReason(swapping = false, damaged = true)
        assertNotNull(reason)
        assertTrue(reason!!.contains("damaged"))
        // Damage wins over a swap state: ending a swap never re-opens a database that was set aside.
        assertTrue(FitDatabase.blockReason(swapping = true, damaged = true)!!.contains("damaged"))
    }
}
