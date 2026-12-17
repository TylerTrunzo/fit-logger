package com.fitlogger.app.honda

import com.fitlogger.obd.honda.BlockClass
import com.fitlogger.obd.honda.BlockId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class BlockClassJsonTest {
    private val rpm = BlockId("0E", 0x2610)
    private val vsa = BlockId("28", 0x4000)

    @Test
    fun roundTrip() {
        val m = mapOf(rpm to BlockClass.MOVING, vsa to BlockClass.STEADY)
        assertEquals("""{"0E:2610":"MOVING","28:4000":"STEADY"}""", encodeClasses(m))
        assertEquals(m, decodeClasses(encodeClasses(m)))
        assertEquals(emptyMap<BlockId, BlockClass>(), decodeClasses(encodeClasses(emptyMap())))
    }

    @Test
    fun malformedIgnored() {
        assertEquals(emptyMap<BlockId, BlockClass>(), decodeClasses(null))
        assertEquals(emptyMap<BlockId, BlockClass>(), decodeClasses("not json"))
        assertEquals(
            mapOf(rpm to BlockClass.MOVING),
            decodeClasses("""{"0E:2610":"MOVING","0E:2611":"BOGUS","zz":"STEADY","0E:xyz1":"STEADY","0E:2612":5}"""),
        )
    }

    @Test
    fun unknownBlockDropped() {
        // Not in the catalog (and a locked one): never remembered, so never requested.
        assertEquals(
            mapOf(rpm to BlockClass.STEADY),
            decodeClasses("""{"0E:2610":"STEADY","0E:9999":"MOVING","0E:2682":"MOVING","77:2610":"MOVING"}"""),
        )
    }

    @Test
    fun rareRoundTripsAndUnknownClassNamesDropped() {
        val m = mapOf(rpm to BlockClass.RARE, vsa to BlockClass.MOVING)
        assertEquals("""{"0E:2610":"RARE","28:4000":"MOVING"}""", encodeClasses(m))
        assertEquals(m, decodeClasses(encodeClasses(m)))
        // A class name from another version is dropped, the rest kept.
        assertEquals(mapOf(vsa to BlockClass.RARE), decodeClasses("""{"0E:2610":"SELDOM","28:4000":"RARE"}"""))
    }
}
