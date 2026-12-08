// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect

import org.junit.Assert.assertEquals
import org.junit.Test

class ClipFileLogicTest {
    @Test
    fun keepsKdeconnectdImageName() {
        assertEquals("1765170000000.PNG", ClipFileLogic.safeName("1765170000000.PNG"))
        assertEquals("report final.pdf", ClipFileLogic.safeName("report final.pdf"))
    }

    @Test
    fun stripsPathsAndHiddenNames() {
        assertEquals("passwd", ClipFileLogic.safeName("../../etc/passwd"))
        assertEquals("x.png", ClipFileLogic.safeName("C:\\tmp\\x.png"))
        assertEquals("bashrc", ClipFileLogic.safeName(".bashrc"))
        assertEquals("ab", ClipFileLogic.safeName("a\u0000b"))
    }

    @Test
    fun fallsBackWhenEmpty() {
        assertEquals("clipboard", ClipFileLogic.safeName(null))
        assertEquals("clipboard", ClipFileLogic.safeName(""))
        assertEquals("clipboard", ClipFileLogic.safeName(".."))
        assertEquals("clipboard", ClipFileLogic.safeName("dir/"))
        assertEquals(120, ClipFileLogic.safeName("a".repeat(300)).length)
    }
}
