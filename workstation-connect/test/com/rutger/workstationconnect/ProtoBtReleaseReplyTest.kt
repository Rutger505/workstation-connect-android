// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class ProtoBtReleaseReplyTest {
    @Test fun nonFailedStatusesCarryNoReason() {
        for (status in listOf(Proto.BT_RELEASED, Proto.BT_NO_HELPER, Proto.BT_NOT_CONNECTED)) {
            assertArrayEquals(byteArrayOf(0x82.toByte(), 7, status.toByte()), Proto.btReleaseReply(7, status, "ignored"))
        }
    }

    @Test fun failedCarriesReason() {
        val r = Proto.btReleaseReply(200.toByte(), Proto.BT_FAILED, "disconnect returned 3")
        assertArrayEquals(byteArrayOf(0x82.toByte(), 200.toByte(), 2), r.copyOfRange(0, 3))
        assertEquals("disconnect returned 3", String(r, 3, r.size - 3, Charsets.UTF_8))
    }

    @Test fun reasonTruncatedOnCharBoundary() {
        val r = Proto.btReleaseReply(1, Proto.BT_FAILED, "a" + "€".repeat(100)) // 1 + 3 × 100 bytes
        assertEquals(3 + 199, r.size) // 1 + 66 × 3: the 67th € would end at byte 202
        assertEquals("a" + "€".repeat(66), String(r, 3, r.size - 3, Charsets.UTF_8))
        assertEquals(3 + Proto.BT_REASON_MAX_BYTES, Proto.btReleaseReply(1, Proto.BT_FAILED, "x".repeat(300)).size)
        assert(r.size <= 255)
    }

    @Test fun typedFrame() {
        assert(Proto.MSG_BT_RELEASE_REPLY and Proto.MSG_TYPED != 0)
        assertEquals(2, Proto.MSG_BT_RELEASE_REPLY and 0x7f)
        assertEquals("bt-release", Proto.cmdName(Proto.CMD_BT_RELEASE))
    }

    @Test fun releaseRequest() = assertArrayEquals(
        byteArrayOf(0x83.toByte(), 7, 0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0x0F),
        Proto.btReleaseRequest(7, "AA:BB:CC:DD:EE:0F"),
    )

    @Test fun macInWrittenOrder() {
        val mac = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte())
        assertEquals("AA:BB:CC:DD:EE:FF", Proto.macString(mac))
        assertEquals("01:02:0A:10:7F:80", Proto.macString(byteArrayOf(1, 2, 10, 16, 127, 0x80.toByte())))
    }
}
