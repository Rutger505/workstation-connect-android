// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect

import com.rutger.workstationconnect.BatterySaverLogic.Decision
import com.rutger.workstationconnect.BatterySaverLogic.Warning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BatterySaverLogicTest {
    private fun input(level: Int, plugged: Boolean = false, powerSave: Boolean = false, inUse: Boolean = true) =
        BatterySaverLogic.Input(level, plugged, powerSave, trigger = 20, inUse = inUse)

    private fun show(d: Decision) = d as Decision.Show

    @Test
    fun warnsOnceAtTriggerPlusMargin() {
        val l = BatterySaverLogic()
        assertEquals(Decision.None, l.update(input(26)))
        assertEquals(Warning.LOW_BATTERY, show(l.update(input(25))).warning)
        assertTrue(show(BatterySaverLogic().update(input(25))).alert)
        assertEquals(Decision.None, l.update(input(24)))
        assertEquals(Decision.None, l.update(input(22)))
    }

    @Test
    fun asksForActionAtTriggerPlusOne() {
        val l = BatterySaverLogic()
        l.update(input(25))
        val d = show(l.update(input(21)))
        assertEquals(Warning.ACT_NOW, d.warning)
        assertTrue(d.alert)
        assertEquals(Decision.None, l.update(input(20)))
        assertEquals(Warning.SAVER_ON, show(l.update(input(20, powerSave = true))).warning)
        // Saver off while still low: back to ACT_NOW without alert
        assertEquals(false, show(l.update(input(20))).alert)
        assertEquals(Warning.ACT_NOW, l.shown)
        // Climbing back between the two thresholds downgrades silently
        assertEquals(false, show(l.update(input(23))).alert)
        assertEquals(Warning.LOW_BATTERY, l.shown)
    }

    @Test
    fun saverOnEscalatesWithAlert() {
        val l = BatterySaverLogic()
        l.update(input(24))
        val d = show(l.update(input(20, powerSave = true)))
        assertEquals(Warning.SAVER_ON, d.warning)
        assertTrue(d.alert)
        assertEquals(Decision.None, l.update(input(19, powerSave = true)))
    }

    @Test
    fun saverOnAtHighLevelWarns() {
        assertEquals(Warning.SAVER_ON, show(BatterySaverLogic().update(input(80, powerSave = true))).warning)
    }

    @Test
    fun saverOffWhileLowDowngradesWithoutAlert() {
        val l = BatterySaverLogic()
        l.update(input(23, powerSave = true))
        val d = show(l.update(input(23)))
        assertEquals(Warning.LOW_BATTERY, d.warning)
        assertEquals(false, d.alert)
    }

    @Test
    fun chargingClearsAndRearms() {
        val l = BatterySaverLogic()
        l.update(input(24))
        assertTrue(l.update(input(24, plugged = true)) is Decision.Clear)
        assertNull(l.shown)
        assertEquals(Decision.None, l.update(input(24, plugged = true)))
        assertTrue(show(l.update(input(24))).alert)
    }

    @Test
    fun levelAboveThresholdClears() {
        val l = BatterySaverLogic()
        l.update(input(25))
        assertTrue(l.update(input(26)) is Decision.Clear)
    }

    @Test
    fun notInUseSkipsNewWarningButKeepsVisibleOne() {
        val l = BatterySaverLogic()
        assertTrue(l.update(input(24, inUse = false)) is Decision.Skip)
        assertNull(l.shown)
        assertTrue(show(l.update(input(24))).alert) // laptop connects
        assertEquals(Decision.None, l.update(input(24, inUse = false))) // link flaps: no clear, no re-alert
        assertEquals(Decision.None, l.update(input(24)))
        assertTrue(l.update(input(24, powerSave = true, inUse = false)) is Decision.Skip) // no escalation while unused
        assertEquals(Warning.LOW_BATTERY, l.shown)
    }

    @Test
    fun unknownLevelDoesNothing() {
        assertEquals(Decision.None, BatterySaverLogic().update(input(-1)))
        assertEquals(Warning.SAVER_ON, show(BatterySaverLogic().update(input(-1, powerSave = true))).warning)
    }

    @Test
    fun resetForgetsShown() {
        val l = BatterySaverLogic()
        l.update(input(24))
        l.reset()
        assertTrue(show(l.update(input(24))).alert)
    }

    @Test
    fun triggerUsesPercentageSettingElseFallback() {
        assertEquals(15, BatterySaverLogic.trigger(15, 0))
        assertEquals(15, BatterySaverLogic.trigger(15, null))
        assertEquals(BatterySaverLogic.FALLBACK_TRIGGER, BatterySaverLogic.trigger(0, 0)) // schedule off
        assertEquals(BatterySaverLogic.FALLBACK_TRIGGER, BatterySaverLogic.trigger(15, 1)) // dynamic schedule
        assertEquals(BatterySaverLogic.FALLBACK_TRIGGER, BatterySaverLogic.trigger(null, null)) // unreadable
        assertEquals(BatterySaverLogic.FALLBACK_TRIGGER, BatterySaverLogic.trigger(150, 0))
    }

    @Test
    fun textsMentionTailscaleOnlyWhenInstalled() {
        for (w in Warning.entries) {
            val (title, with) = BatterySaverLogic.texts(w, 20, tailscale = true)
            val (title2, without) = BatterySaverLogic.texts(w, 20, tailscale = false)
            assertEquals(title, title2)
            assertTrue(w.name, with.contains("Tailscale"))
            assertFalse(w.name, with.contains("essentiële"))
            assertFalse(w.name, without.contains("Tailscale"))
            assertTrue(w.name, with.startsWith(without))
        }
        assertTrue(BatterySaverLogic.texts(Warning.LOW_BATTERY, 15, false).first.contains("15%"))
    }
}
