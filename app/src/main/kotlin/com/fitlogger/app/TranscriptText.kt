package com.fitlogger.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/** Turns a capture's transcript.jsonl into short readable lines for the on-screen log viewer. */
object TranscriptText {
    /** One transcript JSON line → e.g. `1234 TX 0100` or `1250 RX 7E8064100BE3FA813⏎⏎>`. */
    fun format(jsonLine: String): String = try {
        val o = Json.parseToJsonElement(jsonLine).jsonObject
        val t = o["t"]?.jsonPrimitive?.content ?: "?"
        val dir = o["dir"]?.jsonPrimitive?.content ?: "?"
        val text = (o["text"]?.jsonPrimitive?.content ?: "")
            .replace("\r", "⏎").replace("\n", "↵").replace("\u0000", "")
        "$t $dir $text"
    } catch (e: Exception) {
        jsonLine
    }

    /** The last [maxLines] transcript lines of [captureDir], formatted; a message if there is no transcript. */
    fun tail(captureDir: File, maxLines: Int = 400): List<String> {
        val f = File(captureDir, "transcript.jsonl")
        if (!f.exists()) return listOf("(no transcript in this capture)")
        val lines = f.readLines().filter { it.isNotBlank() }
        val shown = lines.takeLast(maxLines).map(::format)
        return if (lines.size > maxLines) listOf("(showing last $maxLines of ${lines.size} lines)") + shown else shown
    }
}
