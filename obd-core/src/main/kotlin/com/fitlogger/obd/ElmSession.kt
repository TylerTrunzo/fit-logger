package com.fitlogger.obd

import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.time.Instant

class ForbiddenCommandException(cmd: String) : Exception("Forbidden command (read-only logger): '$cmd'")

/** Sends text commands, reads up to the `>` prompt, records all bytes, classifies the reply. */
class ElmSession(
    private val transport: Transport,
    private val sink: TranscriptSink,
    private val clock: () -> Long,
) {
    private val start = clock()

    private fun note(dir: Dir, text: String) {
        val now = clock()
        sink.record(TranscriptEntry(now - start, Instant.ofEpochMilli(now).toString(), dir, text))
    }

    suspend fun command(cmd: String, timeoutMs: Long = 2000): ElmResponse {
        val normalized = cmd.replace(" ", "").uppercase()
        requireAllowed(cmd, normalized)

        note(Dir.TX, cmd)
        transport.write((cmd + "\r").toByteArray(Charsets.ISO_8859_1))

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
            throw IOException("Transport closed while waiting for reply to '$cmd'")
        }
        if (done == null) {
            note(Dir.NOTE, "timeout after ${timeoutMs}ms")
            return ElmResponse.Timeout(raw.toString())
        }
        return classify(raw.toString(), normalized)
    }

    private fun requireAllowed(cmd: String, normalized: String) {
        // Embedded CR/LF or other unusual characters would let the adapter run a second command.
        if (!cmd.all { it in SAFE_CHARS }) throw ForbiddenCommandException(cmd)
        if (normalized.startsWith("AT") || normalized.startsWith("ST")) return
        if (normalized.length < 2 || normalized.substring(0, 2) !in ALLOWED_MODES) {
            throw ForbiddenCommandException(cmd)
        }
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
        val SAFE_CHARS: Set<Char> = (('0'..'9') + ('A'..'Z') + ('a'..'z') + " ?<>.,=:".toList()).toSet()
        val ALLOWED_MODES = setOf("01", "03", "06", "07", "09", "0A")
    }
}
