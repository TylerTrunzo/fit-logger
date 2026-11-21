package com.fitlogger.obd

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class TranscriptTest {
    @TempDir lateinit var dir: File

    private fun lines(f: File) = f.readLines().filter { it.isNotBlank() }

    @Test fun flushesOnIntervalAndClose() {
        var now = 1_000L
        val file = File(dir, "t.jsonl")
        val sink = JsonlTranscriptSink(file, 2000) { now }
        sink.record(TranscriptEntry(0, "w0", Dir.TX, "010C"))
        assertEquals(0, lines(file).size)
        now += 1999
        sink.record(TranscriptEntry(1999, "w1", Dir.RX, "41\r>"))
        assertEquals(0, lines(file).size)
        now += 1
        sink.record(TranscriptEntry(2000, "w2", Dir.NOTE, "n"))
        assertEquals(3, lines(file).size)
        sink.record(TranscriptEntry(2001, "w3", Dir.TX, "0100"))
        assertEquals(3, lines(file).size)
        sink.close()
        val out = lines(file)
        assertEquals(4, out.size)
        val second = Json.parseToJsonElement(out[1]).jsonObject
        assertEquals("1999", second["t"]!!.jsonPrimitive.content)
        assertEquals("w1", second["wall"]!!.jsonPrimitive.content)
        assertEquals("RX", second["dir"]!!.jsonPrimitive.content)
        assertEquals("41\r>", second["text"]!!.jsonPrimitive.content)
    }
}
