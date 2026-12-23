// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect

import com.rutger.workstationconnect.ClipSendLogic.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipSendLogicTest {
    @Test
    fun detectsFileClips() {
        assertTrue(ClipSendLogic.isFileClip(hasText = false, hasUri = true, mimes = listOf("image/png")))
        assertTrue(ClipSendLogic.isFileClip(hasText = false, hasUri = true, mimes = emptyList()))
        assertFalse(ClipSendLogic.isFileClip(hasText = true, hasUri = false, mimes = listOf("text/plain")))
        assertFalse(ClipSendLogic.isFileClip(hasText = true, hasUri = true, mimes = listOf("image/png")))
        assertFalse(ClipSendLogic.isFileClip(hasText = false, hasUri = true, mimes = listOf("text/uri-list")))
    }

    @Test
    fun mapsImageMimes() {
        assertEquals("png", ClipSendLogic.extension("image/png"))
        assertEquals("jpg", ClipSendLogic.extension("IMAGE/JPEG"))
        assertEquals("webp", ClipSendLogic.extension("image/webp; charset=binary"))
        assertNull(ClipSendLogic.extension("application/pdf"))
        assertNull(ClipSendLogic.extension("image/*"))
        assertNull(ClipSendLogic.extension(null))
    }

    @Test
    fun limitsBluetoothMore() {
        assertEquals(ClipSendLogic.MAX_BYTES, ClipSendLogic.maxBytes(listOf(Links.Via.WIFI)))
        assertEquals(ClipSendLogic.MAX_BYTES_BLUETOOTH, ClipSendLogic.maxBytes(listOf(Links.Via.WIFI, Links.Via.BLUETOOTH)))
        assertEquals(Decision.Send("jpg"), ClipSendLogic.decide("image/jpeg", 56_000_000, ClipSendLogic.MAX_BYTES))
        assertEquals(Decision.Skip("too big"), ClipSendLogic.decide("image/jpeg", 56_000_000, ClipSendLogic.MAX_BYTES_BLUETOOTH))
    }

    @Test
    fun decides() {
        assertEquals(Decision.Send("png"), ClipSendLogic.decide("image/png", 1000))
        assertEquals(Decision.Send("jpg"), ClipSendLogic.decide("image/jpeg", -1))
        assertEquals(Decision.Send("png"), ClipSendLogic.decide("image/png", ClipSendLogic.MAX_BYTES))
        assertEquals(Decision.Skip("too big"), ClipSendLogic.decide("image/png", ClipSendLogic.MAX_BYTES + 1))
        assertEquals(Decision.Skip("unsupported mime"), ClipSendLogic.decide("video/mp4", 10))
        assertEquals(Decision.Skip("unsupported mime"), ClipSendLogic.decide(null, 10))
    }
}
