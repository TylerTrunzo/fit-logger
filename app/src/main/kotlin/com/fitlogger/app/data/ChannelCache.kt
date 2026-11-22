package com.fitlogger.app.data

import com.fitlogger.obd.pids.PidCatalog

/**
 * The channel dictionary cache of [RoomTripStore] (plain Kotlin: tested on the JVM). [loadAll], [insert] and [lookupId]
 * are the channel table's queries.
 *
 * An id resolved inside a transaction that later rolls back may not exist in the table (and SQLite's AUTOINCREMENT
 * counter rolls back too, so the id can be handed to another channel): [guard] forgets the whole cache when the
 * guarded write fails. [channel] never throws for an unknown id; it returns a placeholder labelled as unknown.
 */
internal class ChannelCache(
    private val loadAll: () -> List<ChannelEntity>,
    private val insert: (ChannelEntity) -> Unit,
    private val lookupId: (source: String, key: String) -> Int?,
) {
    private val ids = HashMap<Pair<String, String>, Int>()
    private val byId = HashMap<Int, ChannelEntity>()

    @Synchronized
    fun clear() {
        ids.clear()
        byId.clear()
    }

    private fun load() {
        if (byId.isNotEmpty()) return
        loadAll().forEach { remember(it) }
    }

    private fun remember(c: ChannelEntity) {
        ids[c.source to c.key] = c.id
        byId[c.id] = c
    }

    /** Dictionary id for (source, key); any key is accepted, unit `raw` when the catalog does not know it. */
    @Synchronized
    fun id(source: String, key: String): Int {
        load()
        ids[source to key]?.let { return it }
        val unit = PidCatalog.channel(key)?.unit ?: "raw"
        insert(ChannelEntity(source = source, key = key, unit = unit))
        val id = checkNotNull(lookupId(source, key)) { "channel $source/$key not stored" }
        remember(ChannelEntity(id, source, key, unit))
        return id
    }

    /** The channel with [id], re-reading the table once on a miss; a placeholder when it is not there at all. */
    @Synchronized
    fun channel(id: Int): ChannelEntity {
        load()
        byId[id]?.let { return it }
        loadAll().forEach { remember(it) }
        return byId[id] ?: ChannelEntity(id, "?", "unknown_channel_$id", "raw")
    }

    /** Runs [block]; if it throws, forgets every cached id before rethrowing. */
    fun <T> guard(block: () -> T): T = try {
        block()
    } catch (t: Throwable) {
        clear()
        throw t
    }
}
