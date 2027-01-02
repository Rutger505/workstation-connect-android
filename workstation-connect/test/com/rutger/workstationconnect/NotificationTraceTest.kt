package com.rutger.workstationconnect

import org.junit.Assert.assertEquals
import org.junit.Test

class NotificationTraceTest {
    /** Also in the laptop's notif_trace.rs tests. */
    @Test
    fun sameIdAsTheComputer() {
        assertEquals("b3c930b3", NotificationTrace.id("0|com.whatsapp|1|abc|10123"))
    }
}
