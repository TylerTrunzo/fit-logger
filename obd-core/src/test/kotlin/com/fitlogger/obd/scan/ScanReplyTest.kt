package com.fitlogger.obd.scan

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ScanReplyTest {
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun positive() {
        assertEquals(ScanOutcome.Positive, ScanReply.classify(0x22, b(0x62, 0xF1, 0x90, 0x41)))
        assertEquals(ScanOutcome.Positive, ScanReply.classify(0x19, b(0x59, 0x01)))
    }

    @Test
    fun negativeKinds() {
        assertEquals(ScanOutcome.Negative(0x31), ScanReply.classify(0x22, b(0x7F, 0x22, 0x31)))
        assertEquals(ScanOutcome.Negative(0x22), ScanReply.classify(0x22, b(0x7F, 0x22, 0x22)))
        assertEquals(ScanOutcome.Pending, ScanReply.classify(0x22, b(0x7F, 0x22, 0x78)))
        assertEquals(ScanOutcome.Busy, ScanReply.classify(0x22, b(0x7F, 0x22, 0x21)))
    }

    @Test
    fun noReplyAndMalformed() {
        assertEquals(ScanOutcome.NoReply, ScanReply.classify(0x22, null))
        assertEquals(ScanOutcome.NoReply, ScanReply.classify(0x22, ByteArray(0)))
        assertEquals(ScanOutcome.AdapterError, ScanReply.classify(0x22, b(0x7F, 0x22)))
        assertEquals(ScanOutcome.AdapterError, ScanReply.classify(0x22, b(0x7F, 0x19, 0x31)))
        assertEquals(ScanOutcome.AdapterError, ScanReply.classify(0x22, b(0x41, 0x00)))
    }
}
