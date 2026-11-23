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
}
