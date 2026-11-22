package com.fitlogger.app.backup

import com.fitlogger.app.backup.SafetyCopies.AfterOpen
import com.fitlogger.app.backup.SafetyCopies.BeforeOpen
import com.fitlogger.app.backup.SafetyCopies.Rotation
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class SafetyCopiesTest {
    @TempDir lateinit var tmp: File

    private val synced = ArrayList<String>()
    private val copies by lazy {
        SafetyCopies(File(tmp, "databases/fitlogger.db").also { it.parentFile.mkdirs() }, File(tmp, "files/restore-swap-in-progress")) {
            synced += it.name
        }
    }
    private fun db(name: String) = File(copies.dbFile.parentFile, name)
    private fun write(name: String, text: String) = db(name).writeText(text)
    private fun read(name: String) = db(name).takeIf { it.exists() }?.readText()

    @Test
    fun startupDecisionFromWhichFilesExist() {
        // Power loss after the live file was renamed but before the marker reached the disk: put the copy back.
        assertEquals(BeforeOpen.PutSafetyBack, SafetyCopies.beforeOpen(marker = false, live = false, safety = true))
        assertEquals(BeforeOpen.Normal, SafetyCopies.beforeOpen(marker = false, live = false, safety = false))
        assertEquals(BeforeOpen.Normal, SafetyCopies.beforeOpen(marker = false, live = true, safety = true))
        assertEquals(BeforeOpen.VerifyOpen, SafetyCopies.beforeOpen(marker = true, live = true, safety = true))
        assertEquals(BeforeOpen.VerifyOpen, SafetyCopies.beforeOpen(marker = true, live = true, safety = false))
        assertEquals(BeforeOpen.PutSafetyBack, SafetyCopies.beforeOpen(marker = true, live = false, safety = true))
        assertEquals(BeforeOpen.ClearMarker, SafetyCopies.beforeOpen(marker = true, live = false, safety = false))
        // The live file was set aside as damaged (message pending): start on a fresh database, keep the old copy.
        assertEquals(BeforeOpen.Normal, SafetyCopies.beforeOpen(marker = false, live = false, safety = true, damaged = true))
        // A restore in flight still recovers as before, damaged or not.
        assertEquals(BeforeOpen.PutSafetyBack, SafetyCopies.beforeOpen(marker = true, live = false, safety = true, damaged = true))
        assertEquals(BeforeOpen.VerifyOpen, SafetyCopies.beforeOpen(marker = true, live = true, safety = true, damaged = true))

        assertEquals(AfterOpen.Confirmed, SafetyCopies.afterOpen(opened = true, safety = true))
        assertEquals(AfterOpen.SetAsideAndPutSafetyBack, SafetyCopies.afterOpen(opened = false, safety = true))
        assertEquals(AfterOpen.SetAside, SafetyCopies.afterOpen(opened = false, safety = false))

        assertEquals(Rotation.NoLive, SafetyCopies.rotation(liveExists = false, liveOpens = false))
        assertEquals(Rotation.Rotate, SafetyCopies.rotation(liveExists = true, liveOpens = true))
        assertEquals(Rotation.KeepUnopenable, SafetyCopies.rotation(liveExists = true, liveOpens = false))
    }

    @Test
    fun rotationKeepsTwoAndOnlyDropsTheOldestWhenLiveOpens() {
        write("fitlogger.db", "live"); write("fitlogger.db-wal", "livewal"); write("fitlogger.db-shm", "shm")
        write("fitlogger.db.before-restore", "prev")
        write("fitlogger.db.before-restore.1", "oldest")
        val moved = ArrayList<Pair<File, File>>()
        copies.moveLiveAside(Rotation.Rotate, 1L, moved)
        assertEquals(null, read("fitlogger.db"))
        assertEquals(null, read("fitlogger.db-shm"))
        assertEquals("live", read("fitlogger.db.before-restore"))
        assertEquals("livewal", read("fitlogger.db.before-restore-wal"))
        assertEquals("prev", read("fitlogger.db.before-restore.1"))
        // Rollback by reversing the recorded moves restores the previous layout (minus the dropped oldest).
        moved.asReversed().forEach { (from, to) -> assertTrue(to.renameTo(from)) }
        assertEquals("live", read("fitlogger.db"))
        assertEquals("livewal", read("fitlogger.db-wal"))
        assertEquals("prev", read("fitlogger.db.before-restore"))
    }

    @Test
    fun unopenableLiveNeverCostsASafetyCopy() {
        write("fitlogger.db", "broken")
        write("fitlogger.db.before-restore", "prev")
        write("fitlogger.db.before-restore.1", "oldest")
        copies.moveLiveAside(Rotation.KeepUnopenable, 42L, ArrayList())
        assertEquals("broken", read("fitlogger.db.unopenable-42"))
        assertEquals("prev", read("fitlogger.db.before-restore"))
        assertEquals("oldest", read("fitlogger.db.before-restore.1"))
    }

    @Test
    fun corruptSetAsideAfterAnOldRestoreDoesNotBringTheOldCopyBack() {
        // A restore months ago left .before-restore; now the live file is set aside as damaged and the app restarts.
        write("fitlogger.db", "live-but-damaged")
        write("fitlogger.db.before-restore", "months-old")
        copies.setAsideCorrupt(7L)
        assertEquals("live-but-damaged", read("fitlogger.db.corrupt-7"))
        assertEquals(BeforeOpen.Normal, copies.beforeOpen(damaged = true))
        assertEquals("months-old", read("fitlogger.db.before-restore"))
        assertFalse(db("fitlogger.db").exists())
    }

    @Test
    fun interruptedSwapPutsSafetyCopyBack() {
        // Died after live -> .before-restore, before the staged file moved in; the old -wal had not moved yet.
        copies.writeMarker()
        write("fitlogger.db.before-restore", "prev")
        write("fitlogger.db-wal", "prevwal")
        assertEquals(BeforeOpen.PutSafetyBack, copies.beforeOpen())
        copies.recover(setAside = false, putBack = true)
        assertEquals("prev", read("fitlogger.db"))
        assertEquals("prevwal", read("fitlogger.db-wal"))
        assertFalse(db("fitlogger.db.before-restore").exists())
    }

    @Test
    fun restoredFileThatWontOpenIsSetAsideAndSafetyCopyReturns() {
        copies.writeMarker()
        write("fitlogger.db", "restored-but-bad")
        write("fitlogger.db.before-restore", "prev")
        write("fitlogger.db.before-restore-wal", "prevwal")
        assertEquals(BeforeOpen.VerifyOpen, copies.beforeOpen())
        val after = SafetyCopies.afterOpen(opened = false, safety = copies.safety.exists())
        assertEquals(AfterOpen.SetAsideAndPutSafetyBack, after)
        copies.recover(setAside = true, putBack = true)
        assertEquals("prev", read("fitlogger.db"))
        assertEquals("prevwal", read("fitlogger.db-wal"))
        assertEquals("restored-but-bad", read("fitlogger.db.failed-restore"))
    }

    @Test
    fun deleteAllRemovesCopiesButNotLiveDatabase() {
        copies.writeMarker()
        listOf(
            "fitlogger.db", "fitlogger.db-wal", "fitlogger.db-shm",
            "fitlogger.db.before-restore", "fitlogger.db.before-restore-wal", "fitlogger.db.before-restore.1",
            "fitlogger.db.unopenable-5", "fitlogger.db.failed-restore",
            "fitlogger.db.corrupt-7", "fitlogger.db.corrupt-7-wal",
        ).forEach { write(it, it) }
        assertEquals(7, copies.deleteAll())
        assertEquals(setOf("fitlogger.db", "fitlogger.db-wal", "fitlogger.db-shm"), copies.dbFile.parentFile.list()!!.toSet())
        assertFalse(copies.marker.exists())
    }

    @Test
    fun markerOnlyFileWithoutMarkerStillPutsSafetyCopyBack() {
        // Live already renamed to .before-restore, marker write lost with the power.
        write("fitlogger.db.before-restore", "prev")
        assertEquals(BeforeOpen.PutSafetyBack, copies.beforeOpen())
        copies.recover(setAside = false, putBack = true)
        assertEquals("prev", read("fitlogger.db"))
    }

    @Test
    fun directoriesAreSyncedAfterMarkerAndRenames() {
        write("fitlogger.db", "live")
        copies.writeMarker()
        assertEquals(setOf("files", "databases"), synced.toSet(), "marker dir and database dir after the marker write")
        synced.clear()
        copies.moveLiveAside(Rotation.Rotate, 1L, ArrayList())
        assertTrue("databases" in synced, "database dir after the renames")
        synced.clear()
        copies.recover(setAside = false, putBack = true)
        assertTrue("databases" in synced)
    }

    @Test
    fun corruptDatabaseIsSetAsideNotDeleted() {
        write("fitlogger.db", "damaged"); write("fitlogger.db-wal", "wal"); write("fitlogger.db-shm", "shm")
        write("fitlogger.db-journal", "journal")
        val target = copies.setAsideCorrupt(123L)
        assertEquals("fitlogger.db.corrupt-123", target.name)
        assertEquals("damaged", read("fitlogger.db.corrupt-123"))
        assertEquals("wal", read("fitlogger.db.corrupt-123-wal"))
        assertEquals("journal", read("fitlogger.db.corrupt-123-journal"))
        assertEquals(null, read("fitlogger.db"))
        assertEquals(null, read("fitlogger.db-shm"))
        assertEquals(null, read("fitlogger.db.corrupt-123-shm"))
        assertTrue("databases" in synced)
    }
}
