// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import org.kde.kdeconnect.helpers.NotificationHelper

/**
 * Warns before Battery Saver turns on: on a Pixel with Extreme Battery Saver it pauses this app and stops
 * the hotspot, so the laptop's internet drops without notice (a paused app can't post anything, and its
 * notifications get hidden). Owned by [LinkService] (main thread). Not ongoing on purpose: KDE Connect's
 * NotificationsPlugin forwards it to the laptop (it skips ongoing ones), and that copy outlives the pause.
 */
class BatterySaver(private val c: Context, private val inUse: () -> Boolean) {
    private val log = AppLog.tag("battery")
    private val main = Handler(Looper.getMainLooper())
    private val logic = BatterySaverLogic()
    private var level = -1
    private var plugged = false
    private var powerSave = false
    private var trigger = BatterySaverLogic.FALLBACK_TRIGGER
    private var lastSkip: String? = null
    private var triggerLogged = false
    private var started = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_BATTERY_CHANGED -> {
                    val raw = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                    level = if (raw >= 0 && scale > 0) raw * 100 / scale else -1
                    plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
                }
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> readPowerSave()
            }
            evaluate()
        }
    }

    private val settingsObserver = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) { readTrigger(); evaluate() }
    }

    fun start() {
        if (started) return
        started = true
        readTrigger()
        readPowerSave()
        runCatching {
            Settings.Global.getUriFor(KEY_TRIGGER_LEVEL)?.let { c.contentResolver.registerContentObserver(it, false, settingsObserver) }
            Settings.Global.getUriFor(KEY_AUTO_MODE)?.let { c.contentResolver.registerContentObserver(it, false, settingsObserver) }
        }.onFailure { log.w("battery saver settings observer not registered, trigger level read once", it) }
        // Sticky: delivers the current battery state right away
        c.registerReceiver(receiver, IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }, Context.RECEIVER_EXPORTED)
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching { c.unregisterReceiver(receiver) }.onFailure { log.w("unregister battery receiver", it) }
        runCatching { c.contentResolver.unregisterContentObserver(settingsObserver) }.onFailure { log.w("unregister settings observer", it) }
        if (logic.shown != null) {
            log.i("battery saver warning cleared (link service stopped)")
            logic.reset()
        }
        nm().cancel(NOTIFICATION_ID)
    }

    /** Main thread. Also called by [LinkService] when hotspot/link use changes. */
    fun evaluate() {
        if (!started) return
        when (val d = logic.update(BatterySaverLogic.Input(level, plugged, powerSave, trigger, inUse()))) {
            is BatterySaverLogic.Decision.Show -> { lastSkip = null; show(d) }
            is BatterySaverLogic.Decision.Clear -> {
                lastSkip = null
                log.i("battery saver warning cleared: ${d.why}")
                nm().cancel(NOTIFICATION_ID)
            }
            is BatterySaverLogic.Decision.Skip -> {
                if (lastSkip != d.why) log.d("battery saver warning skipped: ${d.why}")
                lastSkip = d.why
            }
            BatterySaverLogic.Decision.None -> {}
        }
    }

    private fun show(d: BatterySaverLogic.Decision.Show) {
        val tailscale = Tailscale.maybeInstalled(c)
        log.i("battery saver warning ${if (d.alert) "shown" else "updated"}: ${d.warning} (${d.why}" +
            "${if (tailscale) ", mentions tailscale" else ", tailscale not installed"})")
        val (title, text) = BatterySaverLogic.texts(d.warning, d.level, trigger, tailscale)
        // Tap opens the app: once paused, opening it is where Android offers to unpause
        val launch = c.packageManager.getLaunchIntentForPackage(c.packageName)
        if (launch == null) log.w("battery saver warning: no launch intent, notification has no tap action")
        val open = launch?.let {
            PendingIntent.getActivity(c, 2, it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        // Escalation should alert again: setOnlyAlertOnce silences updates of a still-visible notification
        if (d.alert) nm().cancel(NOTIFICATION_ID)
        runCatching {
            nm().notify(NOTIFICATION_ID, Notification.Builder(c, NotificationHelper.Channels.HIGHPRIORITY)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .build())
        }.onFailure { log.w("battery saver warning not posted", it) }
    }

    private fun readPowerSave() {
        val now = runCatching { c.getSystemService(PowerManager::class.java).isPowerSaveMode }
            .onFailure { log.w("power save mode unreadable, assuming off", it) }.getOrDefault(false)
        if (now != powerSave) log.i("battery saver ${if (now) "on" else "off"}")
        powerSave = now
    }

    /** Both keys are @Readable hidden Settings.Global keys: readable without Shizuku. */
    private fun readTrigger() {
        val cr = c.contentResolver
        val setting = runCatching { Settings.Global.getInt(cr, KEY_TRIGGER_LEVEL, 0) }
            .onFailure { log.w("$KEY_TRIGGER_LEVEL unreadable", it) }.getOrNull()
        val mode = runCatching { Settings.Global.getInt(cr, KEY_AUTO_MODE, 0) }
            .onFailure { log.w("$KEY_AUTO_MODE unreadable", it) }.getOrNull()
        val resolved = BatterySaverLogic.trigger(setting, mode)
        if (resolved != trigger || !triggerLogged) {
            triggerLogged = true
            log.d("battery saver trigger ${resolved}% (setting=$setting mode=$mode${if (resolved != setting) ", fallback" else ""})")
        }
        trigger = resolved
    }

    private fun nm() = c.getSystemService(NotificationManager::class.java)

    companion object {
        const val NOTIFICATION_ID = 7703
        private const val KEY_TRIGGER_LEVEL = "low_power_trigger_level" // Settings.Global.LOW_POWER_MODE_TRIGGER_LEVEL
        private const val KEY_AUTO_MODE = "automatic_power_save_mode" // Settings.Global.AUTOMATIC_POWER_SAVE_MODE
    }
}

/** Pure decision logic for [BatterySaver] (JVM-tested). */
class BatterySaverLogic(private val margin: Int = MARGIN) {
    /** Ordered by severity. ACT_NOW = asks to charge, SAVER_ON = pause imminent. */
    enum class Warning { ACT_NOW, SAVER_ON }

    /** [level] percent or -1 unknown; [inUse] = hotspot wanted/on or a laptop connected over the link. */
    data class Input(val level: Int, val plugged: Boolean, val powerSave: Boolean, val trigger: Int, val inUse: Boolean)

    sealed interface Decision {
        /** Post/update the notification; [alert] = new or more severe (sound/heads-up again). */
        data class Show(val warning: Warning, val level: Int, val alert: Boolean, val why: String) : Decision
        data class Clear(val why: String) : Decision
        /** Would warn, but nothing uses the hotspot or link. */
        data class Skip(val why: String) : Decision
        data object None : Decision
    }

    var shown: Warning? = null; private set
    private var shownLevel = -1

    fun reset() { shown = null }

    fun update(i: Input): Decision {
        val (target, why) = when {
            i.plugged -> null to "charging" // Battery Saver turns off while charging
            i.powerSave -> Warning.SAVER_ON to "battery saver on"
            i.level < 0 -> return Decision.None
            i.level <= i.trigger + margin -> Warning.ACT_NOW to "battery ${i.level}% <= trigger ${i.trigger}% + $margin"
            else -> null to "battery ${i.level}% above trigger ${i.trigger}% + $margin"
        }
        val current = shown
        if (target == current) {
            // ACT_NOW's title shows the level; Battery Saver may never kick in (schedule off), so keep it current
            if (target != Warning.ACT_NOW || i.level == shownLevel) return Decision.None
            shownLevel = i.level
            return Decision.Show(target, i.level, alert = false, why)
        }
        if (target == null) { shown = null; return Decision.Clear(why) }
        val escalation = current == null || target > current
        // Not in use: no new warning; a visible one stays (link flapping must not re-alert) and may still downgrade
        if (escalation && !i.inUse) return Decision.Skip("$why, hotspot and link not in use")
        shown = target
        shownLevel = i.level
        return Decision.Show(target, i.level, escalation, why)
    }

    companion object {
        /** Warn (asks to charge) this many percent above Battery Saver's trigger level. */
        const val MARGIN = 1
        /** Pixel's usual schedule level; used when the percentage schedule is off/unreadable (Rutger saw 20%). */
        const val FALLBACK_TRIGGER = 20
        /** Settings.Global.AUTOMATIC_POWER_SAVE_MODE value for "based on percentage". */
        const val MODE_PERCENTAGE = 0

        /**
         * Notification title + text. [tailscale] installed: EBS pauses it too, killing KDE Connect over Tailscale.
         * Never suggest essential apps (Rutger's call).
         */
        fun texts(w: Warning, level: Int, trigger: Int, tailscale: Boolean): Pair<String, String> = when (w) {
            Warning.ACT_NOW -> "Batterij ${level}%: laptop-internet valt zo weg" to
                "Bij ${trigger}% pauzeert Extreme batterijbesparing Workstation Connect${if (tailscale) " en Tailscale" else ""}. Laad op."
            Warning.SAVER_ON -> "Batterijbesparing staat aan: laptop-internet kan wegvallen" to
                "Extreme batterijbesparing pauzeert Workstation Connect en stopt de hotspot. " +
                "Open de app en hef de pauze op, of sluit de oplader aan." +
                if (tailscale) " Tailscale wordt ook gepauzeerd (KDE Connect via Tailscale valt weg)." else ""
        }

        fun trigger(setting: Int?, mode: Int?): Int =
            if (setting != null && setting in 1..99 && (mode == null || mode == MODE_PERCENTAGE)) setting else FALLBACK_TRIGGER
    }
}
