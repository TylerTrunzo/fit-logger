package com.fitlogger.app.data

import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import java.io.File

/**
 * Wraps [delegate] so that SQLite's corruption report never deletes the database (Android's default handler deletes
 * the file and every trip in it). Instead the connection is closed and [setAside] moves the file away (see
 * `SafetyCopies.setAsideCorrupt`); every other callback goes to Room's own callback unchanged. Only when the file was
 * really moved does [afterSetAside] run (FitDatabase blocks itself and restarts the process there: Room would otherwise
 * reopen an empty file under writers whose cached channel ids and open trip id belong to the old one).
 */
class SetAsideOnCorruptionFactory(
    private val delegate: SupportSQLiteOpenHelper.Factory = FrameworkSQLiteOpenHelperFactory(),
    private val afterSetAside: () -> Unit = {},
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

            override fun onCorruption(db: SupportSQLiteDatabase) {
                // Block first: other threads (flush ticker, GPS thread, a backup) must never make the helper reopen
                // a fresh empty file at the old path and write rows with this file's trip and channel ids into it.
                guarded.block()
                if (handleCorruption(db.path, { db.close() }, setAside)) afterSetAside()
            }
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

        /**
         * Closes the connection and sets the file at [path] aside. True only when the file was moved; false for an
         * in-memory database or when the move failed (never falls back to deleting: a file left in place is still
         * recoverable by hand).
         */
        fun handleCorruption(
            path: String?,
            close: () -> Unit,
            setAside: (File) -> Unit,
            log: (String, Throwable?) -> Unit = { m, e -> Log.e(TAG, m, e) },
        ): Boolean {
            log("database reported corrupt: setting it aside ($path)", null)
            runCatching { close() }
            if (path == null || path == ":memory:" || path.isBlank()) return false
            return try {
                setAside(File(path))
                true
            } catch (e: Exception) {
                log("could not set the damaged database aside", e)
                false
            }
        }
    }
}

/**
 * [delegate] until [block] is called; from then on every database access throws, so nothing reopens (and thereby
 * recreates) the database file in this process. Plain Kotlin over the androidx interface: tested on the JVM.
 */
internal class GuardedOpenHelper(private val delegate: SupportSQLiteOpenHelper) : SupportSQLiteOpenHelper by delegate {
    @Volatile var blocked = false
        private set

    fun block() {
        blocked = true
    }

    private fun check() {
        if (blocked) throw IllegalStateException("database was damaged and set aside")
    }

    override val writableDatabase: SupportSQLiteDatabase
        get() {
            check()
            return delegate.writableDatabase
        }

    override val readableDatabase: SupportSQLiteDatabase
        get() {
            check()
            return delegate.readableDatabase
        }
}
