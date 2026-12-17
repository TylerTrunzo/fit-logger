package com.fitlogger.app.data

import com.fitlogger.obd.backup.BackupCheck
import com.fitlogger.obd.backup.BackupManifest
import com.fitlogger.obd.backup.BackupVerdict
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The exported Room schemas prove the 2 -> 3 migration is additive: every v2 table is unchanged except `scan_run`,
 * which only gains the nullable `kind` column; no table appears or disappears.
 */
class SchemaV3Test {
    private fun schema(version: Int): JsonObject {
        val file = File("schemas/com.fitlogger.app.data.FitDatabase/$version.json")
        assertTrue(file.exists(), "missing ${file.path}")
        return Json.parseToJsonElement(file.readText()).jsonObject["database"]!!.jsonObject
    }

    private fun entities(db: JsonObject): Map<String, JsonObject> =
        (db["entities"] as JsonArray).map { it.jsonObject }.associateBy { it["tableName"]!!.jsonPrimitive.content }

    @Test
    fun v2TablesUnchangedExceptScanRunKind() {
        assertTrue(FitDatabase.SCHEMA_VERSION >= 3)
        val v2 = schema(2)
        val v3 = schema(3)
        assertEquals(3, v3["version"]!!.jsonPrimitive.content.toInt())
        val old = entities(v2)
        val new = entities(v3)
        assertEquals(old.keys, new.keys, "no table added or removed")
        for ((name, entity) in old) {
            if (name == "scan_run") continue
            val same = new.getValue(name)
            assertEquals(entity["createSql"], same["createSql"], "createSql of $name")
            assertEquals(entity["fields"], same["fields"], "fields of $name")
            assertEquals(entity["primaryKey"], same["primaryKey"], "primaryKey of $name")
            assertEquals(entity["indices"], same["indices"], "indices of $name")
            assertEquals(entity["foreignKeys"], same["foreignKeys"], "foreignKeys of $name")
        }

        val run2 = old.getValue("scan_run")
        val run3 = new.getValue("scan_run")
        val fields2 = run2["fields"]!!.jsonArray.map { it.jsonObject }
        val fields3 = run3["fields"]!!.jsonArray.map { it.jsonObject }
        // the v2 columns are untouched, in order; the one new column comes last
        assertEquals(fields2, fields3.dropLast(1))
        val kind = fields3.last()
        assertEquals("kind", kind["columnName"]!!.jsonPrimitive.content)
        assertEquals("TEXT", kind["affinity"]!!.jsonPrimitive.content)
        assertEquals(false, kind["notNull"]?.jsonPrimitive?.content?.toBoolean() ?: false, "kind is nullable: v0.3.0 runs keep null")
        assertEquals(null, kind["defaultValue"], "no default: an existing run stays null (= standard)")
        assertEquals(run2["primaryKey"], run3["primaryKey"])
        assertEquals(run2["indices"], run3["indices"])
        assertEquals(
            run2["createSql"]!!.jsonPrimitive.content.removeSuffix(")") + ", `kind` TEXT)",
            run3["createSql"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun olderBackupsAcceptedAndMigratedOnOpen() {
        // A v0.3.0 (schema 2) or v0.2 (schema 1) backup passes the restore check and skips the identity-hash
        // comparison: Room runs the committed auto-migrations when the restored file is opened.
        for (schema in 1 until FitDatabase.SCHEMA_VERSION) {
            val m = BackupManifest(schemaVersion = schema, appVersion = "0.3.0", createdUtc = "2026-11-22T10:15:30Z", dbBytes = 10, dbSha256 = "a".repeat(64))
            assertEquals(BackupVerdict.Ok, BackupCheck.validate(m, 10, "a".repeat(64), FitDatabase.SCHEMA_VERSION), "schema $schema")
            assertEquals(false, BackupCheck.compareIdentityHash(schema, FitDatabase.SCHEMA_VERSION), "schema $schema")
        }
    }
}
