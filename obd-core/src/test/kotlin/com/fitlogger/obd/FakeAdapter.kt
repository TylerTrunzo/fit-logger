package com.fitlogger.obd

import kotlinx.coroutines.channels.Channel

/** Scripted in-memory adapter. Lives in test sources only. */
class FakeAdapter(
    private val script: Map<String, List<String>>,
    private val failAfterReads: Int? = null,
) : Transport {
    private val chunks = Channel<ByteArray>(Channel.UNLIMITED)
    private var reads = 0
    private var pending: ByteArray? = null

    /** Every write received, decoded, in order. */
    val written = mutableListOf<String>()

    override suspend fun write(bytes: ByteArray) {
        val text = String(bytes, Charsets.ISO_8859_1)
        written += text
        val key = text.trimEnd('\r', '\n').replace(" ", "").uppercase()
        val reply = script[key.uppercase()] ?: listOf("?\r\r>")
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
