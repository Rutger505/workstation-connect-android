// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect

import java.util.UUID

/**
 * Control channel between laptop (client) and phone (server) over classic Bluetooth RFCOMM.
 * Keep in sync with laptop/src/proto.rs. Secure socket: only bonded laptops, encrypted link.
 *
 * Framing, both directions: [len: u8][payload: len bytes]; len 0 = keepalive, ignored.
 * - laptop → phone: command byte first ([CMD_OFF], [CMD_ON], [CMD_NET_CHANGED], [CMD_PING]: 1 byte;
 *   [CMD_TAILSCALE_ADDR]: [6, a, b, c, d]; [CMD_SCREEN]: [7, req]; [CMD_BT_RELEASE]: [8, req, mac (6)];
 *   [CMD_BT_RELEASE_REPLY]: [9, req, status]);
 *   retired and unknown commands are ignored
 * - phone → laptop: 8 bytes state [flags, battery %, signal level 0-4 (255 unknown), [VERSION], a, b, c, d]
 *   (a.b.c.d = phone's Tailscale IPv4, network order, 0.0.0.0 = none; paused Tailscale app = none +
 *   [FLAG_TAILSCALE_PAUSED]), sent right after accept, on every
 *   change and as the reply to [CMD_PING]
 * - phone → laptop typed frames: first byte has bit [MSG_TYPED] set (never a state flag), type = byte & 127.
 *   [MSG_SCREEN_REPLY] answers [CMD_SCREEN] on that link only ([screenReply]), [MSG_BT_RELEASE_REPLY] answers
 *   [CMD_BT_RELEASE] ([btReleaseReply]), [MSG_BT_RELEASE_REQUEST] asks every laptop to drop a device ([btReleaseRequest]).
 */
object Proto {
    /** RFCOMM service record UUID; the laptop finds the channel via SDP. */
    val SERVICE: UUID = UUID.fromString("6f2b0010-3c1d-4e8a-9f41-7a5d2c9e0b10")

    const val VERSION: Byte = 10

    const val CMD_OFF: Byte = 0     // stop the hotspot
    const val CMD_ON: Byte = 1      // start the hotspot
    const val CMD_NET_CHANGED: Byte = 3 // laptop's Wi-Fi network changed/dropped: drop KDE Connect LAN links to it
    const val CMD_PING: Byte = 5    // reply with a state frame
    const val CMD_TAILSCALE_ADDR: Byte = 6 // + 4 bytes: laptop's Tailscale IPv4, 0.0.0.0 = none (v6)
    const val CMD_SCREEN: Byte = 7 // + req id: open a screen session (Shizuku helper listener), reply [MSG_SCREEN_REPLY] (v8)
    const val CMD_BT_RELEASE: Byte = 8 // + req id + 6-byte MAC: disconnect that Bluetooth device from the phone, reply [MSG_BT_RELEASE_REPLY] (v9)
    const val CMD_BT_RELEASE_REPLY: Byte = 9 // + req id + status ([BT_RELEASED], [BT_FAILED], [BT_NOT_CONNECTED]): answer to [MSG_BT_RELEASE_REQUEST] (v10)
    // Retired in v4 (Bluetooth tethering removed): no-op when received, never reuse.
    const val CMD_RETIRED_BT_OFF: Byte = 2
    const val CMD_RETIRED_ON_BT: Byte = 4

    const val FLAG_SHIZUKU = 1      // Shizuku helper bound, commands can work
    // 2: was "bt-pan tethered" (< v4), always 0 now, never reuse
    const val FLAG_HOTSPOT = 4      // Wi-Fi hotspot tethered
    const val FLAG_WANTED = 8       // laptop asked for "on" and hasn't said "off"
    const val FLAG_ERROR = 16       // last tether command failed (details in app log)
    const val FLAG_TAILSCALE_PAUSED = 32 // Tailscale app paused (Extreme Battery Saver): address reported as none (v7)

    /** Typed phone → laptop frame marker: bit 128 of the first byte. Never use it as a state flag. */
    const val MSG_TYPED = 0x80
    const val MSG_SCREEN_REPLY = 0x81
    const val SCREEN_OK = 0
    const val SCREEN_NO_HELPER = 1
    const val SCREEN_FAILED = 2
    const val SCREEN_MAX_ADDRS = 8
    const val MSG_BT_RELEASE_REPLY = 0x82
    const val MSG_BT_RELEASE_REQUEST = 0x83
    const val BT_RELEASED = 0
    const val BT_NO_HELPER = 1
    const val BT_FAILED = 2
    const val BT_NOT_CONNECTED = 3
    const val BT_REASON_MAX_BYTES = 200

