package com.fitlogger.obd

/** Discards everything. */
object NullSink : TranscriptSink {
    override fun record(e: TranscriptEntry) {}
    override fun flush() {}
    override fun close() {}
}

/** Keeps entries in memory for assertions. */
class RecordingSink : TranscriptSink {
    val entries = mutableListOf<TranscriptEntry>()
    override fun record(e: TranscriptEntry) {
        entries += e
    }
    override fun flush() {}
    override fun close() {}
}
