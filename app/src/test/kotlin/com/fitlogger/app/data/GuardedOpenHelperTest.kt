package com.fitlogger.app.data

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class GuardedOpenHelperTest {
    private val db = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SupportSQLiteDatabase::class.java)) { _, _, _ ->
        throw UnsupportedOperationException()
    } as SupportSQLiteDatabase

    /** Counts opens: after a close, a real helper's next open would recreate the file at the old path. */
    private class FakeHelper(private val db: SupportSQLiteDatabase, private val onOpen: () -> Unit = {}) : SupportSQLiteOpenHelper {
        @Volatile var opens = 0
        var closes = 0
        var walCalls = 0
        override val databaseName = "fitlogger.db"
        override fun setWriteAheadLoggingEnabled(enabled: Boolean) {
            walCalls++
        }
        override val writableDatabase: SupportSQLiteDatabase get() = db.also { onOpen(); opens++ }
        override val readableDatabase: SupportSQLiteDatabase get() = db.also { onOpen(); opens++ }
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

    @Test
    fun blockedHelperRefusesEveryOpenPath() {
        // The whole SupportSQLiteOpenHelper surface (androidx.sqlite 2.5, used by Room 2.7): databaseName,
        // setWriteAheadLoggingEnabled, writableDatabase, readableDatabase, close. Every member that reaches the live
        // database refuses once blocked; only the name and close (which never opens) still pass through.
        val fake = FakeHelper(db)
        val guarded = GuardedOpenHelper(fake)
        guarded.setWriteAheadLoggingEnabled(true)
        assertEquals(1, fake.walCalls)

        guarded.block()
        assertThrows(IllegalStateException::class.java) { guarded.writableDatabase }
        assertThrows(IllegalStateException::class.java) { guarded.readableDatabase }
        assertThrows(IllegalStateException::class.java) { guarded.setWriteAheadLoggingEnabled(false) }
        assertEquals(0, fake.opens)
        assertEquals(1, fake.walCalls)
        assertEquals("fitlogger.db", guarded.databaseName)
        guarded.close()
        assertEquals(1, fake.closes)
    }

    @Test
    fun blockWaitsForAnOpenInFlight_andThatOpenIsRefused() {
        // The race: a thread passes the blocked check, then the corruption callback blocks, closes and moves the
        // file, and only then does that thread reach the real helper, which reopens (creates) a file at the old path.
        // block() must not return while an open is in flight, and the in-flight open must not hand out a database.
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fake = FakeHelper(db) {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        val guarded = GuardedOpenHelper(fake)
        val opened = AtomicReference<Result<SupportSQLiteDatabase>>()
        val opener = thread { opened.set(runCatching { guarded.writableDatabase }) }
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        val blockDone = CountDownLatch(1)
        val blocker = thread { guarded.block(); blockDone.countDown() }
        assertFalse(blockDone.await(300, TimeUnit.MILLISECONDS), "block() returned while an open was in flight")
        // New callers are refused at once, without waiting for the open in flight.
        assertThrows(IllegalStateException::class.java) { guarded.readableDatabase }

        release.countDown()
        assertTrue(blockDone.await(5, TimeUnit.SECONDS))
        opener.join(5_000)
        blocker.join(5_000)
        assertFalse(opener.isAlive, "opener did not finish")
        assertFalse(blocker.isAlive, "blocker did not finish")
        assertTrue(opened.get().exceptionOrNull() is IllegalStateException, "in-flight open handed out a database")
    }

    @Test
    fun blockFromInsideAnOpen_doesNotDeadlock() {
        // SQLite can report corruption while the helper is opening, on the opening thread itself.
        lateinit var guarded: GuardedOpenHelper
        val fake = FakeHelper(db) { guarded.block() }
        guarded = GuardedOpenHelper(fake)
        val opened = AtomicReference<Result<SupportSQLiteDatabase>>()
        val t = thread { opened.set(runCatching { guarded.writableDatabase }) }
        t.join(5_000)
        assertFalse(t.isAlive, "deadlocked")
        assertTrue(opened.get().exceptionOrNull() is IllegalStateException)
    }
}
