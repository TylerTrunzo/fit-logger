package com.fitlogger.obd.pids

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

// Named differently from the parsed value type (Mode06Test in Mode06.kt) to avoid a same-package class clash.
class Mode06ParserTest {
    @Test fun parsesTwoTests() {
        val r = Mode06.parse("46A20B240005000000FF0C2400030000FFFF")!!
        assertEquals(2, r.size)
        assertEquals(Mode06Test(mid = 0xA2, tid = 0x0B, uasid = 0x24, value = 5, min = 0, max = 0xFF), r[0])
        assertEquals(Mode06Test(mid = 0xA2, tid = 0x0C, uasid = 0x24, value = 3, min = 0, max = 0xFFFF), r[1])
    }

    @Test fun rejectsBadLength() {
        assertNull(Mode06.parse("46A20B240005000000")) // 7 data bytes after MID
        assertNull(Mode06.parse("46A20B240005000000FF0C24"))
        assertNull(Mode06.parse("46"))
    }

    @Test fun rejectsNon46() {
        assertNull(Mode06.parse("43A20B240005000000FF"))
        assertNull(Mode06.parse("7F0612"))
    }
}
