package com.fitlogger.obd.pids

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

private fun hex(s: String): ByteArray =
    ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

class DtcTest {
    @Test fun noDtcs() = assertEquals(emptyList<String>(), decodeDtcs(hex("4300")))
    @Test fun twoDtcs() = assertEquals(listOf("P0301", "U0100"), decodeDtcs(hex("43020301C100")))
    @Test fun zeroPaddingSkipped() = assertEquals(listOf("P0301"), decodeDtcs(hex("430203010000")))
    @Test fun pendingAndPermanentModes() {
        assertEquals(listOf("P0420"), decodeDtcs(hex("47010420")))
        assertEquals(listOf("C0035"), decodeDtcs(hex("4A014035")))
    }
    @Test fun bodyCode() = assertEquals(listOf("B1234"), decodeDtcs(hex("43019234")))
    @Test fun truncatedIsNull() = assertNull(decodeDtcs(hex("430203")))
    @Test fun wrongModeIsNull() = assertNull(decodeDtcs(hex("41020301")))
    @Test fun emptyIsNull() = assertNull(decodeDtcs(ByteArray(0)))
}
