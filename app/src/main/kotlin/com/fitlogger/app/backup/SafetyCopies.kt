package com.fitlogger.app.backup

import java.io.File
import java.io.IOException

/**
 * The restore's safety copies and the swap marker, as plain files (no Android: tested on the JVM).
 *
 * - `<db>.before-restore*`: the database that was live before the latest restore (with its -wal/-journal).
 * - `<db>.before-restore.1*`: the one before that (two are kept; the older is dropped only when the live database
 *   opened fine at the start of a new restore).
 * - `<db>.unopenable-<ms>*`: a live database that could not be opened when a restore replaced it (never deleted by a
 *   restore).
 * - `<db>.failed-restore*`: a restored database that could not be opened after the restart (set aside by recovery).
 * - `<db>.corrupt-<ms>*`: a database SQLite reported as corrupt, set aside instead of deleted.
 * - [marker]: written before the first file of a swap is touched, deleted only when the database at [dbFile] has
 *   opened successfully after the restart (or the swap was rolled back).
 *
 * Every path starts with `<db>.` so [deleteAll] can find them without touching `<db>`, `<db>-wal` or `<db>-shm`.
 *
 * [syncDir] makes a directory's entries durable (fsync of the directory); it is called after the marker is written
 * and after renames so a power loss cannot reorder them. On Android see `safetyCopies(context)`; errors are ignored.
 */
class SafetyCopies(val dbFile: File, val marker: File, private val syncDir: (File) -> Unit = {}) {
    private val dir: File get() = dbFile.absoluteFile.parentFile
    val safety = sibling(".before-restore")
    val older = sibling(".before-restore.1")
    val failed = sibling(".failed-restore")

    private fun sibling(suffix: String) = File(dir, dbFile.name + suffix)

    /** What to do at startup before Room opens [dbFile]. */
    enum class BeforeOpen {
        /** No swap was in progress. */
        Normal,
        /** A swap died after the live database was moved aside and before the restored one was moved in. */
        PutSafetyBack,
        /** A swap marker with nothing to recover (there was no live database to move); just drop it. */
        ClearMarker,
        /** A swap finished (or died before moving anything): open the database once to confirm it before trusting it. */
        VerifyOpen,
    }

    /** What to do after the [BeforeOpen.VerifyOpen] open attempt. */
    enum class AfterOpen {
        /** It opened: the swap is confirmed; drop the marker. */
        Confirmed,
        /** It did not open: set it aside as `.failed-restore` and put the safety copy back. */
        SetAsideAndPutSafetyBack,
        /** It did not open and there is no safety copy: set it aside so the app can at least start. */
        SetAside,
    }

    /** How a new restore treats the current live database. */
    enum class Rotation {
        /** No live database: nothing to keep; existing safety copies stay as they are. */
        NoLive,
        /** The live database opened: it becomes `.before-restore`, the previous one `.before-restore.1`. */
        Rotate,
        /** The live database exists but would not open: kept as `.unopenable-<ms>`; safety copies untouched. */
        KeepUnopenable,
    }

    companion object {
        /**
         * Pure startup decision from which files exist. [damaged] is true while the "database damaged" message is
         * pending: the live file was set aside as `.corrupt-<ms>` on purpose, so a missing live file is not a lost
         * restore and an old `.before-restore` copy must not come back.
         */
        fun beforeOpen(marker: Boolean, live: Boolean, safety: Boolean, damaged: Boolean = false): BeforeOpen = when {
            // No live database but a safety copy: the live file was moved aside and the marker never reached the disk
            // (power loss). Treat it as an interrupted swap, unless the file was set aside as damaged.
            !marker && !live && safety -> if (damaged) BeforeOpen.Normal else BeforeOpen.PutSafetyBack
            !marker -> BeforeOpen.Normal
            live -> BeforeOpen.VerifyOpen
            safety -> BeforeOpen.PutSafetyBack
            else -> BeforeOpen.ClearMarker
        }

        /** Pure decision after the verifying open. */
        fun afterOpen(opened: Boolean, safety: Boolean): AfterOpen = when {
            opened -> AfterOpen.Confirmed
            safety -> AfterOpen.SetAsideAndPutSafetyBack
            else -> AfterOpen.SetAside
        }

        /** Pure: how a restore treats the live database. */
        fun rotation(liveExists: Boolean, liveOpens: Boolean): Rotation = when {
            !liveExists -> Rotation.NoLive
            liveOpens -> Rotation.Rotate
            else -> Rotation.KeepUnopenable
        }

        /** Side files that travel with a database (-shm is rebuilt by SQLite and is deleted instead). */
        val MOVED_SUFFIXES = listOf("", "-wal", "-journal")
    }