    /**
     * [MSG_SCREEN_REPLY, req, status, port (u16), session (u32), key (32), n, n × IPv4], all big-endian;
     * error replies stop after status. Extra addresses beyond [SCREEN_MAX_ADDRS] are dropped.
     */
    fun screenReply(req: Byte, status: Int, port: Int = 0, session: Int = 0, key: ByteArray = ByteArray(0), addrs: List<ByteArray> = emptyList()): ByteArray {
        if (status != SCREEN_OK) return byteArrayOf(MSG_SCREEN_REPLY.toByte(), req, status.toByte())
        require(key.size == 32 && port in 1..0xffff && addrs.all { it.size == 4 })
        val a = addrs.take(SCREEN_MAX_ADDRS)
        val b = java.nio.ByteBuffer.allocate(3 + 2 + 4 + 32 + 1 + 4 * a.size)
        b.put(MSG_SCREEN_REPLY.toByte()).put(req).put(status.toByte()).putShort(port.toShort()).putInt(session).put(key).put(a.size.toByte())
        a.forEach { b.put(it) }
        return b.array()
    }

    /**
     * [MSG_BT_RELEASE_REPLY, req, status]; only [BT_FAILED] adds the UTF-8 [reason], cut to at most
     * [BT_REASON_MAX_BYTES] bytes without splitting a character.
     */
    fun btReleaseReply(req: Byte, status: Int, reason: String = ""): ByteArray {
        val head = byteArrayOf(MSG_BT_RELEASE_REPLY.toByte(), req, status.toByte())
        if (status != BT_FAILED) return head
        val utf8 = reason.toByteArray(Charsets.UTF_8)
        var end = minOf(utf8.size, BT_REASON_MAX_BYTES)
        if (end < utf8.size) while (end > 0 && utf8[end].toInt() and 0xc0 == 0x80) end--
        return head + utf8.copyOf(end)
    }

    /** [MSG_BT_RELEASE_REQUEST, req, mac (6)], [address] = "AA:BB:CC:DD:EE:FF". */
    fun btReleaseRequest(req: Byte, address: String): ByteArray =
        byteArrayOf(MSG_BT_RELEASE_REQUEST.toByte(), req) + address.split(":").map { it.toInt(16).toByte() }

    /** 6 bytes in written order → "AA:BB:CC:DD:EE:FF". */
    fun macString(mac: ByteArray): String = mac.joinToString(":") { "%02X".format(it) }

    /** Command byte → name, for logs. */
    fun cmdName(cmd: Byte): String = when (cmd) {
        CMD_OFF -> "off"
        CMD_ON -> "on"
        CMD_NET_CHANGED -> "net-changed"
        CMD_PING -> "ping"
        CMD_TAILSCALE_ADDR -> "tailscale-addr"
        CMD_SCREEN -> "screen"
        CMD_BT_RELEASE -> "bt-release"
        CMD_BT_RELEASE_REPLY -> "bt-release-reply"
        CMD_RETIRED_BT_OFF, CMD_RETIRED_ON_BT -> "retired($cmd)"
        else -> "unknown($cmd)"
    }

    /** State frame → "flags=shizuku,hotspot battery=80 signal=3 v6 ts=100.64.0.2", for logs. */
    fun stateString(state: ByteArray): String {
        if (state.size < 4) return "short state frame (${state.size} bytes)"
        val f = state[0].toInt() and 0xff
        val flags = listOf(FLAG_SHIZUKU to "shizuku", FLAG_HOTSPOT to "hotspot", FLAG_WANTED to "wanted", FLAG_ERROR to "error",
            FLAG_TAILSCALE_PAUSED to "tailscale-paused")
            .filter { f and it.first != 0 }.joinToString(",") { it.second }.ifEmpty { "none" }
        val signal = state[2].toInt() and 0xff
        return "flags=$flags battery=${state[1].toInt() and 0xff} signal=${if (signal == 255) "?" else signal} v${state[3]}" +
            if (state.size >= 8) " ts=${TailscaleLogic.host(state.copyOfRange(4, 8)) ?: "none"}" else ""
    }
}
