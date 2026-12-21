package com.fitlogger.app.scan

import com.fitlogger.obd.scan.ScanKind
import com.fitlogger.obd.scan.ScanStatus
import com.fitlogger.obd.scan.ScanStep
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ScanServiceTextTest {
    @Test
    fun fullModuleScanTexts() {
        assertEquals("Full module scan", ScanService.kindText(ScanKind.MODULES_FULL))
        assertEquals(
            "Step 1 of 2: finding computers, module 30, 12 of 511",
            ScanService.progressText(ScanStatus.Progress(ScanStep.DISCOVER, "30", 12, 511), ScanKind.MODULES_FULL),
        )
        assertEquals(
            "module 28, 400 of 65536 identifiers",
            ScanService.progressText(ScanStatus.Progress(ScanStep.MODULES, "28", 400, 65536), ScanKind.MODULES_FULL),
        )
    }
}
