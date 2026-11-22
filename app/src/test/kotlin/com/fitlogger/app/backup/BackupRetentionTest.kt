package com.fitlogger.app.backup

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Instant

class BackupRetentionTest {
    private fun at(iso: String) = Instant.parse(iso).toEpochMilli()
    private fun info(iso: String, id: Long) = BackupInfo("fitlogger-backup-$id.zip", at(iso), id)

    @Test
    fun pruneKeeps7PlusMonthly() {
        val now = at("2026-11-22T12:00:00Z")
        // 10 daily backups in November (Nov 13..22).
        val daily = (13..22).map { d -> info("2026-11-%02dT03:00:00Z".format(d), d.toLong()) }
        // Two per month from Dec 2025 to Oct 2026, and older ones from 2025-01 that are past the 12-month window.
        val monthly = (0 until 11).flatMap { i ->
            val ym = java.time.YearMonth.of(2025, 12).plusMonths(i.toLong())
            listOf(
                info("${ym}-05T03:00:00Z", 1000L + i * 2),
                info("${ym}-20T03:00:00Z", 1001L + i * 2),
            )
        }
        val old = listOf(info("2025-01-10T03:00:00Z", 9001), info("2025-11-30T03:00:00Z", 9002))
        val all = (daily + monthly + old).shuffled(java.util.Random(7))

        val kept = BackupRetention.keep(all, now).map { it.id }.toSet()

        // The 7 newest: Nov 16..22.
        val newest7 = (16..22).map { it.toLong() }.toSet()
        // The newest of each of the 12 months Dec 2025..Nov 2026: Nov 22 (already in the 7) and each month's 20th.
        val monthlyNewest = (0 until 11).map { i -> 1001L + i * 2 }.toSet()
        assertEquals(newest7 + monthlyNewest, kept)
        // Nov 2025 is the 13th month back: its backup goes, as does the older one.
        assert(9002L !in kept && 9001L !in kept)

        // Fewer than 7: everything is kept; nothing in, nothing out.
        val few = daily.take(3)
        assertEquals(few.toSet(), BackupRetention.keep(few, now).toSet())
        assertEquals(emptyList<BackupInfo>(), BackupRetention.keep(emptyList(), now))
    }
}

class BackupNamesTest {
    @Test
    fun nameRoundTripsInUtc() {
        val t = Instant.parse("2026-11-22T10:15:30Z").toEpochMilli()
        assertEquals("fitlogger-backup-20261122-101530.zip", BackupNames.name(t))
        assertEquals(t, BackupNames.createdMs("fitlogger-backup-20261122-101530.zip"))
        assertEquals(t, BackupNames.createdMs("fitlogger-backup-20261122-101530 (1).zip"))
        assertEquals(null, BackupNames.createdMs("fit-logger-20261122.zip"))
        assertEquals(null, BackupNames.createdMs("fitlogger-backup-20261399-101530.zip"))
    }

    @Test
    fun backupDueOnlyAfterANewTripEnded() {
        assertEquals(false, backupDue(lastTripEndMs = null, lastBackupMs = null))
        assertEquals(true, backupDue(lastTripEndMs = 100, lastBackupMs = null))
        assertEquals(false, backupDue(lastTripEndMs = 100, lastBackupMs = 100))
        assertEquals(true, backupDue(lastTripEndMs = 101, lastBackupMs = 100))
    }
}
