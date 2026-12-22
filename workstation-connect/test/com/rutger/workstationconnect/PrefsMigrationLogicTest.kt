// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect

import org.junit.Assert.assertEquals
import org.junit.Test

class PrefsMigrationLogicTest {
    @Test
    fun copiesEverythingIntoEmptyPrefs() {
        val old = mapOf("enabled" to true, "laptop" to "abc", "at" to 5L)
        assertEquals(old, PrefsMigrationLogic.missing(old, emptyMap<String, Any>()))
    }

    @Test
    fun newerValuesWin() {
        val old = mapOf("enabled" to true, "laptop" to "abc")
        assertEquals(mapOf("laptop" to "abc"), PrefsMigrationLogic.missing(old, mapOf("enabled" to false)))
    }

    @Test
    fun skipsNullValues() {
        assertEquals(emptyMap<String, Any>(), PrefsMigrationLogic.missing(mapOf("x" to null), emptyMap<String, Any>()))
    }
}
