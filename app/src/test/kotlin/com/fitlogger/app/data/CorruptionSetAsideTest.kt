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
    fun setAsideSucceeds_closesFirstThenReportsMoved() {
        val steps = mutableListOf<String>()
        val result = SetAsideOnCorruptionFactory.handleCorruption(
            "/data/fitlogger.db", { steps += "close" }, {}, { steps += "aside:${it.name}" }, quiet,
        )
        assertEquals(SetAsideResult.MOVED, result)
        assertEquals(listOf("close", "aside:fitlogger.db"), steps)
    }

    @Test
    fun messageSavedBeforeMove() {
        // Killed between the two steps, the next start must already see the "damaged" message (otherwise the missing
        // file looks like an interrupted restore and an old pre-restore copy could come back).
        val steps = mutableListOf<String>()
        SetAsideOnCorruptionFactory.handleCorruption(
            "/data/fitlogger.db", { steps += "close" }, { steps += "message:$it" }, { steps += "move" }, quiet,
        )
        assertEquals(listOf("close", "message:${FitDatabase.DAMAGED_MESSAGE}", "move"), steps)
    }

    @Test
    fun moveFailureStillReportsAndRestarts() {
        val steps = mutableListOf<String>()
        val results = mutableListOf<SetAsideResult>()
        SetAsideOnCorruptionFactory.onCorruption(
            path = "/data/fitlogger.db",
            block = { steps += "block" },
            close = { steps += "close" },
            saveMessage = { steps += "message:$it" },
            setAside = { _: File -> throw IOException("rename refused") },
            afterSetAside = { steps += "after"; results += it },
            log = quiet,
        )
        assertEquals(listOf(SetAsideResult.NOT_MOVED), results)
        // Blocked before anything else; the file is left in place and the owner is told so before the restart.
        assertEquals(
            listOf(
                "block", "close", "message:${FitDatabase.DAMAGED_MESSAGE}",
                "message:${FitDatabase.DAMAGED_NOT_MOVED_MESSAGE}", "after",
            ),
            steps,
        )
        assertEquals(
            "The database was damaged and could not be moved aside. It was left in place (not deleted). " +
                "Restore from a backup in Settings → Backups.",
            FitDatabase.DAMAGED_NOT_MOVED_MESSAGE,
        )
    }

    @Test
    fun moveSucceeds_callbackGetsMoved() {
        val results = mutableListOf<SetAsideResult>()
        SetAsideOnCorruptionFactory.onCorruption(
            "/data/fitlogger.db", {}, {}, {}, {}, { results += it }, quiet,
        )
        assertEquals(listOf(SetAsideResult.MOVED), results)
    }

    @Test
    fun inMemoryDoesNothing() {
        for (p in listOf(null, ":memory:", " ")) {
            var moves = 0
            val messages = mutableListOf<String>()
            val results = mutableListOf<SetAsideResult>()
            assertEquals(SetAsideResult.IN_MEMORY, SetAsideOnCorruptionFactory.handleCorruption(p, {}, { messages += it }, { moves++ }, quiet))
            SetAsideOnCorruptionFactory.onCorruption(p, {}, {}, { messages += it }, { moves++ }, { results += it }, quiet)
            assertEquals(0, moves)
            assertEquals(emptyList<String>(), messages)
            assertEquals(emptyList<SetAsideResult>(), results)
        }
    }

    @Test
    fun closeThrowing_stillSetsAside() {
        assertEquals(
            SetAsideResult.MOVED,
            SetAsideOnCorruptionFactory.handleCorruption("/d/fitlogger.db", { error("closed") }, {}, {}, quiet),
        )
    }

    @Test
    fun messageSaveThrowing_stillSetsAside() {
        var moved = false
        val result = SetAsideOnCorruptionFactory.handleCorruption("/d/fitlogger.db", {}, { error("prefs") }, { moved = true }, quiet)
        assertEquals(SetAsideResult.MOVED, result)
        assertTrue(moved)
    }

    @Test
    fun startupWithoutInPlaceFlag_opensNormallyAndDoesNotTouchTheFile() {
        var retries = 0
        assertEquals(FitDatabase.DamagedStartup.Normal, FitDatabase.startupDecision(flagSet = false) { retries++; true })
        assertEquals(0, retries)
    }

    @Test
    fun startupRetryMoves_continuesOnAFreshDatabase() {
        assertEquals(FitDatabase.DamagedStartup.MovedNow, FitDatabase.startupDecision(flagSet = true) { true })
    }

    @Test
    fun startupRetryFails_databaseUnusableButNoRestart() {
        assertEquals(FitDatabase.DamagedStartup.StillInPlace, FitDatabase.startupDecision(flagSet = true) { false })
        // The process stays up: the reason tells the owner what to do and does not announce a restart.
        val reason = FitDatabase.blockReason(swapping = false, damaged = true, inPlace = true)!!
        assertTrue(reason.contains("could not be moved aside"))
        assertTrue(reason.contains("Backups"))
        assertFalse(reason.contains("restart"))
        // A restore swap in this state still reports the damage, not the swap.
        assertEquals(reason, FitDatabase.blockReason(swapping = true, damaged = true, inPlace = true))
    }

    @Test
    fun startupRetry_isTheCallbackSequenceWithoutRestart() {
        // The retry runs handleCorruption directly (no afterSetAside, so nothing can restart): message before move,
        // and the not-moved text again when it still fails.
        val steps = mutableListOf<String>()
        val decision = FitDatabase.startupDecision(flagSet = true) {
            SetAsideOnCorruptionFactory.handleCorruption(
                "/data/fitlogger.db", {}, { steps += "message:$it" }, { steps += "move"; throw IOException("EROFS") }, quiet,
            ) == SetAsideResult.MOVED
        }
        assertEquals(FitDatabase.DamagedStartup.StillInPlace, decision)
        assertEquals(
            listOf("message:${FitDatabase.DAMAGED_MESSAGE}", "move", "message:${FitDatabase.DAMAGED_NOT_MOVED_MESSAGE}"),
            steps,
        )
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
