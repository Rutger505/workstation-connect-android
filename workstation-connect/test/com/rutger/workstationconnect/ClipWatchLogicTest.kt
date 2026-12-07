// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipWatchLogicTest {
    @Test
    fun commandKeepsUpstreamFilterPerSdk() {
        assertEquals(listOf("logcat", "-T", "1700000000.042", "ClipboardService:E", "*:S"), ClipWatchLogic.command(35, 1_700_000_000_042))
        assertEquals("E ClipboardService", ClipWatchLogic.command(36, 0)[3])
        assertEquals("0.000", ClipWatchLogic.command(36, 0)[2])
    }

    @Test
    fun matchesOnlyOurPackage() {
        val pkg = "com.rutger.workstationconnect"
        assertTrue(ClipWatchLogic.matches("E ClipboardService: Denying clipboard access to $pkg, application is not in focus", pkg))
        assertFalse(ClipWatchLogic.matches("E ClipboardService: Denying clipboard access to com.other.app", pkg))
    }

    @Test
    fun backoffDoublesToMaxAndResetsAfterHealthyRun() {
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L, 60_000L), (1..7).map(ClipWatchLogic::backoffMs))
        assertEquals(60_000L, ClipWatchLogic.backoffMs(100))
        assertEquals(4, ClipWatchLogic.nextAttempt(3, 1_000))
        assertEquals(1, ClipWatchLogic.nextAttempt(5, ClipWatchLogic.STABLE_MS))
    }

    @Test
    fun debounceDropsDuplicatesWithinWindow() {
        val d = ClipWatchLogic.Debounce(500)
        assertTrue(d.allow(0))
        assertFalse(d.allow(499))
        assertTrue(d.allow(500))
        assertFalse(d.allow(600))
        assertTrue(d.allow(1_000))
    }
}
