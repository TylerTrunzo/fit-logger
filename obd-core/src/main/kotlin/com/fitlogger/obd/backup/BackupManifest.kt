package com.fitlogger.obd.backup

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * `manifest.json` of a backup zip. [dbBytes] is the exact length of the zip's `fit.db` entry and [dbSha256] the
 * lowercase hex SHA-256 of those bytes. [schemaVersion] is the Room schema version of that database;
 * [createdUtc] is ISO-8601 UTC (`2026-11-22T10:15:30Z`).
 */
@Serializable
data class BackupManifest(
    val formatVersion: Int = 1,
    val schemaVersion: Int,
    val appVersion: String,
    val createdUtc: String,
    val dbBytes: Long,
    val dbSha256: String,
) {
    fun toJson(): String = json.encodeToString(serializer(), this)

    companion object {
        /** The only backup layout this app reads and writes. */
        const val FORMAT_VERSION = 1

        private val json = Json { prettyPrint = true; ignoreUnknownKeys = true; encodeDefaults = true }

        /** The manifest in [text], or null when it is not a complete manifest. */
        fun parse(text: String): BackupManifest? = try {
            json.decodeFromString(serializer(), text)
        } catch (e: SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }
}

/** Whether a backup may be restored; anything but [Ok] refuses it before the current database is touched. */
sealed interface BackupVerdict {
    data object Ok : BackupVerdict
    /** Not a Fit Logger backup, or a layout this version does not know. */
    data object UnknownFormat : BackupVerdict
    /** Made by a newer app whose database this version cannot open. */
    data class NewerSchema(val backup: Int, val current: Int) : BackupVerdict
    /** The database has the expected length but not the expected content. */
    data object BadChecksum : BackupVerdict
    /** The database is shorter or longer than the manifest says. */
    data object Truncated : BackupVerdict
}

object BackupCheck {
    /**
     * Whether a restore compares Room's identity hash of the backup with the current database's: only for the same
     * schema version. An older backup has a different hash by design and is migrated when it is opened.
     */
    fun compareIdentityHash(backupSchema: Int, currentSchema: Int): Boolean = backupSchema == currentSchema

    /**
     * Checks a backup's manifest against what was actually read from its `fit.db`. Order: format, schema, size
     * (before the checksum, so a cut-off file reads as truncated), checksum.
     */
    fun validate(m: BackupManifest, actualBytes: Long, actualSha256: String, currentSchema: Int): BackupVerdict = when {
        m.formatVersion != BackupManifest.FORMAT_VERSION || m.schemaVersion < 1 -> BackupVerdict.UnknownFormat
        m.schemaVersion > currentSchema -> BackupVerdict.NewerSchema(m.schemaVersion, currentSchema)
        actualBytes != m.dbBytes -> BackupVerdict.Truncated
        !actualSha256.equals(m.dbSha256, ignoreCase = true) -> BackupVerdict.BadChecksum
        else -> BackupVerdict.Ok
    }
}

/** Reads and writes the backup zip: `manifest.json` + `fit.db`. Pure JVM (no Android), so it is tested here. */
object BackupArchive {
    const val MANIFEST_ENTRY = "manifest.json"
    const val DB_ENTRY = "fit.db"
    private const val MAX_MANIFEST_BYTES = 64 * 1024

    /** Length and lowercase hex SHA-256 of [file]. */
    fun measure(file: File): Pair<Long, String> = file.inputStream().use { hashCopy(it, null) }

    /** Writes [manifest] and the bytes of [db] (which must match the manifest) as a backup zip to [out]. Does not close [out]. */
    fun write(out: OutputStream, manifest: BackupManifest, db: File) {
        val zip = ZipOutputStream(out)
        zip.putNextEntry(ZipEntry(MANIFEST_ENTRY))
        zip.write(manifest.toJson().toByteArray(Charsets.UTF_8))
        zip.closeEntry()
        zip.putNextEntry(ZipEntry(DB_ENTRY))
        db.inputStream().use { it.copyTo(zip, 64 * 1024) }
        zip.closeEntry()
        zip.finish()
        zip.flush()
    }

    /** What [extract] found. */
    sealed interface Extracted {
        /** `fit.db` was written to the destination; [bytes] and [sha256] are measured from what was written. */
        data class Found(val manifest: BackupManifest, val bytes: Long, val sha256: String) : Extracted
        /** Not a zip, or no readable manifest / database entry. */
        data object NotABackup : Extracted
    }

    /**
     * Reads the backup zip [zip] as a stream, parses its manifest and copies its `fit.db` to [dbOut] while hashing it.
     * Streaming (not the central directory) so a cut-off file still yields its manifest and the bytes that are there:
     * the caller's [BackupCheck] then reports it as truncated. A zip with a duplicated entry, or with `fit.db` before a
     * readable manifest, is refused. At most `dbBytes + 1` bytes are written (more reads as truncated / too big).
     * [dbOut] may exist (partly written) whatever this returns. Throws [IOException] only when writing [dbOut] fails.
     */
    fun extract(zip: File, dbOut: File): Extracted {
        var manifestText: String? = null
        var db: Pair<Long, String>? = null
        ZipInputStream(zip.inputStream().buffered(64 * 1024)).use { zin ->
            dbOut.outputStream().use { out ->
                while (true) {
                    val entry = try {
                        zin.nextEntry
                    } catch (e: IOException) {
                        null // damaged or cut off after the entries we have
                    } ?: break
                    when (entry.name) {
                        MANIFEST_ENTRY -> {
                            if (manifestText != null) return Extracted.NotABackup
                            manifestText = try {
                                readLimited(zin, MAX_MANIFEST_BYTES)
                            } catch (e: IOException) {
                                null
                            } ?: return Extracted.NotABackup
                        }
                        DB_ENTRY -> {
                            if (db != null) return Extracted.NotABackup
                            // This app writes the manifest first; its size bounds the copy (one byte past it is
                            // enough for the check to call the file too big), so a hostile entry cannot fill the disk.
                            val m = manifestText?.let { BackupManifest.parse(it) } ?: return Extracted.NotABackup
                            db = hashCopy(zin, out, tolerateInputEnd = true, maxBytes = m.dbBytes.coerceAtLeast(0) + 1)
                        }
                    }
                }
            }
        }
        val manifest = manifestText?.let { BackupManifest.parse(it) } ?: return Extracted.NotABackup
        val (bytes, sha) = db ?: return Extracted.NotABackup
        return Extracted.Found(manifest, bytes, sha)
    }

    private fun readLimited(input: InputStream, limit: Int): String? {
        val bytes = input.readNBytes(limit + 1)
        return if (bytes.size > limit) null else bytes.toString(Charsets.UTF_8)
    }

    /**
     * Copies [input] to [out] (when given) while hashing. With [tolerateInputEnd] a read failure (a cut-off or damaged
     * stream) ends the copy and the bytes so far are measured; a write failure always propagates. Stops after [maxBytes].
     */
    private fun hashCopy(
        input: InputStream,
        out: OutputStream?,
        tolerateInputEnd: Boolean = false,
        maxBytes: Long = Long.MAX_VALUE,
    ): Pair<Long, String> {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (total < maxBytes) {
            val n = try {
                input.read(buf, 0, minOf(buf.size.toLong(), maxBytes - total).toInt())
            } catch (e: IOException) {
                if (tolerateInputEnd) -1 else throw e
            }
            if (n < 0) break
            md.update(buf, 0, n)
            out?.write(buf, 0, n)
            total += n
        }
        out?.flush()
        return total to md.digest().joinToString("") { "%02x".format(it) }
    }
}
