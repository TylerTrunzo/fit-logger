package com.fitlogger.app.data

import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import java.io.File

/**
 * Wraps [delegate] so that SQLite's corruption report never deletes the database (Android's default handler deletes
 * the file and every trip in it). Instead the connection is closed and [setAside] moves the file away (see
 * `SafetyCopies.setAsideCorrupt`); every other callback goes to Room's own callback unchanged.
 */
class SetAsideOnCorruptionFactory(
    private val delegate: SupportSQLiteOpenHelper.Factory = FrameworkSQLiteOpenHelperFactory(),
    private val setAside: (File) -> Unit,
) : SupportSQLiteOpenHelper.Factory {
    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        val room = configuration.callback
        val callback = object : SupportSQLiteOpenHelper.Callback(room.version) {
            override fun onConfigure(db: SupportSQLiteDatabase) = room.onConfigure(db)
            override fun onCreate(db: SupportSQLiteDatabase) = room.onCreate(db)
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                room.onUpgrade(db, oldVersion, newVersion)
            override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                room.onDowngrade(db, oldVersion, newVersion)
            override fun onOpen(db: SupportSQLiteDatabase) = room.onOpen(db)

            override fun onCorruption(db: SupportSQLiteDatabase) {
                val path = db.path
                Log.e(TAG, "database reported corrupt: setting it aside ($path)")
                runCatching { db.close() }
                if (path == null || path == ":memory:" || path.isBlank()) return
                try {
                    setAside(File(path))
                } catch (e: Exception) {
                    // Never fall back to deleting: a file that stays in place is still recoverable by hand.
                    Log.e(TAG, "could not set the damaged database aside", e)
                }
            }
        }
        return delegate.create(
            SupportSQLiteOpenHelper.Configuration.builder(configuration.context)
                .name(configuration.name)
                .callback(callback)
                .noBackupDirectory(configuration.useNoBackupDirectory)
                .allowDataLossOnRecovery(configuration.allowDataLossOnRecovery)
                .build(),
        )
    }

    private companion object {
        const val TAG = "FitDatabase"
    }
}
