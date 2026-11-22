package com.fitlogger.app.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class ChannelCacheTest {
    /** A channel table whose inserts can be rolled back, like SQLite AUTOINCREMENT inside a failed transaction. */
    private class Table {
        val rows = linkedMapOf<Int, ChannelEntity>()
        var next = 1
        fun insert(c: ChannelEntity) {
            if (rows.values.none { it.source == c.source && it.key == c.key }) rows[next] = c.copy(id = next++)
        }
        fun id(source: String, key: String) = rows.values.firstOrNull { it.source == source && it.key == key }?.id
        fun rollback(to: Map<Int, ChannelEntity>, nextId: Int) {
            rows.clear(); rows.putAll(to); next = nextId
        }
    }

    private val table = Table()
    private val cache = ChannelCache({ table.rows.values.toList() }, table::insert, table::id)

    @Test fun cacheIsClearedWhenTheGuardedWriteFails() {
        val before = LinkedHashMap(table.rows)
        val nextBefore = table.next
        assertThrows(IllegalStateException::class.java) {
            cache.guard {
                cache.id("18DAF10E", "rpm") // resolved, then the transaction rolls back (e.g. disk full)
                table.rollback(before, nextBefore)
                throw IllegalStateException("SQLITE_FULL")
            }
        }
        // The rolled-back id is reused by another channel: the cache must not still map rpm to it.
        assertEquals(1, cache.id("GPS", "gps_lat"))
        assertEquals(2, cache.id("18DAF10E", "rpm"))
        assertEquals("gps_lat", cache.channel(1).key)
        assertEquals("rpm", cache.channel(2).key)
    }

    @Test fun unknownChannelIdGivesPlaceholderInsteadOfThrowing() {
        val c = cache.channel(99)
        assertEquals(ChannelEntity(99, "?", "unknown_channel_99", "raw"), c)
    }

    @Test fun idsAreCachedAndUnitsComeFromTheCatalog() {
        val id = cache.id("18DAF10E", "rpm")
        assertEquals(id, cache.id("18DAF10E", "rpm"))
        assertEquals(1, table.rows.size)
        assertEquals("raw", cache.channel(cache.id("18DAF10E", "made_up_key")).unit)
    }
}
