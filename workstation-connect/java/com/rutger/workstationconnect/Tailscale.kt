// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import org.kde.kdeconnect.BackgroundService
import org.kde.kdeconnect.helpers.NotificationHelper
import java.net.Inet4Address
import java.net.InetAddress

/**
 * KDE Connect over Tailscale, for networks without UDP broadcast between laptop and phone (eduroam client
 * isolation). Both sides swap their Tailscale IPv4 over the Bluetooth link ([Proto]): ours goes in every
 * state frame, the laptops' arrive as [Proto.CMD_TAILSCALE_ADDR] and are stored per laptop (Bluetooth
 * address) under [PREF_KEY] in upstream's default prefs file. LanLinkProvider (hook in
 * `updateCustomDevicesList` + its pref listener) merges [laptopAddresses] into its custom devices: they get
 * our UDP identity and pass its address filter (100.64/10 isn't "private"). Upstream's own custom device
 * list (Rutger's) is never touched. A paused Tailscale app (Extreme Battery Saver) keeps its VPN up with a dead
 * address: reported as none + [Proto.FLAG_TAILSCALE_PAUSED], warned about (7704) while laptops are known.
 */
object Tailscale {
    /** In `<package>_preferences`, the file LanLinkProvider watches. "<bt address>=<ip>;…" */
    const val PREF_KEY = "wsconnect_tailscale_laptops"
    private val log = AppLog.tag("tailscale")

    /** Tailscale's Android app (Play Store and F-Droid builds). Visible to us via upstream's QUERY_ALL_PACKAGES. */
    const val PACKAGE = "com.tailscale.ipn"
    /** "Tailscale paused" warning; 7702 = Shizuku ([LinkService]), 7703 = [BatterySaver]. */
    const val NOTIFICATION_ID = 7704

    /** Our Tailscale IPv4 (VPN network with an IPv4 in 100.64.0.0/10), null = none or paused. Updated by [refreshOwn]. */
    @Volatile var ownIp: Inet4Address? = null; private set

    /**
     * Tailscale's app is paused (suspended package: Extreme Battery Saver, Digital Wellbeing). Its VPN then stays
     * up with the old address but nothing answers: KDE Connect over Tailscale is dead, so [ownIp] is null.
     */
    @Volatile var paused = false; private set

    private var warned = false

    /**
     * Main thread. Re-reads [ownIp] + [paused] from ConnectivityManager's VPN networks and the package state
     * (never cached: called on VPN callbacks, package (un)suspend, Battery Saver changes, tick). True when either changed.
     */
    fun refreshOwn(c: Context): Boolean {
        val found = runCatching { vpnAddress(c) }
            .onFailure { log.w("reading vpn networks failed, own tailscale ip unchanged (${ownIp?.hostAddress ?: "none"})", it) }
            .getOrElse { return false }
        val app = appState(c)
        val own = TailscaleLogic.own(found?.second?.address, app, paused)
        val ip = own.ip?.let { InetAddress.getByAddress(it) as Inet4Address }
        val changed = ip != ownIp || own.paused != paused
        if (own.paused != paused) {
            if (own.paused) log.i("tailscale app paused (suspended package): reporting no address" +
                "${found?.let { " (vpn ${it.first} still has ${it.second.hostAddress})" } ?: ""}")
            else log.i("tailscale app no longer paused ($app)")
        }
        if (ip != ownIp) log.i("own tailscale ip: ${ownIp?.hostAddress ?: "none"} → ${ip?.hostAddress ?: "none"}" +
            "${found?.takeIf { ip != null }?.let { " (${it.first})" } ?: ""}")
        ownIp = ip
        paused = own.paused
        updateWarning(c)
        return changed
    }

    /**
     * Our Tailscale address among the VPN networks (that apply to us): interface name to address. Only VPN
     * LinkProperties count, never interface scans: on mobile data rmnet has a carrier CGNAT address in
     * 100.64/10 too (flapped with the real one when interfaces were scanned).
     */
    private fun vpnAddress(c: Context): Pair<String, Inet4Address>? {
        val cm = c.getSystemService(ConnectivityManager::class.java)
        val cands = mutableListOf<TailscaleLogic.Cand>()
        @Suppress("DEPRECATION") // allNetworks: a synchronous read here beats mirroring every callback's state
        for (n in cm.allNetworks) {
            if (cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) continue
            val lp = cm.getLinkProperties(n) ?: continue
            lp.linkAddresses.map { it.address }.filterIsInstance<Inet4Address>()
                .forEach { cands += TailscaleLogic.Cand(lp.interfaceName ?: "vpn", it.address) }
        }
        val pick = TailscaleLogic.pick(cands)
        val desc = cands.joinToString { "${it.iface}=${TailscaleLogic.host(it.addr)}" }
        if (desc != lastCands) {
            log.d("vpn ipv4s: ${desc.ifEmpty { "none" }} → ${pick?.let { "${TailscaleLogic.host(it.addr)} (${it.iface})" } ?: "none in 100.64/10"}")
            lastCands = desc
        }
        return pick?.let { it.iface to (InetAddress.getByAddress(it.addr) as Inet4Address) }
    }

