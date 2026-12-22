// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import com.rutger.workstationconnect.logs.LogUpload
import com.rutger.workstationconnect.update.Updater
import org.kde.kdeconnect.Device
import org.kde.kdeconnect.KdeConnect
import org.kde.kdeconnect.ui.SettingsFragment
import org.kde.kdeconnect_tp.R

/**
 * Entry point for everything workstation-connect adds to KDE Connect. Upstream's KdeConnect
 * Application calls [isHelperProcess] + [init]; keep upstream hooks to those two calls.
 */
object WorkstationConnect {
    private const val PREFS = "workstation-connect"
    private val log = AppLog.tag("app")

    /** Shizuku's UserService process (":tether") also creates the Application: skip all app init there. */
    fun isHelperProcess(app: Application): Boolean {
        val name = Application.getProcessName()
        // helper: AppLog is memory-only there; the main process pulls these lines via ITetherControl.takeLog
        return (name != app.packageName).also { if (it) AppLog.i("helper", "process $name: app init skipped") }
    }

    fun init(app: Application) {
        val t0 = System.currentTimeMillis()
        PrefsMigration.run(app) // before anything reads prefs or the log file
        AppLog.init(app)
        LogUpload.init(app) // crash handler early
        Tether.init(app)
        Clipboard.init(app)
        forceKdeBluetooth(app)
        forceNoKeepWatching(app)
        if (linkEnabled(app)) LinkService.start(app) else log.i("bluetooth link off (setting): not started")
        Updater.init(app)
        Diag.init(app)
        Pairing.init(app)
        Tether.restoreAfterUpdate()
        log.i("init done in ${System.currentTimeMillis() - t0} ms")
    }

    /** KDE Connect's own Bluetooth backend (trackpad etc. without shared wifi) is always on; no toggle. Before BackgroundService starts. */
    private fun forceKdeBluetooth(c: Context) {
        val p = PreferenceManager.getDefaultSharedPreferences(c)
        if (p.getBoolean(SettingsFragment.KEY_BLUETOOTH_ENABLED, false)) return
        p.edit().putBoolean(SettingsFragment.KEY_BLUETOOTH_ENABLED, true).apply()
        log.i("KDE Connect over bluetooth: forced on")
    }

    // strong ref: SharedPreferences holds listeners weakly
    private var keepWatchingGuard: SharedPreferences.OnSharedPreferenceChangeListener? = null

    /**
     * Upstream MPRIS "continue playing" notification (laptop media with an http URL paused) is never wanted: pref forced off
     * at start and whenever something turns it back on. Key + default true live in MprisPlugin (APP_WIDE = default prefs).
     */
    private fun forceNoKeepWatching(c: Context) {
        val p = PreferenceManager.getDefaultSharedPreferences(c)
        val key = c.getString(R.string.mpris_keepwatching_key)
        fun enforce(why: String) {
            if (!p.getBoolean(key, true)) return
            p.edit().putBoolean(key, false).apply()
            log.i("mpris continue-playing notification: forced off ($why)")
        }
        enforce("start")
        keepWatchingGuard = SharedPreferences.OnSharedPreferenceChangeListener { _, k -> if (k == key) enforce("changed") }
            .also(p::registerOnSharedPreferenceChangeListener)
    }

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Bluetooth link (auto hotspot) on; survives reboots. */
    fun linkEnabled(c: Context) = prefs(c).getBoolean("enabled", false)
    fun setLinkEnabled(c: Context, on: Boolean) {
        log.i("bluetooth link setting: ${if (on) "on" else "off"}")
        prefs(c).edit().putBoolean("enabled", on).apply()
    }

    /** The laptop: the chosen paired device, else the first paired one. */
    fun laptop(c: Context): Device? {
        val paired = KdeConnect.getInstance().devices.values.filter { it.isPaired }
        val chosen = prefs(c).getString("laptop", null)
        return paired.firstOrNull { it.deviceId == chosen } ?: paired.minByOrNull { it.name }
    }

    fun setLaptop(c: Context, deviceId: String) {
        log.i("laptop chosen: ${KdeConnect.getInstance().devices[deviceId]?.name ?: "?"} ($deviceId)")
        prefs(c).edit().putString("laptop", deviceId).apply()
    }
}

/**
 * Restarts the Bluetooth link after a reboot or an update (the process got killed; nobody opens the app).
 * Both broadcasts exempt us from the background FGS-start ban; Application.onCreate already tried
 * (LinkService.start is a no-op when running). Shizuku won't run after a reboot until wireless
 * debugging is started again; after an update it rebinds via Tether.init (new UserService version) and
 * Tether.restoreAfterUpdate turns the hotspot back on if the laptop wanted it before the install.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return AppLog.d("app", "boot receiver: $action ignored")
        AppLog.i("app", "${action.substringAfterLast('.')}: link ${if (WorkstationConnect.linkEnabled(context)) "starting" else "off"}")
        if (WorkstationConnect.linkEnabled(context)) LinkService.start(context)
        if (action == Intent.ACTION_MY_PACKAGE_REPLACED) Tether.restoreAfterUpdate() // no-op if WorkstationConnect.init did it
    }
}
