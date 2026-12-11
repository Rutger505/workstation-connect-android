// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect.scrcpy

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import javax.crypto.AEADBadTagException

/** Test vector (generated independently with Python cryptography): laptop README "Screen without wireless debugging" (same values in laptop screenwire.rs). */
class ScreenWireTest {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private val key = ByteArray(32) { it.toByte() }
    private val cn = ByteArray(16) { (0xa0 + it).toByte() }
    private val sn = ByteArray(16) { (0xb0 + it).toByte() }
    private val V_START = "00000038d51ab91c67280e5ac87f1fa903b09b220c36383fa7b79dd2d51861fd8ee5376b7c8934713f42744051c66bca27974779ae402c9f6a66aa4c"
    private val hello = ScreenWire.encodeHello(0x01020304, ScreenWire.KIND_CONTROL, 0, cn)

    @Test fun helloVector() {
        assertArrayEquals(hex("5753435301010203040000a0a1a2a3a4a5a6a7a8a9aaabacadaeaf"), hello)
        val h = ScreenWire.parseHello(hello)!!
        assertEquals(0x01020304, h.session); assertEquals(0, h.kind); assertEquals(0, h.index)
        assertArrayEquals(cn, h.nonce)
    }

    @Test fun rejectsBadHello() {
        assertNull(ScreenWire.parseHello(hello.copyOf(26)))
        assertNull(ScreenWire.parseHello(hello.copyOf().also { it[4] = 2 }))
        assertNull(ScreenWire.parseHello(hello.copyOf().also { it[9] = 2 }))
        assertNull(ScreenWire.parseHello(hello.copyOf().also { it[0] = 'X'.code.toByte() }))
    }

    @Test fun keyVector() {
        val (c2s, s2c) = ScreenWire.keys(key, cn, sn)
        assertArrayEquals(hex("346cb6dfb0b516ee54a0e16e59b4e63b837b710570103ed390b0f941bf3a0620"), c2s)
        assertArrayEquals(hex("e67ad696efc17695dfacb82d8c1b326959c0235fb059a02656dd0d962f315331"), s2c)
    }

    @Test fun recordVector() {
        val (c2s, s2c) = ScreenWire.keys(key, cn, sn)
        fun framed(sealed: ByteArray) = ByteArrayOutputStream().also { ScreenWire.writeRecord(it, sealed) }.toByteArray()
        val open = ScreenWire.Aead(c2s, hello, encrypt = false)
        val auth = DataInputStream(ByteArrayInputStream(hex("000000114babdf2e63ec83d8f952f4b4497b94055d")))
        assertArrayEquals(byteArrayOf(ScreenWire.T_AUTH), open.open(ScreenWire.readRecord(auth, ScreenWire.AUTH_MAX_RECORD)!!))
        val start = DataInputStream(ByteArrayInputStream(hex(V_START)))
        assertArrayEquals(byteArrayOf(ScreenWire.T_START) + "5.0.1\u0000scid=12345678\u0000tunnel_forward=true".toByteArray(), open.open(ScreenWire.readRecord(start)!!))
        val seal = ScreenWire.Aead(s2c, hello, encrypt = true)
        assertArrayEquals(hex("00000011ce40654f45ec4d3edda908bdfa454a71e7"), framed(seal.seal(byteArrayOf(ScreenWire.T_OK))))
    }

    @Test(expected = AEADBadTagException::class) fun wrongKeyFails() {
        val (_, s2c) = ScreenWire.keys(key, cn, sn)
        ScreenWire.Aead(s2c, hello, encrypt = false).open(hex("4babdf2e63ec83d8f952f4b4497b94055d"))
    }

    @Test fun recordFraming() {
        val out = ByteArrayOutputStream()
        ScreenWire.writeRecord(out, ByteArray(20) { 7 })
        val inp = DataInputStream(ByteArrayInputStream(out.toByteArray()))
        assertArrayEquals(ByteArray(20) { 7 }, ScreenWire.readRecord(inp))
        assertNull(ScreenWire.readRecord(inp))
    }

    @Test fun args() {
        assertEquals("0badf00d", ScreenWire.checkArgs(listOf("5.0.1", "scid=0badf00d", "log_level=info", "tunnel_forward=true", "stay_awake=true")))
        for (bad in listOf(
            listOf("5.0.1", "scid=0badf00d"), // no tunnel_forward
            listOf("5.0.1", "tunnel_forward=true"), // no scid
            listOf("5.0.1", "scid=0badf00d", "tunnel_forward=true", "x\nrm"),
            listOf("5.0.1;rm", "scid=0badf00d", "tunnel_forward=true"),
            listOf("5.0.1", "scid=0badf00d", "tunnel_forward=true", "a=" + "x".repeat(300)),
            listOf("5.0.1", "scid=0badf00d", "tunnel_forward=true") + List(62) { "k=v" },
        )) assertEquals(bad.toString(), true, runCatching { ScreenWire.checkArgs(bad) }.exceptionOrNull() is IllegalArgumentException)
    }
}
