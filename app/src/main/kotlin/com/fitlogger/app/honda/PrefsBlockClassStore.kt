package com.fitlogger.app.honda

import android.content.Context
import com.fitlogger.app.ui.Prefs
import com.fitlogger.obd.honda.BlockClass
import com.fitlogger.obd.honda.BlockId
import com.fitlogger.obd.honda.HondaBlocks
import com.fitlogger.obd.record.BlockClassStore

/**
 * Keeps each Honda block's class in app preferences between trips. The recorder calls it from its own (IO) coroutine,
 * once at the start of a connection and once at its end, so no read or write happens on the main thread.
 */
class PrefsBlockClassStore(private val context: Context) : BlockClassStore {
    override fun load(): Map<BlockId, BlockClass> =
        decodeClasses(Prefs.app(context).getString(Prefs.KEY_HONDA_CLASSES, null))

    override fun save(classes: Map<BlockId, BlockClass>) {
        Prefs.app(context).edit().putString(Prefs.KEY_HONDA_CLASSES, encodeClasses(classes)).apply()
    }
}

private val ENTRY = Regex("\"([0-9A-Fa-f]{2}):([0-9A-Fa-f]{4})\"\\s*:\\s*\"([A-Z]+)\"")
private val CATALOG: Set<BlockId> by lazy { HondaBlocks.data.toSet() }

/** `{"0E:2610":"MOVING",...}`: module and four-digit identifier in upper-case hex. Written by hand: the JVM unit tests have no org.json. */
fun encodeClasses(m: Map<BlockId, BlockClass>): String =
    m.entries.joinToString(",", "{", "}") { (id, c) -> "\"${id.module}:%04X\":\"${c.name}\"".format(id.did) }

/**
 * Reads [encodeClasses] output (every [BlockClass], `RARE` included); malformed entries, class names this version does
 * not know and blocks outside the committed catalog are dropped.
 */
fun decodeClasses(s: String?): Map<BlockId, BlockClass> {
    if (s.isNullOrBlank()) return emptyMap()
    val out = LinkedHashMap<BlockId, BlockClass>()
    for (m in ENTRY.findAll(s)) {
        val id = BlockId(m.groupValues[1].uppercase(), m.groupValues[2].toInt(16))
        val c = BlockClass.entries.firstOrNull { it.name == m.groupValues[3] } ?: continue
        if (id in CATALOG) out[id] = c
    }
    return out
}
