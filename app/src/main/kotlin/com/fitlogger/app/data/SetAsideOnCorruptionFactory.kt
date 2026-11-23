package com.fitlogger.app.data

import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** What became of a database SQLite reported as corrupt. */
enum class SetAsideResult {
    /** The file was moved aside (kept as `corrupt-*`). */
    MOVED,
    /** The move failed: the file was left in place, never deleted. */
    NOT_MOVED,
    /** An in-memory database: there is no file, nothing was done. */
    IN_MEMORY,
}

/**
 * Wraps [delegate] so that SQLite's corruption report never deletes the database (Android's default handler deletes
 * the file and every trip in it). Instead the helper is blocked, the connection closed, the "damaged" message saved
 * with [saveMessage] and only then [setAside] moves the file away (see `SafetyCopies.setAsideCorrupt`); every other
 * callback goes to Room's own callback unchanged. For a file (moved or not) [afterSetAside] runs (FitDatabase marks
 * itself damaged and restarts the process there: Room would otherwise reopen a file under writers whose cached channel
 * ids and open trip id belong to the old one).
 */
class SetAsideOnCorruptionFactory(
    private val delegate: SupportSQLiteOpenHelper.Factory = FrameworkSQLiteOpenHelperFactory(),
    private val saveMessage: (String) -> Unit = {},
    private val afterSetAside: (SetAsideResult) -> Unit = {},
    private val setAside: (File) -> Unit,
) : SupportSQLiteOpenHelper.Factory {
    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        val room = configuration.callback
        // Filled in below; the callback only runs once the helper exists.
        lateinit var guarded: GuardedOpenHelper
        val callback = object : SupportSQLiteOpenHelper.Callback(room.version) {
            override fun onConfigure(db: SupportSQLiteDatabase) = room.onConfigure(db)
            override fun onCreate(db: SupportSQLiteDatabase) = room.onCreate(db)
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                room.onUpgrade(db, oldVersion, newVersion)
            override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                room.onDowngrade(db, oldVersion, newVersion)
            override fun onOpen(db: SupportSQLiteDatabase) = room.onOpen(db)

            override fun onCorruption(db: SupportSQLiteDatabase) =
                onCorruption(db.path, guarded::block, { db.close() }, saveMessage, setAside, afterSetAside)
        }
        guarded = GuardedOpenHelper(delegate.create(
            SupportSQLiteOpenHelper.Configuration.builder(configuration.context)
                .name(configuration.name)
                .callback(callback)
                .noBackupDirectory(configuration.useNoBackupDirectory)
                .allowDataLossOnRecovery(configuration.allowDataLossOnRecovery)
                .build(),
        ))
        return guarded
    }

    internal companion object {
        private const val TAG = "FitDatabase"
        private val logE: (String, Throwable?) -> Unit = { m, e -> Log.e(TAG, m, e) }

        /**
         * SQLite's corruption report: [block] first (other threads - flush ticker, GPS thread, a backup - must never
         * make the helper reopen a file at the old path and write rows with this file's trip and channel ids into
         * it), then [handleCorruption], then [afterSetAside] for a file whether or not it moved, so the owner is
         * always told and the process always restarts.
         */
        fun onCorruption(
            path: String?,
            block: () -> Unit,
            close: () -> Unit,
            saveMessage: (String) -> Unit,
            setAside: (File) -> Unit,
            afterSetAside: (SetAsideResult) -> Unit,
            log: (String, Throwable?) -> Unit = logE,
        ) {
            block()
            when (val result = handleCorruption(path, close, saveMessage, setAside, log)) {
                SetAsideResult.MOVED, SetAsideResult.NOT_MOVED -> afterSetAside(result)
                SetAsideResult.IN_MEMORY -> Unit
            }
        }

        /**
         * Closes the connection, saves [FitDatabase.DAMAGED_MESSAGE] and only then sets the file at [path] aside
         * (killed in between, the next start must already know the file was set aside on purpose, not lost in a
         * restore). If the move fails the message becomes [FitDatabase.DAMAGED_NOT_MOVED_MESSAGE]; it never falls back
         * to deleting: a file left in place is still recoverable by hand. An in-memory database is left alone.
         */
        fun handleCorruption(
            path: String?,
            close: () -> Unit,
            saveMessage: (String) -> Unit,
            setAside: (File) -> Unit,
            log: (String, Throwable?) -> Unit = logE,
        ): SetAsideResult {
            log("database reported corrupt: setting it aside ($path)", null)
            runCatching { close() }
            if (path == null || path == ":memory:" || path.isBlank()) return SetAsideResult.IN_MEMORY
            save(saveMessage, FitDatabase.DAMAGED_MESSAGE, log)
            return try {
                setAside(File(path))
                SetAsideResult.MOVED
            } catch (e: Exception) {
                log("could not set the damaged database aside; it is left in place", e)
                save(saveMessage, FitDatabase.DAMAGED_NOT_MOVED_MESSAGE, log)
                SetAsideResult.NOT_MOVED
            }
        }

        /** A failed save must not stop the file from being set aside (its data is kept either way). */
        private fun save(saveMessage: (String) -> Unit, text: String, log: (String, Throwable?) -> Unit) {
            try {
                saveMessage(text)
            } catch (e: Exception) {
                log("could not save the damaged-database message", e)
            }
        }
    }
}

/**
 * [delegate] until [block] is called; from then on every member that reaches the database throws, so nothing reopens
 * (and thereby recreates) the database file in this process. Plain Kotlin over the androidx interface: tested on the JVM.
 *
 * Opens and [block] are serialized by [lock]: a thread that passed the check must not reach the real helper after the
 * corruption callback closed and moved the file (the framework helper would see its database closed and open the path
 * again, creating an empty file there). [block] sets the flag first, so new callers fail at once, then waits for an
 * open already in flight, which then refuses to hand out its database. The lock is reentrant because SQLite can report
 * corruption from inside an open, on the opening thread. It is held only across the delegate's own open, which takes no
 * app lock and returns at once for a database that is already open, so the corruption callback's wait is short and
 * cannot deadlock with the thread that reported the damage (that thread is never inside this lock unless it is the
 * opener itself).
 */
internal class GuardedOpenHelper(private val delegate: SupportSQLiteOpenHelper) : SupportSQLiteOpenHelper by delegate {
    private val lock = ReentrantLock()

    @Volatile var blocked = false
        private set

    fun block() {
        blocked = true
        // Wait out an open that passed the check before the flag was set.
        lock.withLock {}
    }

    private fun check() {
        if (blocked) throw IllegalStateException("database was damaged and set aside")
    }

    private fun open(get: () -> SupportSQLiteDatabase): SupportSQLiteDatabase {
        check()
        return lock.withLock {
            check()
            val db = get()
            // Blocked during this open (corruption reported meanwhile): the database must not be used.
            check()
            db
        }
    }

    override val writableDatabase: SupportSQLiteDatabase
        get() = open { delegate.writableDatabase }

    override val readableDatabase: SupportSQLiteDatabase
        get() = open { delegate.readableDatabase }

    override fun setWriteAheadLoggingEnabled(enabled: Boolean) {
        check()
        lock.withLock {
            check()
            delegate.setWriteAheadLoggingEnabled(enabled)
        }
    }
}
