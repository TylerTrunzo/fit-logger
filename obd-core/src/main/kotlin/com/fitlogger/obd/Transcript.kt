package com.fitlogger.obd

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileOutputStream

enum class Dir { TX, RX, NOTE }

/** [tMs] is milliseconds since the session started; [wallIso] is the wall-clock instant. */
data class TranscriptEntry(val tMs: Long, val wallIso: String, val dir: Dir, val text: String)

interface TranscriptSink {
    fun record(e: TranscriptEntry)
    fun flush()
    fun close()
}

/**
 * Writes one JSON object per line. Flushes (and syncs to disk) from [record] once at least
 * [flushEveryMs] have passed on [clock] since the last flush, and on [flush] / [close].
 */
class JsonlTranscriptSink(
    file: File,
    private val flushEveryMs: Long = 2000,
    private val clock: () -> Long,
) : TranscriptSink {
    private val stream = FileOutputStream(file, true)
    private val writer = stream.bufferedWriter(Charsets.UTF_8)
    private var lastFlush = clock()
    private var closed = false

    @Synchronized
    override fun record(e: TranscriptEntry) {
        if (closed) return
        val obj = buildJsonObject {
            put("t", JsonPrimitive(e.tMs))
            put("wall", e.wallIso)
            put("dir", e.dir.name)
            put("text", e.text)
        }
        writer.write(obj.toString())
        writer.write("\n")
        if (clock() - lastFlush >= flushEveryMs) flush()
    }

    @Synchronized
    override fun flush() {
        if (closed) return
        writer.flush()
        stream.fd.sync()
        lastFlush = clock()
    }

    @Synchronized
    override fun close() {
        if (closed) return
        try {
            flush()
        } finally {
            closed = true
            writer.close()
        }
    }
}
