package com.fitlogger.app.backup

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class BackupSpaceTest {
    @TempDir lateinit var tmp: File

    private val mb = 1024L * 1024L

    @Test fun refusesWhenFreeSpaceIsUnderTwiceTheDatabase() {
        assertEquals("Not enough free space for a backup (needs 200 MB)", BackupSpace.refusal(dbBytes = 100 * mb, freeBytes = 199 * mb))
        assertNull(BackupSpace.refusal(dbBytes = 100 * mb, freeBytes = 200 * mb))
        // Rounded up so the owner frees enough.
        assertEquals("Not enough free space for a backup (needs 3 MB)", BackupSpace.refusal(dbBytes = mb + 1, freeBytes = mb))
    }

    @Test fun databaseSizeCountsTheWal() {
        val db = File(tmp, "fitlogger.db").apply { writeBytes(ByteArray(1000)) }
        File(tmp, "fitlogger.db-wal").writeBytes(ByteArray(500))
        File(tmp, "fitlogger.db-shm").writeBytes(ByteArray(32_768))
        assertEquals(1500L, BackupSpace.dbBytes(db))
        assertEquals(0L, BackupSpace.dbBytes(File(tmp, "missing.db")))
    }
}
