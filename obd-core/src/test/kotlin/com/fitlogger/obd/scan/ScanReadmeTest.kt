package com.fitlogger.obd.scan

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ScanReadmeTest {
    @Test
    fun vinFromMultiFrameEngineReply() {
        val raw = "18DAF10E101462F1904A484D\r18DAF10E21474B354835354B\r18DAF10E2258303030303031\r\r>"
        assertEquals("JHMGK5H55KX000001", ScanReadme.vin(raw))
    }

    @Test
    fun noVinFromNegativeOrOtherModuleOrShortReply() {
        assertNull(ScanReadme.vin("18DAF10E037F2211"))
        assertNull(ScanReadme.vin("18DAF128101462F1904A484D\r18DAF12821474B354835354B\r18DAF1282258303030303031"))
        assertNull(ScanReadme.vin("NO DATA"))
        assertNull(ScanReadme.vin("18DAF10E0762F190334A48"))
    }

    // Synthetic VIN, Honda layout: 62 F1 90, a length byte (0x11), 17 VIN characters, 3 zero bytes, 55 padding.
    @Test
    fun vinWithLengthByte() {
        val raw = "18DAF10E101862F190113148\r18DAF10E2147544553543030\r18DAF10E2230303030303030\r18DAF10E2331000000555555\r\r>"
        assertEquals("1HGTEST0000000001", ScanReadme.vin(raw))
    }

    @Test
    fun vinWithoutLengthByteStillWorks() {
        val raw = "18DAF10E101462F190314847\r18DAF10E2154455354303030\r18DAF10E2230303030303031\r\r>"
        assertEquals("1HGTEST0000000001", ScanReadme.vin(raw))
    }
}
