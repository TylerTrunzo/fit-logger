package com.fitlogger.obd

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SupportedPidsTest {
    @Test fun bitmap() {
        assertEquals(
            setOf(0x01, 0x03, 0x04, 0x05, 0x06, 0x07, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10, 0x11, 0x13, 0x15, 0x1C, 0x1F, 0x20),
            decodeSupportedBitmap(0x00, byteArrayOf(0xBE.toByte(), 0x3F, 0xA8.toByte(), 0x13)),
        )
    }

    @Test fun bitmapWithBase() {
        assertEquals(setOf(0x21, 0x40), decodeSupportedBitmap(0x20, byteArrayOf(0x80.toByte(), 0, 0, 1)))
    }
}
