package com.fitlogger.obd.honda

import com.fitlogger.obd.CommandGuard
import com.fitlogger.obd.GuardProfile.TRIP
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HondaBlocksTest {
    @Test
    fun counts() {
        assertEquals(83, HondaBlocks.data.count { it.module == HondaBlocks.ENGINE })
        assertEquals(23, HondaBlocks.data.count { it.module == HondaBlocks.VSA })
        assertEquals(13, HondaBlocks.identification.size)
        assertEquals(4, HondaBlocks.locked.size)
        assertEquals(106, HondaBlocks.data.size)
    }

    @Test
    fun noLockedInData() {
        val all = HondaBlocks.data + HondaBlocks.identification
        assertTrue(all.none { it in HondaBlocks.locked })
    }

    @Test
    fun everyCatalogCommandPassesTripGuard() {
        (HondaBlocks.data + HondaBlocks.identification).forEach {
            assertTrue(CommandGuard.allowed(HondaBlocks.command(it), TRIP), HondaBlocks.command(it))
        }
    }

    @Test
    fun noDuplicates() {
        assertEquals(HondaBlocks.data.size, HondaBlocks.data.toSet().size)
        assertEquals(HondaBlocks.identification.size, HondaBlocks.identification.toSet().size)
    }

    @Test
    fun headersAndCommandFormat() {
        assertEquals(0x18DAF10E, HondaBlocks.responseHeader("0E"))
        assertEquals(0x18DAF128, HondaBlocks.responseHeader("28"))
        assertEquals("222610", HondaBlocks.command(BlockId("0E", 0x2610)))
        assertEquals("2200AB", HondaBlocks.command(BlockId("28", 0x00AB)))
    }

    @Test
    fun clusterAndOdometer() {
        assertEquals(0x18DAF160, HondaBlocks.responseHeader("60"))
        assertEquals(BlockId("60", 0x7022), HondaBlocks.ODOMETER)
        assertTrue(HondaBlocks.ODOMETER !in HondaBlocks.data)
    }

    @Test
    fun neverChangedAndPriorityAreCatalogBlocks() {
        assertEquals(43, HondaBlocks.neverChanged.size)
        assertTrue(HondaBlocks.neverChanged.all { it in HondaBlocks.data })
        assertTrue(HondaBlocks.priority.all { it in HondaBlocks.data })
    }
}
