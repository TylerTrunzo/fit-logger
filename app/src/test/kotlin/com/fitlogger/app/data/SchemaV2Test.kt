package com.fitlogger.app.data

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

/** The exported Room schemas prove the 1 -> 2 migration is additive: no v1 table changes, only new ones appear. */
class SchemaV2Test {
    private fun schema(version: Int): JsonObject {
        val file = File("schemas/com.fitlogger.app.data.FitDatabase/$version.json")
        assertTrue(file.exists(), "missing ${file.path}")
        return Json.parseToJsonElement(file.readText()).jsonObject["database"]!!.jsonObject
    }

    private fun entities(db: JsonObject): Map<String, JsonObject> =
        (db["entities"] as JsonArray).map { it.jsonObject }.associateBy { it["tableName"]!!.jsonPrimitive.content }

    @Test
    fun v1TablesUnchangedInV2() {
        val v1 = schema(1)
        val v2 = schema(2)
        assertEquals(2, v2["version"]!!.jsonPrimitive.content.toInt())
        val old = entities(v1)
        val new = entities(v2)
        for ((name, entity) in old) {
            val same = new[name] ?: error("v1 table $name is gone in v2")
            assertEquals(entity["createSql"], same["createSql"], "createSql of $name")
            assertEquals(entity["fields"], same["fields"], "fields of $name")
            assertEquals(entity["primaryKey"], same["primaryKey"], "primaryKey of $name")
            assertEquals(entity["indices"], same["indices"], "indices of $name")
        }
        assertEquals(
            setOf("warning", "trip_weather", "trip_tag", "trip_note", "scan_run", "scan_reply"),
            new.keys - old.keys,
        )
        assertEquals(old.size + 6, new.size)
    }
}
