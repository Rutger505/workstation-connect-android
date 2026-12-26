// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect

import android.content.Context
import java.lang.reflect.Field
import java.net.InetAddress
import java.net.Socket
import org.kde.kdeconnect.Device
import org.kde.kdeconnect.backends.BaseLink
import org.kde.kdeconnect.backends.bluetooth.BluetoothLink
import org.kde.kdeconnect.backends.lan.LanLink
import org.kde.kdeconnect.helpers.ThreadHelper

/**
 * KDE Connect links of a [Device]. Upstream keeps them in the private `Device.links` (sorted by
 * provider priority, LAN 20 > Bluetooth 10; sendPacket uses the first that accepts a packet), read
 * here by reflection instead of adding an upstream hook. UpstreamContractTest fails when an upstream merge
 * removes or changes a field; at runtime [of] logs it once and returns no links.
 */
object Links {
    enum class Via { WIFI, BLUETOOTH, OTHER }
    private val log = AppLog.tag("links")

    internal fun deviceLinksField(): Field = Device::class.java.getDeclaredField("links").apply { isAccessible = true }
    internal fun lanLinkSocketField(): Field = LanLink::class.java.getDeclaredField("socket").apply { isAccessible = true }

    private val field by lazy {
        runCatching { deviceLinksField() }
            .onFailure { log.e("Device.links not found, link type/LAN drop disabled (upstream changed?)", it) }
            .getOrNull()
    }

    fun of(d: Device): List<BaseLink> =
        (runCatching { field?.get(d) as? List<*> }.onFailure { log.w("reading Device.links of ${d.name}", it) }.getOrNull()
            ?: emptyList<Any>()).filterIsInstance<BaseLink>()

    private val lanSocket by lazy {
        runCatching { lanLinkSocketField() }
            .onFailure { log.e("LanLink.socket not found, add-by-IP can't match addresses (upstream changed?)", it) }
            .getOrNull()
    }

    /** Remote addresses of [d]'s LAN links (private `LanLink.socket`, reflection like [of]). */
    fun lanAddresses(d: Device): List<InetAddress> = of(d).filterIsInstance<LanLink>().mapNotNull { link ->
        runCatching { (lanSocket?.get(link) as? Socket)?.inetAddress }
            .onFailure { log.w("reading LanLink.socket of ${d.name}", it) }.getOrNull()
    }

    /** The link packets go over: the first one, like Device.sendPacketBlocking. Null when unreachable. */
    fun via(d: Device): Via? = when (of(d).firstOrNull()) {
        null -> null
        is LanLink -> Via.WIFI
        is BluetoothLink -> Via.BLUETOOTH
        else -> Via.OTHER
    }

    /**
     * Laptop says its Wi-Fi changed: its LAN link is probably dead (TCP only notices after ~15 min).
     * Drop it now, so the Device falls back to its Bluetooth link or becomes unreachable, then let
     * the LAN provider rediscover, so a laptop still on a shared network reconnects in seconds.
     * Only the laptop's LAN link; Bluetooth links and tethering are untouched.
     */
    fun dropLaptopLan(c: Context) = ThreadHelper.runOnNewThread {
        val d = WorkstationConnect.laptop(c) ?: return@runOnNewThread log.d("net changed: no paired laptop, nothing to drop")
        val lan = of(d).filterIsInstance<LanLink>()
        if (lan.isEmpty()) return@runOnNewThread log.d("net changed: ${d.name} has no LAN link, nothing to drop")
        val t0 = System.currentTimeMillis()
        lan.forEach { link ->
            log.i("net changed: dropping LAN link to ${d.name}")
            // Remove first: Device falls back right away; the read thread's later onConnectionLost is a
            // no-op (LanLinkProvider only removes its current link). Closing a dead SSL socket can block.
            runCatching {
                link.linkProvider.onConnectionLost(link)
                link.disconnect()
            }.onFailure { log.w("dropping LAN link to ${d.name} failed", it) }
        }
        runCatching { lan.first().linkProvider.onNetworkChange(null) }.onFailure { log.w("LAN rediscovery failed", it) }
        log.i("net changed: LAN dropped in ${System.currentTimeMillis() - t0} ms, now via ${via(d)?.name?.lowercase() ?: "nothing (unreachable)"}")
    }
}
