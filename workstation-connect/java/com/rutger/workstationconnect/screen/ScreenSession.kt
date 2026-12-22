// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect.screen

import android.os.SystemClock
import com.rutger.workstationconnect.AppLog
import com.rutger.workstationconnect.IScreenCallback
import com.rutger.workstationconnect.Proto
import com.rutger.workstationconnect.Tailscale
import com.rutger.workstationconnect.Tether
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException
import java.security.SecureRandom
import java.util.concurrent.Executors

/**
 * App side of a screen session (laptop cmd [Proto.CMD_SCREEN]): one-time session id + key, the Shizuku helper
 * opens the listener ([com.rutger.workstationconnect.scrcpy.ScreenHost]), the reply goes back on the asking link.
 * One session per phone: a new request (any laptop) replaces the old one.
 */
object ScreenSession {
    private val log = AppLog.tag("screen")
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "workstation-connect-screen") } // helper calls block
    private val random = SecureRandom()
    @Volatile private var current: Pair<Int, String>? = null // session id, laptop label

    /** Any thread. [send] writes a frame to the laptop that asked (its own writer thread). */
    fun request(laptop: String, req: Byte, send: (ByteArray) -> Unit) = worker.execute {
        val t0 = SystemClock.elapsedRealtime()
        val r = req.toInt() and 0xff
        log.i("screen session requested by $laptop (req $r)")
        val helper = Tether.helper ?: run {
            log.w("screen session req $r: no shizuku helper")
            return@execute send(Proto.screenReply(req, Proto.SCREEN_NO_HELPER))
        }
        current?.let { (id, by) -> log.i("screen session %08x of $by replaced by $laptop's request".format(id)) }
        val id = random.nextInt()
        val key = ByteArray(32).also(random::nextBytes)
        current = id to laptop
        val res = try {
            helper.screenOpen(id, key, callback)
        } catch (e: Exception) { // RemoteException, helper died mid-call
            log.e("screen session req $r: helper call failed", e)
            "FAIL ${e.javaClass.simpleName}"
        }
        Tether.pullHelperLog()
        val port = Regex("^OK port=(\\d+)$").find(res)?.groupValues?.get(1)?.toIntOrNull()
        if (port == null) {
            log.e("screen session req $r: helper: $res")
            current = null
            return@execute send(Proto.screenReply(req, Proto.SCREEN_FAILED))
        }
        val addrs = addresses()
        send(Proto.screenReply(req, Proto.SCREEN_OK, port, id, key, addrs))
        log.i("screen session %08x for $laptop: port $port, ${addrs.size} address(es), ${SystemClock.elapsedRealtime() - t0} ms".format(id))
        log.d("screen session addresses: ${addrs.joinToString { Inet4Address.getByAddress(it).hostAddress ?: "?" }}")
    }

    private val callback = object : IScreenCallback.Stub() {
        override fun onLog() { Tether.pullHelperLog() }
        override fun onEnded(session: Int, reason: String) {
            log.i("screen session %08x ended: $reason".format(session))
            if (current?.first == session) current = null
        }
    }

    /**
     * Up, non-loopback IPv4s the laptop may reach (hotspot gateway, Wi-Fi, mobile), plus our Tailscale address
     * from [Tailscale] (VPN tun interfaces are skipped: a paused Tailscale keeps a dead address there).
     */
    private fun addresses(): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        try {
            for (nif in NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()) {
                if (!nif.isUp || nif.isLoopback || nif.name.startsWith("tun")) continue
                nif.inetAddresses.toList().filterIsInstance<Inet4Address>().forEach { out.add(it.address) }
            }
        } catch (e: SocketException) {
            log.w("screen session: listing interfaces failed, only the Tailscale address is offered", e)
        }
        Tailscale.ownBytes().takeIf { b -> b.any { it != 0.toByte() } }?.let { ts -> if (out.none { it.contentEquals(ts) }) out.add(0, ts) }
        if (out.size > Proto.SCREEN_MAX_ADDRS) log.d("screen session: ${out.size} addresses, only the first ${Proto.SCREEN_MAX_ADDRS} sent")
        return out.take(Proto.SCREEN_MAX_ADDRS)
    }
}
