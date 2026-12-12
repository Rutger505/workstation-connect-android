// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class ProtoScreenReplyTest {
    @Test fun errorReplyStopsAfterStatus() {
        assertArrayEquals(byteArrayOf(0x81.toByte(), 9, 1), Proto.screenReply(9, Proto.SCREEN_NO_HELPER))
        assertArrayEquals(byteArrayOf(0x81.toByte(), 9, 2), Proto.screenReply(9, Proto.SCREEN_FAILED))
    }

    @Test fun okReply() {
        val key = ByteArray(32) { it.toByte() }
        val r = Proto.screenReply(200.toByte(), Proto.SCREEN_OK, 0xa1b2, 0x01020304, key, listOf(byteArrayOf(10, 0, 0, 1), byteArrayOf(100, 64, 0, 2)))
        assertEquals(3 + 2 + 4 + 32 + 1 + 8, r.size)
        assertArrayEquals(byteArrayOf(0x81.toByte(), 200.toByte(), 0, 0xa1.toByte(), 0xb2.toByte(), 1, 2, 3, 4), r.copyOfRange(0, 9))
        assertArrayEquals(key, r.copyOfRange(9, 41))
        assertArrayEquals(byteArrayOf(2, 10, 0, 0, 1, 100, 64, 0, 2), r.copyOfRange(41, 50))
        assert(r.size <= 255)
    }

    @Test fun okReplyCapsAddresses() {
        val r = Proto.screenReply(1, Proto.SCREEN_OK, 1, 0, ByteArray(32), List(12) { byteArrayOf(10, 0, 0, it.toByte()) })
        assertEquals(Proto.SCREEN_MAX_ADDRS.toByte(), r[41])
        assertEquals(42 + 4 * Proto.SCREEN_MAX_ADDRS, r.size)
    }

    @Test fun typedBitIsNoStateFlag() {
        val flags = listOf(Proto.FLAG_SHIZUKU, Proto.FLAG_HOTSPOT, Proto.FLAG_WANTED, Proto.FLAG_ERROR, Proto.FLAG_TAILSCALE_PAUSED)
        assert(flags.none { it and Proto.MSG_TYPED != 0 })
        assertEquals("screen", Proto.cmdName(Proto.CMD_SCREEN))
    }
}
