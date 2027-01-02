package com.fitlogger.obd

import com.fitlogger.obd.GuardProfile.SCAN
import com.fitlogger.obd.GuardProfile.TRIP
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue

class CommandGuardTest {
    private fun words(s: String) = s.trim().split(Regex("\\s+"))

    private fun assertAllowed(profile: GuardProfile, cmds: List<String>) =
        cmds.forEach { assertTrue(CommandGuard.allowed(it, profile), "$profile should allow '$it'") }

    private fun assertRefused(profile: GuardProfile, cmds: List<String>) =
        cmds.forEach { assertFalse(CommandGuard.allowed(it, profile), "$profile should refuse '$it'") }

    @Test
    fun tripProfileAllowsTodaysCommands() {
        val today = words(
            """ATZ ATD ATE0 ATL0 ATS0 ATH1 ATAT0 ATAT1 ATAT2 ATSTFF ATST19 ATSP0 ATSP6 ATSP7 ATSP9 ATDPN ATSH7DF ATSH7E0
            ATSH7E1 ATSHDA0EF1 ATSHDA10F1 ATSHDB33F1 ATCS ATCSM1 ATRV ATI ATPPS ATMA STDI 0100 0120 01E0 010C
            010C0D0E0F1011 0101 0141 03 07 0A 0600 06E0 06A2 0900 09E0 0902""",
        )
        assertAllowed(TRIP, today)
        assertAllowed(TRIP, today.map { it.lowercase() })
        assertAllowed(TRIP, listOf("01 0c", "01 0C 0D", "AT SP 6", "at sh 7df"))
        assertAllowed(SCAN, today)
    }

    @Test
    fun tripProfileRefusesScanServices() =
        assertRefused(TRIP, words("21 2101 1902FF 1A90 2400 020C00"))

    @Test
    fun tripProfileAllowsSingleDidMode22() {
        assertAllowed(TRIP, words("222610 22F190"))
        assertRefused(TRIP, words("222610F190 2226 22 2E2610FF"))
    }

    @Test
    fun scanProfileAllowsShapes() = assertAllowed(
        SCAN,
        words("22F190 220000 2101 1A87 24F190 020C00 1902FF 190400123401 1918001234FF00 ATCRA18DAF10E ATCRA ATCRA7E8"),
    )

    @Test
    fun refusesForbiddenServices() {
        val forbidden = listOf(
            "10 03", "1003", "1101", "14FFFFFF", "2300", "2701", "2801", "2EF19000", "2F000000", "3101", "34", "35",
            "36", "37", "3B", "3D", "3E00", "8501", "8701", "04", "08", "05",
        )
        assertRefused(TRIP, forbidden)
        assertRefused(SCAN, forbidden)
    }

    @Test
    fun refusesBadShapes() {
        val bad = listOf(
            "22F190F187", "22F1", "2101FF", "1A", "24F1", "1982FF", "190400123401FF00", "02 0C", "0100112233445566",
            "03 00", "19", "1900FF", "0A00", "07FF", "0", "010", "01ZZ", "", " ",
        )
        assertRefused(SCAN, bad)
        assertRefused(TRIP, bad)
    }

    /**
     * One more hex digit after a Mode 01 or Mode 22 request is for the adapter, not the car: how many reply lines to
     * wait for (1 to F), so it can answer without its final wait. The request itself must still pass.
     */
    @Test
    fun allowsAReplyLineCountOnTripReadings() {
        val ok = listOf("010C1", "010C0D6611490B3", "2226119", "22 2611 F", "2240041")
        assertAllowed(TRIP, ok)
        assertAllowed(SCAN, ok)
        val bad = listOf(
            "010C0", "22261110", "031", "071", "0A1", "09021", "06011", "0100112233445566 1", "22F11", "041", "2E26111",
            "ATZ1", "010CG", "1A871", "0202001",
        )
        assertRefused(TRIP, bad)
        assertRefused(SCAN, bad)
    }

    @Test
    fun refusesAdapterTransmit() {
        val bad = listOf(
            "STPX h:7E0, d:1101", "STPXD:1101", "STPTO", "ATBI", "ATWS", "ATPP0CSV00", "AT SH 7DF1", "ATSH7DF1",
            "ATSH12", "ATSPA", "ATSP", "ATST", "ATSTFFF", "ATAT3", "ATCRA18DAF1", "ATCRAXXX", "ATMA1", "STDIX",
            "ATFOO", "AT", "ST", "ATZZ",
        )
        assertRefused(TRIP, bad)
        assertRefused(SCAN, bad)
    }

    @Test
    fun refusesUnsafeChars() {
        val bad = listOf("0100\r03", "01\n00", "ATZ\r", "0100\t", "01;00", "01\u0000")
        assertRefused(TRIP, bad)
        assertRefused(SCAN, bad)
    }
}