    /** Last logged VPN candidates (debug line only on change). */
    private var lastCands: String? = null

    /** Tailscale app installed / paused? UNKNOWN when the package manager fails (logged). */
    fun appState(c: Context): TailscaleLogic.App = try {
        val pm = c.packageManager
        @Suppress("DEPRECATION") // getApplicationInfo(String, Int): the flags overload needs API 33
        val ai = pm.getApplicationInfo(PACKAGE, 0)
        when {
            !ai.enabled -> TailscaleLogic.App.MISSING // disabled: can't run at all
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pm.isPackageSuspended(PACKAGE) -> TailscaleLogic.App.PAUSED
            else -> TailscaleLogic.App.ACTIVE
        }
    } catch (_: PackageManager.NameNotFoundException) {
        TailscaleLogic.App.MISSING
    } catch (e: Exception) {
        log.w("tailscale app state unreadable", e)
        TailscaleLogic.App.UNKNOWN
    }

    /** Tailscale may be installed (UNKNOWN counts): [BatterySaver] mentions it will be paused too. */
    fun maybeInstalled(c: Context): Boolean = appState(c) != TailscaleLogic.App.MISSING

    /** Shows/clears the "Tailscale paused" notification (7704). Not ongoing: NotificationsPlugin forwards it to the laptop. */
    @Synchronized
    fun updateWarning(c: Context) {
        val laptops = laptopCount(c)
        val want = TailscaleLogic.warn(paused, laptops)
        if (want == warned) return
        warned = want
        val nm = c.getSystemService(NotificationManager::class.java)
        if (!want) {
            log.i("tailscale paused warning cleared (${if (paused) "no laptop tailscale ip known" else "tailscale not paused"})")
            return nm.cancel(NOTIFICATION_ID)
        }
        log.i("tailscale paused warning shown ($laptops laptop ip(s) unreachable)")
        // Opening a paused app is where Android offers to unpause it
        val launch = c.packageManager.getLaunchIntentForPackage(PACKAGE)
        if (launch == null) log.w("tailscale paused warning: no launch intent for $PACKAGE, notification has no tap action")
        val open = launch?.let {
            PendingIntent.getActivity(c, 3, it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        runCatching {
            nm.notify(NOTIFICATION_ID, Notification.Builder(c, NotificationHelper.Channels.HIGHPRIORITY)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle(TailscaleLogic.WARNING_TITLE)
                .setContentText(TailscaleLogic.WARNING_TEXT)
                .setStyle(Notification.BigTextStyle().bigText(TailscaleLogic.WARNING_TEXT))
                .setContentIntent(open)
                .setOnlyAlertOnce(true)
                .build())
        }.onFailure { log.w("tailscale paused warning not posted", it) }
    }

    /** Link service stopped: warning gone with it (like [BatterySaver]). */
    @Synchronized
    fun clearWarning(c: Context) {
        if (!warned) return
        warned = false
        log.i("tailscale paused warning cleared (link service stopped)")
        c.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
    }

    /** 4 bytes for the state frame, 0.0.0.0 = none. */
    fun ownBytes(): ByteArray = ownIp?.address ?: ByteArray(4)

    private fun prefs(c: Context) = c.getSharedPreferences("${c.packageName}_preferences", Context.MODE_PRIVATE)

    /** Laptop [client] (Bluetooth address) sent its Tailscale IPv4 ([ip] 4 bytes, 0.0.0.0 = it has none). */
    fun laptopSent(c: Context, client: String, ip: ByteArray) {
        val host = TailscaleLogic.host(ip)
        if (host != null && !TailscaleLogic.isTailscale(ip)) return log.w("laptop $client sent $host, not in 100.64.0.0/10: ignored")
        val p = prefs(c)
        val raw = p.getString(PREF_KEY, "") ?: ""
        val updated = TailscaleLogic.update(raw, client, host)
            ?: return log.d("laptop $client tailscale ip ${host ?: "none"}: unchanged")
        // LanLinkProvider's listener re-reads its custom device list on this key
        p.edit().putString(PREF_KEY, updated).apply()
        log.i("laptop $client tailscale ip: ${TailscaleLogic.parse(raw)[client] ?: "none"} → ${host ?: "none"} " +
            "(${TailscaleLogic.parse(updated).size} known): rebroadcasting identity")
        BackgroundService.ForceRefreshConnections(c.applicationContext)
        updateWarning(c)
    }

    private fun laptopCount(c: Context) = TailscaleLogic.parse(prefs(c).getString(PREF_KEY, "") ?: "").size

    /** Known laptop Tailscale IPs, for LanLinkProvider's custom devices (numeric: no DNS). */
    @JvmStatic
    fun laptopAddresses(c: Context): List<InetAddress> =
        TailscaleLogic.parse(prefs(c).getString(PREF_KEY, "") ?: "").values.mapNotNull { host ->
            runCatching { InetAddress.getByName(host) }.onFailure { log.w("bad stored laptop ip $host", it) }.getOrNull()
        }

    /** Own changed while laptops are known: send our identity to them now (new source address). */
    fun rebroadcastIfLaptops(c: Context) {
        val n = laptopCount(c)
        if (n == 0) return log.d("own ip changed, no laptop tailscale ip known: no rebroadcast")
        log.d("own ip changed: rebroadcasting identity ($n laptop ip(s))")
        BackgroundService.ForceRefreshConnections(c.applicationContext)
    }
}

/** Pure helpers (JVM unit tests). */
object TailscaleLogic {
    /** Tailscale app: not installed (or disabled), running normally, paused (suspended package), unreadable. */
    enum class App { MISSING, ACTIVE, PAUSED, UNKNOWN }

    /** What we report: [ip] 4 bytes or null, [paused] = flag for the laptop. */
    class Own(val ip: ByteArray?, val paused: Boolean)

    /**
     * Paused app: its VPN keeps the address but is dead → no address. Otherwise the VPN's address as is.
     * UNKNOWN (package manager failed) keeps [wasPaused].
     */
    fun own(vpnIp: ByteArray?, app: App, wasPaused: Boolean): Own {
        val paused = app == App.PAUSED || (app == App.UNKNOWN && wasPaused)
        return Own(if (paused) null else vpnIp, paused)
    }

    /** Warn only when it costs something: some laptop expects to reach us over Tailscale. */
    fun warn(paused: Boolean, laptops: Int): Boolean = paused && laptops > 0

    const val WARNING_TITLE = "Tailscale gepauzeerd: KDE Connect via Tailscale werkt niet"
    const val WARNING_TEXT = "Je laptop kan de telefoon niet via Tailscale bereiken (Bluetooth en hotspot werken nog). " +
        "Meestal pauzeert Extreme batterijbesparing Tailscale: open Tailscale en hef de pauze op, " +
        "of zet Tailscale bij de essentiële apps van Extreme batterijbesparing."

    /** IPv4 in Tailscale's CGNAT range 100.64.0.0/10. */
    fun isTailscale(a: ByteArray): Boolean = a.size == 4 && (a[0].toInt() and 0xff) == 100 && (a[1].toInt() and 0xc0) == 64

    /** An IPv4 of a VPN network's LinkProperties. */
    class Cand(val iface: String, val addr: ByteArray)

    /** First 100.64/10 candidate by interface name, then address: never flips with the network listing order. */
    fun pick(cands: List<Cand>): Cand? = cands.filter { isTailscale(it.addr) }
        .sortedWith(compareBy<Cand>({ it.iface }, { host(it.addr) })).firstOrNull()

    /** 4 bytes → dotted quad, null for 0.0.0.0 (none) or a wrong length. */
    fun host(a: ByteArray): String? =
        if (a.size != 4 || a.all { it.toInt() == 0 }) null else a.joinToString(".") { (it.toInt() and 0xff).toString() }

    /** Pref "<client>=<ip>;…" → map. Malformed entries dropped. */
    fun parse(raw: String): Map<String, String> = raw.split(';').mapNotNull { e ->
        val i = e.indexOf('=')
        if (i <= 0 || i == e.length - 1) null else e.substring(0, i) to e.substring(i + 1)
    }.toMap()

    /** [raw] with [client] set to [host] (null = removed); null when nothing changes. */
    fun update(raw: String, client: String, host: String?): String? {
        val m = parse(raw).toMutableMap()
        if (m[client] == host) return null
        if (host == null) m.remove(client) else m[client] = host
        return m.toSortedMap().entries.joinToString(";") { "${it.key}=${it.value}" }
    }
}
