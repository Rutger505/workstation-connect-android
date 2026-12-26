// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.kde.kdeconnect.BackgroundService
import java.net.Socket

/** Upstream internals we use that the compiler can't check. Red after an upstream merge = fix our side before merging. */
class UpstreamContractTest {
    @Test
    fun deviceLinksIsAList() {
        assertTrue(List::class.java.isAssignableFrom(Links.deviceLinksField().type))
    }

    @Test
    fun lanLinkSocketIsASocket() {
        assertTrue(Socket::class.java.isAssignableFrom(Links.lanLinkSocketField().type))
    }

    /** Both services share one notification: another ID would show two. */
    @Test
    fun statusNotificationSharesUpstreamsId() {
        val id = BackgroundService::class.java.getDeclaredField("FOREGROUND_NOTIFICATION_ID").apply { isAccessible = true }
        assertEquals(StatusNotification.ID, id.getInt(null))
    }
}
