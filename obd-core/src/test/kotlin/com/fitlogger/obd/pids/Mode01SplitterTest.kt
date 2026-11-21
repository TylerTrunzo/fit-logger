package com.fitlogger.obd.pids

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

private fun hex(s: String): ByteArray =
    ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

class Mode01SplitterTest {
    @Test fun realFitReplyWithOneBytePid55() {
        val lengths = mapOf(0x47 to 1, 0x49 to 1, 0x4A to 1, 0x51 to 1, 0x55 to 1, 0x56 to 1)
        val m = splitMode01(hex("41475149334A195101557E5680"), lengths)!!
        assertArrayEquals(hex("7E"), m[0x55]); assertArrayEquals(hex("80"), m[0x56])
        assertArrayEquals(hex("51"), m[0x47]); assertArrayEquals(hex("01"), m[0x51])
    }
    @Test fun wrongLengthIsMisaligned() = assertNull(splitMode01(hex("41475149334A195101557E5680"), mapOf(0x47 to 1, 0x49 to 1, 0x4A to 1, 0x51 to 1, 0x55 to 2, 0x56 to 2)))
    @Test fun trailingBytesAreMisaligned() = assertNull(splitMode01(hex("410C0C84FF"), mapOf(0x0C to 2)))
    @Test fun unknownLengthIsNull() = assertNull(splitMode01(hex("410C0C84"), emptyMap()))
    @Test fun notA41ReplyIsNull() = assertNull(splitMode01(hex("7F0112"), mapOf(0x0C to 2)))
    @Test fun learnFromSingle() = assertEquals(2, learnLength(hex("410C0C84")))
    @Test fun learnFromNon41IsNull() = assertNull(learnLength(hex("7F0112")))
}
