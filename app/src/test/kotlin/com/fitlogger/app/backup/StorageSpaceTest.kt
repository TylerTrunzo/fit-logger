package com.fitlogger.app.backup

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class StorageSpaceTest {
    private val mb = 1024L * 1024L
    private val gb = 1024L * mb

    @Test fun smallDatabaseUsesTheFixedLimits() {
        val db = 10 * mb
        assertEquals(StorageLevel.OK, StorageSpace.level(gb, db))
        assertEquals(StorageLevel.LOW, StorageSpace.level(gb - 1, db))
        assertEquals(StorageLevel.LOW, StorageSpace.level(300 * mb, db))
        assertEquals(StorageLevel.CRITICAL, StorageSpace.level(300 * mb - 1, db))
        assertEquals(StorageLevel.CRITICAL, StorageSpace.level(0, db))
    }

    @Test fun bigDatabaseRaisesTheLimits() {
        val db = 2 * gb
        assertEquals(StorageLevel.OK, StorageSpace.level(4 * gb, db))
        assertEquals(StorageLevel.LOW, StorageSpace.level(4 * gb - 1, db))
        assertEquals(StorageLevel.LOW, StorageSpace.level(gb, db))
        assertEquals(StorageLevel.CRITICAL, StorageSpace.level(gb - 1, db))
    }

    @Test fun messageShowsMegabytesUnderOneGigabyte() {
        assertEquals(
            "Phone storage is low: 820 MB free. Fit Logger needs room to record trips and make backups. Free up space.",
            StorageSpace.message(StorageLevel.LOW, 820 * mb + 5),
        )
        assertEquals(
            "Phone storage is almost full: 120 MB free. Fit Logger needs room to record trips and make backups. Free up space.",
            StorageSpace.message(StorageLevel.CRITICAL, 120 * mb),
        )
    }

    @Test fun messageShowsGigabytesWithOneDecimalRoundedDown() {
        assertEquals("1.0 GB", StorageSpace.freeText(gb))
        assertEquals("1.9 GB", StorageSpace.freeText(2 * gb - 1))
        assertEquals("1023 MB", StorageSpace.freeText(gb - 1))
    }

    @Test fun noMessageWhenThereIsRoom() {
        assertNull(StorageSpace.message(StorageLevel.OK, 5 * gb))
    }
}
