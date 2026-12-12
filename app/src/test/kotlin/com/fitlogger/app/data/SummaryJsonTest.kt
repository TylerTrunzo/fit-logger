package com.fitlogger.app.data

import com.fitlogger.obd.record.TripSummarizer
import com.fitlogger.obd.record.TripSummary
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SummaryJsonTest {
    @Test fun versionDefaultsToOneWhenMissing() {
        assertEquals(1, SummaryJson.version("""{"numbers":{"a":1.0},"texts":{}}"""))
        assertEquals(1, SummaryJson.version("not json"))
    }

    @Test fun encodeWritesCurrentVersion() {
        val json = SummaryJson.encode(TripSummary(linkedMapOf("a" to 1.0), linkedMapOf("flags" to null)))
        assertEquals(TripSummarizer.VERSION, SummaryJson.version(json))
        assertEquals(1.0, SummaryJson.decode(json).numbers["a"])
    }
}
