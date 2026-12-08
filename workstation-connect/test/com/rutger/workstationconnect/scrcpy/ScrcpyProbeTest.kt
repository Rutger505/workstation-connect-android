// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect.scrcpy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer

class ScrcpyProbeTest {
    private val h264 = 0x68_32_36_34

    private fun stream(codec: Int = h264, block: ByteArrayOutputStream.() -> Unit = {}) = ByteArrayOutputStream().apply {
        write(0) // dummy byte
        write("Pixel 9".toByteArray().copyOf(64))
        write(ByteBuffer.allocate(4).putInt(codec).array())
        block()
    }.toByteArray()

    private fun ByteArrayOutputStream.session(w: Int, h: Int) =
        write(ByteBuffer.allocate(12).putInt(1 shl 31).putInt(w).putInt(h).array())

    private fun ByteArrayOutputStream.packet(size: Int, config: Boolean = false, key: Boolean = false, pts: Long = 1000) {
        var first = if (config) 1L shl 62 else pts
        if (key) first = first or (1L shl 61)
        write(ByteBuffer.allocate(12).putLong(first).putInt(size).array())
        write(ByteArray(size))
    }

    private fun clock(): () -> Long { var t = 0L; return { t += 10; t } }

    @Test
    fun argsAndSocketNameUseHexScid() {
        assertEquals("scrcpy_0000abcd", ScrcpyProbe.socketName(0xabcd))
        val args = ScrcpyProbe.serverArgs(0x7fffffff)
        assertEquals(ScrcpyProbe.VERSION, args[0])
        assertTrue("scid=7fffffff" in args)
        assertTrue("tunnel_forward=true" in args)
    }

    @Test
    fun codecNames() {
        assertEquals("h264", ScrcpyProbe.codecName(h264))
        assertEquals("disabled", ScrcpyProbe.codecName(0))
        assertEquals("config-error", ScrcpyProbe.codecName(1))
        assertEquals("0x00000102", ScrcpyProbe.codecName(0x102))
    }

    @Test
    fun parsesSessionAndPacketHeaders() {
        val s = ScrcpyProbe.parseHeader(ByteBuffer.allocate(12).putInt((1 shl 31) or 1).putInt(1280).putInt(576).array())
        assertEquals(ScrcpyProbe.Header.Session(1280, 576, clientResize = true), s)
        val k = ScrcpyProbe.parseHeader(ByteBuffer.allocate(12).putLong((1L shl 61) or 42).putInt(9).array())
        assertEquals(ScrcpyProbe.Header.Packet(config = false, keyFrame = true, pts = 42, size = 9), k)
        val c = ScrcpyProbe.parseHeader(ByteBuffer.allocate(12).putLong(1L shl 62).putInt(30).array())
        assertEquals(ScrcpyProbe.Header.Packet(config = true, keyFrame = false, pts = -1, size = 30), c)
    }

    @Test
    fun readsMetaAndCountsMediaPackets() {
        val data = stream {
            session(1280, 576)
            packet(30, config = true)
            packet(1000, key = true)
            packet(200)
            packet(300)
        }
        val r = ScrcpyProbe.read(ByteArrayInputStream(data), 0, 10_000, clock())
        assertTrue(r.summary(), r.ok)
        assertEquals(7, r.nameLen)
        assertEquals("h264", r.codec)
        assertEquals(1280 to 576, r.width to r.height)
        assertEquals(3, r.packets)
        assertEquals(1, r.keyFrames)
        assertEquals(1500L, r.bytes)
        assertTrue(r.firstFrameMs > 0)
        assertFalse("Pixel" in r.summary()) // never the device name itself
    }

    @Test
    fun readTimeoutAfterFirstFrameIsOk() {
        // LocalSocket read timeout = IOException("Try again"); a static screen sends one frame and then nothing.
        val data = ByteArrayInputStream(stream { session(720, 1280); packet(500, key = true) })
        val timingOut = object : InputStream() {
            override fun read() = data.read().also { if (it < 0) throw IOException("Try again") }
            override fun read(b: ByteArray, off: Int, len: Int) = data.read(b, off, len).also { if (it < 0) throw IOException("Try again") }
        }
        val r = ScrcpyProbe.read(timingOut, 0, 5000, clock())
        assertTrue(r.summary(), r.ok)
        assertEquals(1, r.packets)
        val none = ScrcpyProbe.read(object : InputStream() { override fun read(): Int = throw IOException("Try again") }, 0, 5000, clock())
        assertEquals("meta", none.failStage)
        assertEquals("IOException: Try again", none.error)
    }

    @Test
    fun failStages() {
        assertEquals("meta", ScrcpyProbe.read(ByteArrayInputStream(ByteArray(0)), 0, 1000, clock()).failStage)
        val disabled = ScrcpyProbe.read(ByteArrayInputStream(stream(codec = 1)), 0, 1000, clock())
        assertEquals("meta", disabled.failStage)
        assertEquals("config-error", disabled.codec)
        val noFrames = ScrcpyProbe.read(ByteArrayInputStream(stream { session(10, 10); packet(5, config = true) }), 0, 1000, clock())
        assertEquals("no frames", noFrames.failStage)
        assertEquals(10, noFrames.width)
    }
}