    fun beforeOpen(damaged: Boolean = false): BeforeOpen = beforeOpen(marker.exists(), dbFile.exists(), safety.exists(), damaged)

    fun writeMarker() {
        marker.parentFile?.mkdirs()
        java.io.FileOutputStream(marker).use { it.write("swap".toByteArray()); it.fd.sync() }
        syncDirs()
    }

    /** Makes the marker's and the database's directory entries durable (renames, the marker's creation). */
    fun syncDirs() {
        listOfNotNull(marker.absoluteFile.parentFile, dir).distinct().forEach { runCatching { syncDir(it) } }
    }

    fun clearMarker() {
        marker.delete()
    }

    /** Moves `base` and its side files to `target`, recording each move in [moved] (from, to). */
    fun moveSet(base: File, target: File, moved: MutableList<Pair<File, File>>? = null) {
        File(base.path + "-shm").delete()
        for (s in MOVED_SUFFIXES) {
            val from = File(base.path + s)
            if (!from.exists()) continue
            val to = File(target.path + s)
            if (to.exists() && !to.delete()) throw IOException("could not replace ${to.name}")
            if (!from.renameTo(to)) throw IOException("could not move ${from.name} to ${to.name}")
            moved?.add(from to to)
        }
    }

    private fun deleteSet(base: File) {
        for (s in MOVED_SUFFIXES + "-shm") {
            val f = File(base.path + s)
            if (f.exists() && !f.delete()) throw IOException("could not remove ${f.name}")
        }
    }

    /**
     * Makes room for a restore according to [rotation], recording renames in [moved] so they can be undone.
     * Only [Rotation.Rotate] deletes anything: the older copy, and only because the live database just opened.
     */
    fun moveLiveAside(rotation: Rotation, nowMs: Long, moved: MutableList<Pair<File, File>>) {
        when (rotation) {
            Rotation.NoLive -> Unit
            Rotation.Rotate -> {
                deleteSet(older)
                if (safety.exists()) moveSet(safety, older, moved)
                moveSet(dbFile, safety, moved)
            }
            Rotation.KeepUnopenable -> moveSet(dbFile, sibling(".unopenable-$nowMs"), moved)
        }
        File(dbFile.path + "-shm").delete()
        syncDirs()
    }

    /** SQLite reported [dbFile] corrupt: moves it (with -wal/-journal; -shm deleted) to `.corrupt-<ms>`. Never deletes it. */
    fun setAsideCorrupt(nowMs: Long): File {
        val target = sibling(".corrupt-$nowMs")
        moveSet(dbFile, target)
        syncDirs()
        return target
    }

    /** Startup recovery: optionally sets the live database aside as `.failed-restore`, then puts the safety copy back. */
    fun recover(setAside: Boolean, putBack: Boolean) {
        if (setAside) {
            deleteSet(failed)
            moveSet(dbFile, failed)
        }
        if (putBack && safety.exists()) {
            // Anything still at the live path besides the database (e.g. the old -wal not yet moved) belongs to it.
            File(dbFile.path + "-shm").delete()
            for (s in MOVED_SUFFIXES) {
                val from = File(safety.path + s)
                if (from.exists() && !from.renameTo(File(dbFile.path + s))) throw IOException("could not move ${from.name} back")
            }
        }
        syncDirs()
    }

    /** Deletes every safety copy, set-aside database and the marker (Delete all data). Leaves the live database alone. */
    fun deleteAll(): Int {
        val prefix = dbFile.name + "."
        var n = 0
        dir.listFiles { f -> f.isFile && f.name.startsWith(prefix) }.orEmpty().forEach { if (it.delete()) n++ }
        marker.delete()
        return n
    }
}
