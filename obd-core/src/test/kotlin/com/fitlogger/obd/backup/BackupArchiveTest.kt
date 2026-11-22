package com.fitlogger.obd.backup

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BackupArchiveTest {
    @TempDir lateinit var dir: File

    private fun backup(dbBytes: ByteArray, schema: Int = 1): Pair<File, BackupManifest> {
        val db = File(dir, "src.db").apply { writeBytes(dbBytes) }
        val (n, sha) = BackupArchive.measure(db)
        val m = BackupManifest(schemaVersion = schema, appVersion = "0.1.0", createdUtc = "2026-11-22T10:15:30Z", dbBytes = n, dbSha256 = sha)
        val zip = File(dir, "b.zip")
        zip.outputStream().use { BackupArchive.write(it, m, db) }
        return zip to m
    }

    private fun verdict(zip: File): BackupVerdict {
        val out = File(dir, "out.db")
        return when (val x = BackupArchive.extract(zip, out)) {
            BackupArchive.Extracted.NotABackup -> BackupVerdict.UnknownFormat
            is BackupArchive.Extracted.Found -> BackupCheck.validate(x.manifest, x.bytes, x.sha256, currentSchema = 1)
        }
    }

    private val payload = ByteArray(300_000) { (it * 31 % 251).toByte() }

    @Test
    fun roundTripExtractsExactBytes() {
        val (zip, m) = backup(payload)
        val out = File(dir, "out.db")
        val x = BackupArchive.extract(zip, out) as BackupArchive.Extracted.Found
        assertEquals(m, x.manifest)
        assertEquals(BackupVerdict.Ok, BackupCheck.validate(x.manifest, x.bytes, x.sha256, 1))
        assertTrue(payload.contentEquals(out.readBytes()))
    }

    @Test
    fun cutOffFileIsTruncated() {
        val (zip, _) = backup(java.util.Random(1).let { r -> ByteArray(300_000).also { r.nextBytes(it) } })
        val bytes = zip.readBytes()
        zip.writeBytes(bytes.copyOf(bytes.size / 2))
        assertEquals(BackupVerdict.Truncated, verdict(zip))
    }

    @Test
    fun tamperedDbIsBadChecksum() {
        val db = File(dir, "src.db").apply { writeBytes(payload) }
        val (n, sha) = BackupArchive.measure(db)
        val m = BackupManifest(schemaVersion = 1, appVersion = "x", createdUtc = "2026-11-22T10:15:30Z", dbBytes = n, dbSha256 = sha)
        db.writeBytes(payload.copyOf().also { it[1000] = (it[1000] + 1).toByte() })
        val zip = File(dir, "b.zip")
        zip.outputStream().use { BackupArchive.write(it, m, db) }
        assertEquals(BackupVerdict.BadChecksum, verdict(zip))
    }

    @Test
    fun missingEntriesOrNotAZipAreUnknownFormat() {
        val noManifest = File(dir, "a.zip")
        ZipOutputStream(noManifest.outputStream()).use { z -> z.putNextEntry(ZipEntry("fit.db")); z.write(payload); z.closeEntry() }
        assertEquals(BackupVerdict.UnknownFormat, verdict(noManifest))

        val noDb = File(dir, "c.zip")
        ZipOutputStream(noDb.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("manifest.json"))
            z.write(BackupManifest(schemaVersion = 1, appVersion = "x", createdUtc = "t", dbBytes = 1, dbSha256 = "00").toJson().toByteArray())
            z.closeEntry()
        }
        assertEquals(BackupVerdict.UnknownFormat, verdict(noDb))

        val badJson = File(dir, "d.zip")
        ZipOutputStream(badJson.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("manifest.json")); z.write("{oops".toByteArray()); z.closeEntry()
            z.putNextEntry(ZipEntry("fit.db")); z.write(payload); z.closeEntry()
        }
        assertEquals(BackupVerdict.UnknownFormat, verdict(badJson))

        val text = File(dir, "e.zip").apply { writeText("hello, not a zip") }
        assertEquals(BackupVerdict.UnknownFormat, verdict(text))
    }

    @Test
    fun newerSchemaFromArchive() {
        val (zip, _) = backup(payload, schema = 5)
        assertEquals(BackupVerdict.NewerSchema(5, 1), verdict(zip))
    }

    @Test
    fun extractionStopsJustPastTheManifestSize() {
        val db = File(dir, "src.db").apply { writeBytes(payload) }
        val m = BackupManifest(schemaVersion = 1, appVersion = "x", createdUtc = "2026-11-22T10:15:30Z", dbBytes = 1000, dbSha256 = "00")
        val zip = File(dir, "big.zip")
        zip.outputStream().use { BackupArchive.write(it, m, db) }
        val out = File(dir, "out.db")
        val x = BackupArchive.extract(zip, out) as BackupArchive.Extracted.Found
        assertEquals(1001L, x.bytes)
        assertEquals(1001L, out.length(), "never writes more than dbBytes + 1")
        assertEquals(BackupVerdict.Truncated, BackupCheck.validate(x.manifest, x.bytes, x.sha256, 1))
    }

    @Test
    fun databaseBeforeManifestIsNotABackup() {
        val zip = File(dir, "order.zip")
        ZipOutputStream(zip.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("fit.db")); z.write(payload); z.closeEntry()
            z.putNextEntry(ZipEntry("manifest.json"))
            z.write(BackupManifest(schemaVersion = 1, appVersion = "x", createdUtc = "t", dbBytes = 1, dbSha256 = "00").toJson().toByteArray())
            z.closeEntry()
        }
        assertEquals(BackupArchive.Extracted.NotABackup, BackupArchive.extract(zip, File(dir, "out.db")))
    }
}
