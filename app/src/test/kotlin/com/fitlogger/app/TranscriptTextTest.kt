package com.fitlogger.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class TranscriptTextTest {
    @Test
    fun formatsRxWithVisibleLineBreaks() {
        val line = """{"t":1250,"wall":"2026-11-21T14:18:26Z","dir":"RX","text":"7E8064100BE3FA813\r\r>"}"""
        assertEquals("1250 RX 7E8064100BE3FA813⏎⏎>", TranscriptText.format(line))
    }

    @Test
    fun malformedLineIsShownAsIs() {
        assertEquals("not json", TranscriptText.format("not json"))
    }

    @Test
    fun tailKeepsLastLinesAndSaysSo(@TempDir dir: File) {
        File(dir, "transcript.jsonl").writeText(
            (1..5).joinToString("\n") { """{"t":$it,"wall":"w","dir":"TX","text":"01$it"}""" } + "\n",
        )
        assertEquals(
            listOf("(showing last 2 of 5 lines)", "4 TX 014", "5 TX 015"),
            TranscriptText.tail(dir, maxLines = 2),
        )
    }

    @Test
    fun tailWithoutTranscript(@TempDir dir: File) {
        assertEquals(listOf("(no transcript in this capture)"), TranscriptText.tail(dir))
    }
}
