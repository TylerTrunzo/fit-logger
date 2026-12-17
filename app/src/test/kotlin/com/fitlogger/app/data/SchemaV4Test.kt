package com.fitlogger.app.data

import com.fitlogger.obd.backup.BackupCheck
import com.fitlogger.obd.backup.BackupManifest
import com.fitlogger.obd.backup.BackupVerdict
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The exported schemas prove 3 -> 4 is additive: every v3 table is unchanged and only `fuel_up` appears. */
class SchemaV4Test {
    private fun schema(version: Int): JsonObject {
        val file = File("schemas/com.fitlogger.app.data.FitDatabase/$version.json")
        assertTrue(file.exists(), "missing ${file.path}")
        return Json.parseToJsonElement(file.readText()).jsonObject["database"]!!.jsonObject
    }

    private fun entities(db: JsonObject): Map<String, JsonObject> =
        (db["entities"] as JsonArray).map { it.jsonObject }.associateBy { it["tableName"]!!.jsonPrimitive.content }

    @Test
    fun v3TablesUnchangedAndFuelUpAdded() {
        assertEquals(4, FitDatabase.SCHEMA_VERSION)
        val v3 = schema(3)
        val v4 = schema(4)
        assertEquals(4, v4["version"]!!.jsonPrimitive.content.toInt())
        val old = entities(v3)
        val new = entities(v4)
        assertEquals(old.keys + "fuel_up", new.keys)
        for ((name, entity) in old) {
            assertEquals(entity, new.getValue(name), "table $name unchanged")
        }
        val cols = (new.getValue("fuel_up")["fields"] as JsonArray).map { it.jsonObject["columnName"]!!.jsonPrimitive.content }
        assertEquals(
            listOf("id", "tMs", "utcOffsetMin", "litres", "totalPrice", "full", "odometerKm", "odometerSource", "note"),
            cols,
        )
    }

    @Test
    fun backupFromVersion3AndOlderStillRestores() {
        for (schema in 1 until FitDatabase.SCHEMA_VERSION) {
            val m = BackupManifest(schemaVersion = schema, appVersion = "0.4.0", createdUtc = "2026-11-22T10:15:30Z", dbBytes = 10, dbSha256 = "a".repeat(64))
            assertEquals(BackupVerdict.Ok, BackupCheck.validate(m, 10, "a".repeat(64), FitDatabase.SCHEMA_VERSION), "schema $schema")
            assertEquals(false, BackupCheck.compareIdentityHash(schema, FitDatabase.SCHEMA_VERSION), "schema $schema")
        }
    }
}
