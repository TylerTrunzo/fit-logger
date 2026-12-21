package com.fitlogger.obd

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.time.Instant

class ForbiddenCommandException(cmd: String) : Exception("Forbidden command (read-only logger): '$cmd'")

/** Sends text commands, reads up to the `>` prompt, records all bytes, classifies the reply. */
class ElmSession(
    private val transport: Transport,
    private val sink: TranscriptSink,
    private val clock: () -> Long,
    private val profile: GuardProfile = GuardProfile.TRIP,
) {
    private val start = clock()
    private val lock = Mutex()
    private var lastTimedOut = false

    private fun note(dir: Dir, text: String) {
        val now = clock()
        sink.record(TranscriptEntry(now - start, Instant.ofEpochMilli(now).toString(), dir, text))
    }

    /** Serialized: concurrent callers queue, so commands and replies never interleave. */
    suspend fun command(cmd: String, timeoutMs: Long = 2000): ElmResponse = lock.withLock { send(cmd, timeoutMs) }

    /**
     * Diagnostic: passively listens to all bus traffic (`ATMA`) for [durationMs], then stops it by sending a
     * lone carriage return and waits for the prompt. If the adapter stops by itself first (a `>` prompt, e.g. after
     * `BUFFER FULL`), it returns at once and sends no carriage return. Sends nothing onto the car's bus (call
     * `ATCSM1` first so the adapter does not even acknowledge frames). Returns everything heard, including the stop
     * reply.
     */
    suspend fun monitor(durationMs: Long): String = lock.withLock {
        if (lastTimedOut) {
            lastTimedOut = false
            discardLateReply()
        }
        val raw = StringBuilder()
        val buf = ByteArray(256)
        suspend fun readUntil(deadlineMs: Long, stopOnPrompt: Boolean) {
            withTimeoutOrNull(deadlineMs) {
                while (!(stopOnPrompt && raw.contains('>'))) {
                    val n = transport.read(buf)
                    if (n < 0) throw IOException("Transport closed while monitoring")
                    val chunk = String(buf, 0, n, Charsets.ISO_8859_1)
                    note(Dir.RX, chunk)
                    raw.append(chunk)
                }
            }
        }
        note(Dir.TX, "ATMA")
        transport.write("ATMA\r".toByteArray(Charsets.ISO_8859_1))
        // Stop reading at a prompt: the adapter stopped by itself (BUFFER FULL, an error). Then send no CR, because a
        // lone CR at an idle prompt repeats the last command (ATMA) on ELM/STN adapters and monitoring would restart.
        readUntil(durationMs, stopOnPrompt = true)
        if (raw.contains('>')) return@withLock raw.toString()
        note(Dir.TX, "(stop monitoring)")
        transport.write("\r".toByteArray(Charsets.ISO_8859_1))
        val before = raw.length
        readUntil(2000, stopOnPrompt = true)
        if (!raw.substring(before).contains('>')) lastTimedOut = true
        raw.toString()
    }

    /** After a timeout the adapter may still answer; read and drop that late reply so it is not taken for the next one. */
    private suspend fun discardLateReply() {
        val buf = ByteArray(256)
        var seen = false
        var closed = false
        withTimeoutOrNull(LATE_REPLY_WINDOW_MS) {
            var gotPrompt = false
            while (!gotPrompt) {
                val n = transport.read(buf)
                if (n < 0) {
                    closed = true
                    return@withTimeoutOrNull
                }
                val chunk = String(buf, 0, n, Charsets.ISO_8859_1)
                note(Dir.RX, chunk)
                seen = true
                gotPrompt = chunk.contains('>')
            }
        }
        if (seen) note(Dir.NOTE, "late reply discarded")
        if (closed) {
            note(Dir.NOTE, "transport closed")
            throw IOException("Transport closed while discarding a late reply")
        }
    }

    private suspend fun send(cmd: String, timeoutMs: Long): ElmResponse {
        if (!CommandGuard.allowed(cmd, profile)) throw ForbiddenCommandException(cmd)
        val normalized = cmd.replace(" ", "").uppercase()

        if (lastTimedOut) {
            lastTimedOut = false
            discardLateReply()
        }
        note(Dir.TX, cmd)
        transport.write((cmd + "\r").toByteArray(Charsets.ISO_8859_1))

        val (raw, gotPrompt) = readToPrompt(timeoutMs, "reply to '$cmd'")
        if (!gotPrompt) return ElmResponse.Timeout(raw)
        return classify(raw, normalized)
    }

    /**
     * Sends nothing and reads whatever the adapter still sends, up to the `>` prompt or [timeoutMs]. For a module
     * that answered NRC 0x78 (response pending): the final reply can come after the adapter's own reply window.
     * Returns the raw text read (empty if nothing came).
     */
    suspend fun awaitMore(timeoutMs: Long): String = lock.withLock {
        lastTimedOut = false // the bytes still to come are exactly what the caller wants, not a stale reply
        readToPrompt(timeoutMs, "more of a pending reply").first
    }

    /** Reads up to the prompt or [timeoutMs]; returns the text and whether the prompt came. Marks a timeout. */
    private suspend fun readToPrompt(timeoutMs: Long, what: String): Pair<String, Boolean> {
        val raw = StringBuilder()
        val buf = ByteArray(256)
        var closed = false
        val done = withTimeoutOrNull(timeoutMs) {
            while (!raw.contains('>')) {
                val n = transport.read(buf)
                if (n < 0) {
                    closed = true
                    return@withTimeoutOrNull
                }
                val chunk = String(buf, 0, n, Charsets.ISO_8859_1)
                note(Dir.RX, chunk) // transcribe before any parsing
                raw.append(chunk)
            }
        }
        if (closed) {
            note(Dir.NOTE, "transport closed")
            throw IOException("Transport closed while waiting for $what")
        }
        if (done == null) {
            note(Dir.NOTE, "timeout after ${timeoutMs}ms")
            lastTimedOut = true
            return raw.toString() to false
        }
        return raw.toString() to true
    }

    private fun classify(raw: String, normalizedCmd: String): ElmResponse {
        val lines = raw.replace("\u0000", "")
            .split('\r', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != ">" }
            .map { it.removeSuffix(">").trim() }
            .filter { it.isNotEmpty() }
            .toMutableList()
        if (lines.isNotEmpty() && lines[0].replace(" ", "").uppercase() == normalizedCmd) lines.removeAt(0)
        lines.removeAll { it.uppercase().startsWith("SEARCHING") }

        for (line in lines) {
            val u = line.uppercase()
            val kind = when {
                "UNABLE TO CONNECT" in u -> ErrorKind.UNABLE_TO_CONNECT
                "CAN ERROR" in u -> ErrorKind.CAN_ERROR
                u.startsWith("BUS INIT") && u.endsWith("ERROR") -> ErrorKind.BUS_INIT
                "BUS ERROR" in u -> ErrorKind.BUS_ERROR
                "BUFFER FULL" in u -> ErrorKind.BUFFER_FULL
                u == "STOPPED" -> ErrorKind.STOPPED
                u == "?" -> ErrorKind.UNKNOWN_COMMAND
                u.endsWith("ERROR") -> ErrorKind.OTHER
                else -> null
            }
            if (kind != null) return ElmResponse.AdapterError(raw, kind)
        }
        if (lines.any { it.uppercase() == "NO DATA" }) return ElmResponse.NoData(raw)
        return ElmResponse.Lines(raw, lines)
    }

    private companion object {
        const val LATE_REPLY_WINDOW_MS = 500L
    }
}
