// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect.scrcpy

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer

/**
 * scrcpy-server video socket protocol (v5.x, verified against server/src/.../device/{DesktopConnection,Streamer}.java):
 * tunnel_forward → 1 dummy byte; device meta = 64-byte NUL-padded UTF-8 name; video header = 4-byte codec id
 * (0 = stream disabled, 1 = config error); then 12-byte headers: bit 63 set = session meta (flags u32, width u32,
 * height u32, no payload), else frame meta (pts+flags u64: bit 62 config, bit 61 key frame; size u32) + payload.
 * Pure JVM (unit tested); used from the Shizuku helper (shell uid) and the app process.
 */
object ScrcpyProbe {
    const val VERSION = "5.0.1" // must equal the bundled assets/scrcpy-server.jar (server refuses other client versions)
    const val DEVICE_NAME_LEN = 64
    const val HEADER_LEN = 12
    private const val FLAG_SESSION = 1L shl 63
    private const val FLAG_CONFIG = 1L shl 62
    private const val FLAG_KEY_FRAME = 1L shl 61
    private const val MAX_PACKET = 64 * 1024 * 1024

    fun socketName(scid: Int) = "scrcpy_%08x".format(scid)

    /** Server args after the version; scid printed as hex (server parses it base 16). */
    fun serverArgs(scid: Int, maxSize: Int = 1280) = listOf(
        VERSION, "scid=%08x".format(scid), "log_level=debug", "tunnel_forward=true", "audio=false", "control=false",
        "cleanup=false", "video_codec=h264", "max_size=$maxSize",
    )

    fun nameLength(meta: ByteArray): Int = meta.indexOf(0).let { if (it < 0) meta.size else it }

    fun codecName(id: Int): String = when (id) {
        0 -> "disabled"
        1 -> "config-error"
        else -> ByteBuffer.allocate(4).putInt(id).array()
            .let { b -> if (b.all { it in 0x20..0x7e }) String(b, Charsets.US_ASCII) else "0x%08x".format(id) }
    }

    sealed interface Header {
        data class Session(val width: Int, val height: Int, val clientResize: Boolean) : Header
        data class Packet(val config: Boolean, val keyFrame: Boolean, val pts: Long, val size: Int) : Header
    }

    fun parseHeader(b: ByteArray): Header {
        require(b.size == HEADER_LEN) { "header needs $HEADER_LEN bytes, got ${b.size}" }
        val buf = ByteBuffer.wrap(b)
        val first = buf.getLong(0)
        if (first and FLAG_SESSION != 0L) {
            val flags = buf.getInt(0)
            return Header.Session(buf.getInt(4), buf.getInt(8), flags and 1 != 0)
        }
        val config = first and FLAG_CONFIG != 0L
        val pts = if (config) -1 else first and (FLAG_KEY_FRAME - 1)
        return Header.Packet(config, first and FLAG_KEY_FRAME != 0L, pts, buf.getInt(8))
    }

    data class Result(
        val failStage: String?, // null = OK; "meta" or "no frames"
        val error: String?,
        val nameLen: Int = -1,
        val codec: String? = null,
        val width: Int = 0,
        val height: Int = 0,
        val packets: Int = 0, // media packets (no config)
        val keyFrames: Int = 0,
        val bytes: Long = 0,
        val firstFrameMs: Long = -1, // since t0 given to read()
        val windowMs: Long = 0,
    ) {
        val ok get() = failStage == null

        /** One line, no content (device name only as its length). */
        fun summary() = if (ok) {
            "OK nameLen=$nameLen codec=$codec ${width}x$height packets=$packets keyFrames=$keyFrames bytes=$bytes " +
                "firstFrame=${firstFrameMs}ms window=${windowMs}ms"
        } else {
            "FAIL stage=$failStage error=$error nameLen=$nameLen codec=$codec ${width}x$height packets=$packets bytes=$bytes"
        }
    }

    /**
     * Reads the stream after connect: meta, then counts packets for [windowMs] after the first media packet.
     * Read errors/timeouts end the window: OK once a media packet arrived, else FAIL with that error. [now] in ms.
     */
    fun read(input: InputStream, t0: Long, windowMs: Long, now: () -> Long, onEvent: (String) -> Unit = {}): Result {
        var r = Result(failStage = "meta", error = null)
        try {
            val dummy = input.read()
            if (dummy < 0) return r.copy(error = "EOF before dummy byte")
            val name = readFully(input, DEVICE_NAME_LEN)
            r = r.copy(nameLen = nameLength(name))
            val codecId = ByteBuffer.wrap(readFully(input, 4)).int
            r = r.copy(codec = codecName(codecId))
            onEvent("meta: nameLen=${r.nameLen} codec=${r.codec} after ${now() - t0} ms")
            if (codecId == 0 || codecId == 1) return r.copy(error = "server disabled the stream (${r.codec})")
            r = r.copy(failStage = "no frames")
            var windowEnd = Long.MAX_VALUE
            while (now() < windowEnd) {
                when (val h = parseHeader(readFully(input, HEADER_LEN))) {
                    is Header.Session -> {
                        r = r.copy(width = h.width, height = h.height)
                        onEvent("session: ${h.width}x${h.height} clientResize=${h.clientResize}")
                    }
                    is Header.Packet -> {
                        if (h.size !in 0..MAX_PACKET) return r.copy(failStage = "meta", error = "bad packet size ${h.size}")
                        skipFully(input, h.size.toLong())
                        if (h.config) {
                            onEvent("config packet ${h.size} bytes")
                        } else {
                            if (r.packets == 0) {
                                val first = now() - t0
                                windowEnd = now() + windowMs
                                r = r.copy(firstFrameMs = first)
                                onEvent("first frame ${h.size} bytes key=${h.keyFrame} after $first ms")
                            }
                            r = r.copy(packets = r.packets + 1, keyFrames = r.keyFrames + if (h.keyFrame) 1 else 0, bytes = r.bytes + h.size)
                        }
                    }
                }
            }
        } catch (e: IOException) {
            // Read timeout (LocalSocket: IOException "Try again" = EAGAIN, not SocketTimeoutException), EOF, reset.
            // A static screen sends no new frames, so a timeout after the first frame ends the window normally.
            val what = "${e.javaClass.simpleName}: ${e.message}"
            onEvent("read ended after ${r.packets} packets: $what")
            if (r.packets == 0) return r.copy(error = what)
        }
        val window = if (r.firstFrameMs < 0) 0 else now() - t0 - r.firstFrameMs
        return if (r.packets > 0) r.copy(failStage = null, windowMs = window) else r.copy(error = "no media packet")
    }

    private fun readFully(input: InputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        var off = 0
        while (off < n) {
            val k = input.read(b, off, n - off)
            if (k < 0) throw EOFException("stream ended after $off/$n bytes")
            off += k
        }
        return b
    }

    private fun skipFully(input: InputStream, n: Long) {
        val buf = ByteArray(8192)
        var left = n
        while (left > 0) {
            val k = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (k < 0) throw EOFException("stream ended inside a packet ($left bytes left)")
            left -= k
        }
    }
}
