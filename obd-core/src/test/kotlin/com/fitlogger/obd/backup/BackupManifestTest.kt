package com.fitlogger.obd.backup

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class BackupManifestTest {
    private val sha = "a".repeat(64)
    private val manifest = BackupManifest(
        schemaVersion = 1,
        appVersion = "0.1.0",
        createdUtc = "2026-11-22T10:15:30Z",
        dbBytes = 4096,
        dbSha256 = sha,
    )

    @Test
    fun okWhenMatching() {
        assertEquals(BackupVerdict.Ok, BackupCheck.validate(manifest, 4096, sha, currentSchema = 1))
        // Hex case does not matter; an older schema is accepted (Room migrates it on open).
        assertEquals(BackupVerdict.Ok, BackupCheck.validate(manifest, 4096, sha.uppercase(), currentSchema = 3))
        // The manifest survives its JSON round trip.
        assertEquals(manifest, BackupManifest.parse(manifest.toJson()))
    }

    @Test
    fun olderSchemaBackupAccepted() {
        // A schema-1 backup into schema 2 passes validation; Room migrates it when it is opened.
        assertEquals(BackupVerdict.Ok, BackupCheck.validate(manifest, 4096, sha, currentSchema = 2))
    }

    @Test
    fun schema2BackupAccepted() {
        // A v0.3.0 backup (schema 2) into v0.4.0 (schema 3): accepted, no identity-hash comparison, migrated on open.
        val v2 = manifest.copy(schemaVersion = 2, appVersion = "0.3.0")
        assertEquals(BackupVerdict.Ok, BackupCheck.validate(v2, 4096, sha, currentSchema = 3))
        assertEquals(false, BackupCheck.compareIdentityHash(backupSchema = 2, currentSchema = 3))
        // and schema 1 still is
        assertEquals(BackupVerdict.Ok, BackupCheck.validate(manifest, 4096, sha, currentSchema = 3))
        assertEquals(false, BackupCheck.compareIdentityHash(backupSchema = 1, currentSchema = 3))
        assertEquals(BackupVerdict.NewerSchema(backup = 4, current = 3), BackupCheck.validate(manifest.copy(schemaVersion = 4), 4096, sha, currentSchema = 3))
    }

    @Test
    fun identityHashComparedOnlyForSameSchema() {
        // Different layouts of the same version would make Room refuse the file; an older schema is migrated instead.
        assertEquals(true, BackupCheck.compareIdentityHash(backupSchema = 2, currentSchema = 2))
        assertEquals(false, BackupCheck.compareIdentityHash(backupSchema = 1, currentSchema = 2))
    }

    @Test
    fun newerSchemaRefused() {
        val m = manifest.copy(schemaVersion = 2)
        assertEquals(BackupVerdict.NewerSchema(backup = 2, current = 1), BackupCheck.validate(m, 4096, sha, currentSchema = 1))
    }

    @Test
    fun badChecksumRefused() {
        assertEquals(BackupVerdict.BadChecksum, BackupCheck.validate(manifest, 4096, "b".repeat(64), currentSchema = 1))
    }

    @Test
    fun truncatedRefused() {
        // Size is checked before the checksum: a short file reports Truncated, not BadChecksum.
        assertEquals(BackupVerdict.Truncated, BackupCheck.validate(manifest, 4000, "b".repeat(64), currentSchema = 1))
        assertEquals(BackupVerdict.Truncated, BackupCheck.validate(manifest, 5000, sha, currentSchema = 1))
    }

    @Test
    fun unknownFormatRefused() {
        assertEquals(BackupVerdict.UnknownFormat, BackupCheck.validate(manifest.copy(formatVersion = 2), 4096, sha, currentSchema = 1))
        assertEquals(BackupVerdict.UnknownFormat, BackupCheck.validate(manifest.copy(formatVersion = 0), 4096, sha, currentSchema = 1))
        assertNull(BackupManifest.parse("not json"))
        assertNull(BackupManifest.parse("""{"formatVersion":1}"""))
    }
}
