package com.fitlogger.obd

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay

/** Scripted in-memory adapter. Lives in test sources only. */
class FakeAdapter(
    private val script: Map<String, List<String>>,
    private val failAfterReads: Int? = null,
    /** Optional per-current-header overrides (key: header as sent to ATSH, e.g. "7E0"); falls back to [script]. */
    private val headerScripts: Map<String, Map<String, List<String>>> = emptyMap(),
    /** Delay (virtual time under runTest) before each reply is made available. */
    private val replyDelayMs: Long = 0,
    /** Optional dynamic override: (normalized command, 1-based count of that command so far) -> reply, or null to use the script. */
    private val replyOverride: ((String, Int) -> List<String>?)? = null,
    /**
     * Optional extra delay (virtual time) for a normalized command, on top of [replyDelayMs], e.g. a slow or silent
     * module. May be negative (a reply that comes sooner), down to no delay at all.
     */
    private val extraDelayMs: ((String) -> Long)? = null,
) : Transport {
    private val counts = HashMap<String, Int>()
    private var header: String? = null

    private val chunks = Channel<ByteArray>(Channel.UNLIMITED)
    private var reads = 0
    private var pending: ByteArray? = null

    /** Every write received, decoded, in order. */
    val written = mutableListOf<String>()

    override suspend fun write(bytes: ByteArray) {
        val text = String(bytes, Charsets.ISO_8859_1)
        val key = text.trimEnd('\r', '\n').replace(" ", "").uppercase()
        val wait = replyDelayMs + (extraDelayMs?.invoke(key) ?: 0L)
        if (wait > 0) delay(wait)
        written += text
        if (key.startsWith("ATSH")) header = key.removePrefix("ATSH")
        val count = (counts[key] ?: 0) + 1
        counts[key] = count
        val reply = replyOverride?.invoke(key, count) ?: headerScripts[header]?.get(key) ?: script[key] ?: listOf("?\r\r>")
        reply.forEach { chunks.trySend(it.toByteArray(Charsets.ISO_8859_1)) }
    }

    /** Makes [text] arrive as if the adapter sent it unprompted (e.g. a late reply). */
    fun inject(text: String) {
        chunks.trySend(text.toByteArray(Charsets.ISO_8859_1))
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

    /** True once [close] was called. */
    var closed = false
        private set

    override fun close() {
        closed = true
        chunks.close()
    }
}
