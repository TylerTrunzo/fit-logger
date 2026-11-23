package com.fitlogger.app.ui

import com.fitlogger.app.data.FakeTripStore
import com.fitlogger.app.data.WeatherEntity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class TripContextTest {
    @Test
    fun setTagsReplaces() {
        val store = FakeTripStore()
        store.setTags(1, setOf("commute", "highway"))
        store.setTags(1, setOf("A/C"))
        assertEquals(setOf("A/C"), store.tags(1))
        store.setTags(1, emptySet())
        assertEquals(emptySet<String>(), store.tags(1))
    }

    @Test
    fun unknownTagRejected() {
        val store = FakeTripStore()
        store.setTags(1, setOf("commute"))
        assertThrows(IllegalArgumentException::class.java) { store.setTags(1, setOf("highway", "made up")) }
        assertEquals(setOf("commute"), store.tags(1)) // a rejected call changes nothing
    }

    @Test
    fun blankNoteDeletes() {
        val store = FakeTripStore()
        store.setNote(1, "  rough idle at the lights ", 1_000)
        assertEquals("rough idle at the lights", store.note(1))
        store.setNote(1, "   \n", 2_000)
        assertNull(store.note(1))
    }

    @Test
    fun tagsJoinedForExport() {
        assertEquals("commute;highway", joinTags(setOf("highway", "commute")))
        assertEquals("", joinTags(emptySet()))
    }

    @Test
    fun weatherLines() {
        assertEquals("19.0 °C", weatherTemperature(19.04, imperial = false))
        assertEquals("66.2 °F", weatherTemperature(19.0, imperial = true))
    }

    private fun weatherRow(status: String, temperatureC: Double? = null) = WeatherEntity(
        tripId = 1, which = "start", provider = "Open-Meteo", api = "forecast", lat = null, lon = null, hourUtcMs = null,
        temperatureC = temperatureC, humidityPct = null, precipitationMm = null, weatherCode = null, fetchedMs = 0,
        status = status,
    )

    @Test
    fun weatherLineSaysWhyThereIsNoWeather() {
        assertEquals("Not fetched yet", weatherLine(null, imperial = false))
        assertEquals("No location", weatherLine(weatherRow("no_location"), imperial = false))
        assertEquals("Weather could not be fetched (will retry)", weatherLine(weatherRow("error"), imperial = false))
        assertEquals("19.0 °C", weatherLine(weatherRow("ok", temperatureC = 19.0), imperial = false))
    }
}

class TripRequestTest {
    private val ids = { x: Long -> x }

    @Test
    fun foundInLoadedListOpensWithoutReload() {
        var reloads = 0
        val r = resolveTripRequest(listOf(1L, 2L), 2L, ids) { reloads++; emptyList() }
        assertEquals(TripRequestResult.Open(2L, listOf(1L, 2L)), r)
        assertEquals(0, reloads)
    }

    @Test
    fun missingFromStaleListReloadsThenOpens() {
        val r = resolveTripRequest(listOf(1L), 3L, ids) { listOf(3L, 1L) }
        assertEquals(TripRequestResult.Open(3L, listOf(3L, 1L)), r)
    }

    @Test
    fun trulyMissingTripIsReported() {
        val r = resolveTripRequest(listOf(1L), 9L, ids) { listOf(1L) }
        assertEquals(TripRequestResult.Missing(listOf(1L)), r)
    }
}

class NoteDraftTest {
    @Test
    fun cleanDraftHasNothingToSave() {
        val d = NoteDraft("hello")
        assertNull(d.pending())
        d.edit("hello  ") // only whitespace differs
        assertNull(d.pending())
    }

    @Test
    fun editedDraftIsPendingUntilMarkedSaved() {
        val d = NoteDraft("")
        d.edit("rough idle")
        assertEquals("rough idle", d.pending())
        d.markSaved("rough idle")
        assertNull(d.pending())
    }

    @Test
    fun clearingASavedNotePendsADelete() {
        val d = NoteDraft("old")
        d.edit("")
        assertEquals("", d.pending())
    }

    @Test
    fun editDuringSaveStaysPending() {
        val d = NoteDraft("")
        d.edit("a")
        val inFlight = d.pending()!!
        d.edit("ab")
        d.markSaved(inFlight)
        assertEquals("ab", d.pending())
    }
}
