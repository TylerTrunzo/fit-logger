package com.fitlogger.app.data

import com.fitlogger.obd.record.TripSummary
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** `{"numbers":{…},"texts":{…}}`, key order kept; absent values are JSON null. */
object SummaryJson {
    fun encode(s: TripSummary): String = buildJsonObject {
        put("numbers", JsonObject(s.numbers.mapValues { (_, v) -> v?.let(::JsonPrimitive) ?: JsonNull }))
        put("texts", JsonObject(s.texts.mapValues { (_, v) -> v?.let(::JsonPrimitive) ?: JsonNull }))
    }.toString()

    fun decode(json: String): TripSummary {
        val o = Json.parseToJsonElement(json).jsonObject
        val numbers = LinkedHashMap<String, Double?>()
        o["numbers"]?.jsonObject?.forEach { (k, v) -> numbers[k] = (v as? JsonPrimitive)?.doubleOrNull }
        val texts = LinkedHashMap<String, String?>()
        o["texts"]?.jsonObject?.forEach { (k, v) -> texts[k] = if (v is JsonNull) null else v.jsonPrimitive.content }
        return TripSummary(numbers, texts)
    }
}
