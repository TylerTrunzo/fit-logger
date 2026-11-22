package com.fitlogger.obd

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CanFramesTest {
    private fun hex(s: String): ByteArray =
        ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test fun singleFrame() {
        val m = reassemble(parseCanLines(listOf("7E804410C1AF8")))
        assertArrayEquals(hex("410C1AF8"), m[0x7E8])
    }

    @Test fun singleFrameIgnoresPadding() {
        val m = reassemble(parseCanLines(listOf("7E804410C1AF8AAAAAA")))
        assertArrayEquals(hex("410C1AF8"), m[0x7E8])
    }

    @Test fun lowercaseHexParses() {
        val m = reassemble(parseCanLines(listOf("7e804410c1af8")))
        assertArrayEquals(hex("410C1AF8"), m[0x7E8])
    }

    @Test fun multiFrameVin() {
        val lines = listOf("7E8101449020131484D", "7E82147424531363132", "7E82235313233343536")
        // payload: 49 02 01 + 17 VIN bytes = 20 bytes (0x014)
        val p = reassemble(parseCanLines(lines))[0x7E8]!!
        assertEquals(0x14, p.size)
        assertArrayEquals(hex("490201" + "31484D" + "47424531363132" + "35313233343536"), p)
    }

    @Test fun multiFrameTrailingPaddingIgnored() {
        // 9 bytes: FF carries 6, CF carries 3 + padding
        val lines = listOf("7E81009490201AABBCC", "7E821DDEEFF0000")
        assertArrayEquals(hex("490201AABBCCDDEEFF"), reassemble(parseCanLines(lines))[0x7E8])
    }

    @Test fun interleavedMultiFrameFromTwoEcus() {
        val lines = listOf(
            "7E8101449020131484D", // FF 7E8
            "7E904410C1AF8",       // SF 7E9
            "7E82147424531363132", // CF 7E8
            "7E82235313233343536", // CF 7E8
        )
        val m = reassemble(parseCanLines(lines))
        assertEquals(0x14, m[0x7E8]!!.size)
        assertArrayEquals(hex("410C1AF8"), m[0x7E9])
    }

    @Test fun ignoresGarbageLines() {
        val frames = parseCanLines(
            listOf("SEARCHING...", "7E8", "XYZ123", "7E80441A", "", "NO DATA", "7E8GG0102", "7E804410C1AF8"),
        )
        assertEquals(1, frames.size)
        assertEquals(0x7E8, frames[0].header)
        assertArrayEquals(hex("04410C1AF8"), frames[0].data)
    }

    @Test fun truncatedMultiFrameIsDropped() {
        val lines = listOf("7E8101449020131484D", "7E82147424531363132")
        assertFalse(reassemble(parseCanLines(lines)).containsKey(0x7E8))
    }

    @Test fun sequenceGapDropsMessage() {
        val lines = listOf("7E8101449020131484D", "7E82247424531363132", "7E82335313233343536")
        assertTrue(reassemble(parseCanLines(lines)).isEmpty())
    }

    @Test fun consecutiveFrameWithoutFirstFrameIsIgnored() {
        assertTrue(reassemble(parseCanLines(listOf("7E82147424531363132"))).isEmpty())
    }

    @Test fun twentyNineBitSingleFrame() {
        val m = reassemble(parseCanLines(listOf("18DAF110064100BE3FA813")))
        assertArrayEquals(hex("4100BE3FA813"), m[0x18DAF110])
    }

    @Test fun requestHeaderForBothWidths() {
        assertEquals("ATSH7E0", requestHeaderCommand(0x7E8))
        assertEquals("ATSHDA10F1", requestHeaderCommand(0x18DAF110))
        assertEquals("7E8", headerName(0x7E8))
        assertEquals("18DAF110", headerName(0x18DAF110))
    }

    @Test fun reassembleAllKeepsBothMessages() {
        val m = reassembleAll(parseCanLines(listOf("18DAF10E03410C1A", "18DAF10E03410D32")))
        val list = m[0x18DAF10E]!!
        assertEquals(2, list.size)
        assertArrayEquals(hex("410C1A"), list[0])
        assertArrayEquals(hex("410D32"), list[1])
    }
}
