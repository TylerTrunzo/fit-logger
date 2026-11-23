package com.fitlogger.app.ui

import com.fitlogger.app.data.FakeTripStore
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
}
