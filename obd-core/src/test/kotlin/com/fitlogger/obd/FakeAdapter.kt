package com.fitlogger.obd

import kotlinx.coroutines.channels.Channel

/** Scripted in-memory adapter. Lives in test sources only. */
class FakeAdapter(
    private val script: Map<String, List<String>>,
    private val failAfterReads: Int? = null,
    /** Optional per-current-header overrides (key: header as sent to ATSH, e.g. "7E0"); falls back to [script]. */
    private val headerScripts: Map<String, Map<String, List<String>>> = emptyMap(),
) : Transport {
    private var header: String? = null

    private val chunks = Channel<ByteArray>(Channel.UNLIMITED)
    private var reads = 0
    private var pending: ByteArray? = null

    /** Every write received, decoded, in order. */
    val written = mutableListOf<String>()

    override suspend fun write(bytes: ByteArray) {
        val text = String(bytes, Charsets.ISO_8859_1)
        written += text
        val key = text.trimEnd('\r', '\n').replace(" ", "").uppercase()
        if (key.startsWith("ATSH")) header = key.removePrefix("ATSH")
        val reply = headerScripts[header]?.get(key) ?: script[key] ?: listOf("?\r\r>")
        reply.forEach { chunks.trySend(it.toByteArray(Charsets.ISO_8859_1)) }
    }

    override suspend fun read(buf: ByteArray): Int {
        if (failAfterReads != null && reads >= failAfterReads) return -1
        reads++
        val data = pending ?: chunks.receive()
        val n = minOf(buf.size, data.size)
        data.copyInto(buf, 0, 0, n)
        pending = if (n < data.size) data.copyOfRange(n, data.size) else null
        return n
    }

    override fun close() {
        chunks.close()
    }
}
