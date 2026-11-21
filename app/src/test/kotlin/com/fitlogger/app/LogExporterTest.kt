package com.fitlogger.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipFile

class LogExporterTest {
    @TempDir lateinit var tmp: File

    @Test
    fun zipsEveryCaptureFolderWithRelativePaths() {
        val root = File(tmp, "captures")
        File(root, "20260101-100000").mkdirs()
        File(root, "20260101-100000/transcript.jsonl").writeText("a\nb\n")
        File(root, "20260101-100000/discovery.json").writeText("{}")
        File(root, "20260102-090000").mkdirs()
        File(root, "20260102-090000/transcript.jsonl").writeText("c")
        val out = File(tmp, "out.zip")

        LogExporter.zipDirectory(root, out)

        ZipFile(out).use { z ->
            val names = z.entries().toList().map { it.name }.sorted()
            assertEquals(
                listOf(
                    "20260101-100000/discovery.json",
                    "20260101-100000/transcript.jsonl",
                    "20260102-090000/transcript.jsonl",
                ),
                names,
            )
            assertEquals("a\nb\n", z.getInputStream(z.getEntry("20260101-100000/transcript.jsonl")).readBytes().decodeToString())
        }
    }
}
