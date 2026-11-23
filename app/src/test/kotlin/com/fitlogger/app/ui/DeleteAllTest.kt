package com.fitlogger.app.ui

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class DeleteAllTest {
    @TempDir lateinit var filesDir: File

    @Test fun transcriptsWithTheVinAreDeleted() {
        val dir = File(filesDir, "trips/transcripts").apply { mkdirs() }
        File(dir, "20261122-101500.jsonl").writeText("""{"vin":"1HGGK5H40KM000001"}""")
        val other = File(filesDir, "restore-swap-in-progress").apply { writeText("x") }
        deleteTranscripts(filesDir)
        assertFalse(dir.exists())
        assertTrue(other.exists(), "nothing else in filesDir is touched")
        deleteTranscripts(filesDir) // nothing there: no error
    }

    @Test fun scanTranscriptsAreDeleted() {
        val dir = File(filesDir, "scans").apply { mkdirs() }
        File(dir, "1.jsonl").writeText("""{"raw":"18DAF10E 10 14 62 F1 90 31 48 47"}""")
        deleteTranscripts(filesDir)
        assertFalse(dir.exists())
    }
}
