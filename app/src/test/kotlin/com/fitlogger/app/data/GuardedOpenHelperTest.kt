package com.fitlogger.app.data

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy

class GuardedOpenHelperTest {
    private val db = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SupportSQLiteDatabase::class.java)) { _, _, _ ->
        throw UnsupportedOperationException()
    } as SupportSQLiteDatabase

    /** Counts opens: after a close, a real helper's next open would recreate the file at the old path. */
    private class FakeHelper(private val db: SupportSQLiteDatabase) : SupportSQLiteOpenHelper {
        var opens = 0
        var closes = 0
        override val databaseName = "fitlogger.db"
        override fun setWriteAheadLoggingEnabled(enabled: Boolean) = Unit
        override val writableDatabase: SupportSQLiteDatabase get() = db.also { opens++ }
        override val readableDatabase: SupportSQLiteDatabase get() = db.also { opens++ }
        override fun close() {
            closes++
        }
    }

    @Test
    fun passesThroughUntilBlocked_thenNeverOpensAgain() {
        val fake = FakeHelper(db)
        val guarded = GuardedOpenHelper(fake)
        assertSame(db, guarded.writableDatabase)
        assertSame(db, guarded.readableDatabase)
        assertEquals("fitlogger.db", guarded.databaseName)

        guarded.block()
        assertThrows(IllegalStateException::class.java) { guarded.writableDatabase }
        assertThrows(IllegalStateException::class.java) { guarded.readableDatabase }
        assertEquals(2, fake.opens)
        guarded.close()
        assertEquals(1, fake.closes)
    }
}
