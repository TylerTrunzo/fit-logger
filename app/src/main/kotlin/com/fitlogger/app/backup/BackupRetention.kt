package com.fitlogger.app.backup

import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset

/** One backup file in `Download/FitLogger/backups/`. [id] is its MediaStore id; [createdMs] epoch ms UTC. */
data class BackupInfo(val name: String, val createdMs: Long, val id: Long, val sizeBytes: Long = 0)

/** Which backups to keep. Pure: deleting the others is [BackupManager]'s job. */
object BackupRetention {
    const val KEEP_NEWEST = 7
    const val KEEP_MONTHS = 12

    /**
     * The backups to KEEP, newest first: the [KEEP_NEWEST] newest, plus the newest of each of the last [KEEP_MONTHS]
     * calendar months (the month of [nowMs] and the 11 before it, in [zone]).
     */
    fun keep(all: List<BackupInfo>, nowMs: Long, zone: ZoneId = ZoneOffset.UTC): List<BackupInfo> {
        val sorted = all.sortedWith(compareByDescending<BackupInfo> { it.createdMs }.thenByDescending { it.id })
        val kept = LinkedHashSet<BackupInfo>(sorted.take(KEEP_NEWEST))
        val thisMonth = YearMonth.from(Instant.ofEpochMilli(nowMs).atZone(zone))
        val months = (0 until KEEP_MONTHS).map { thisMonth.minusMonths(it.toLong()) }.toSet()
        val newestPerMonth = HashSet<YearMonth>()
        for (b in sorted) {
            val ym = YearMonth.from(Instant.ofEpochMilli(b.createdMs).atZone(zone))
            if (ym in months && newestPerMonth.add(ym)) kept.add(b)
        }
        return sorted.filter { it in kept }
    }
}

/** Backup file names: `fitlogger-backup-<yyyyMMdd-HHmmss>.zip`, the time in UTC. */
object BackupNames {
    const val PREFIX = "fitlogger-backup-"
    private val stamp = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)
    private val pattern = Regex("""^fitlogger-backup-(\d{8}-\d{6}).*\.zip$""")

    fun name(createdMs: Long): String = PREFIX + stamp.format(Instant.ofEpochMilli(createdMs)) + ".zip"

    /** The creation time in a backup's name (also after MediaStore appended " (1)"), or null when it is not one. */
    fun createdMs(name: String): Long? {
        val m = pattern.find(name) ?: return null
        return runCatching { java.time.LocalDateTime.parse(m.groupValues[1], java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) }
            .getOrNull()?.toInstant(ZoneOffset.UTC)?.toEpochMilli()
    }
}
