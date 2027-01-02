// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect

import org.kde.kdeconnect.Device
import java.security.MessageDigest

/**
 * One log line per notification that left the phone, under an id the computer logs too when its popup shows
 * (laptop `notif_trace.rs`): sent here but never there = lost on the way.
 */
object NotificationTrace {
    private val log = AppLog.tag("notif")

    /** Twin: `trace_id` in the laptop's notif_trace.rs. Hashed: the key can hold a chat id. */
    fun id(key: String): String =
        MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).take(4).joinToString("") { "%02x".format(it) }

    /** Send callback for one notification packet to [device]. */
    fun callback(device: Device, key: String, pkg: String, silent: Boolean) = object : Device.SendPacketStatusCallback() {
        private val what = "id=${id(key)} app=$pkg to=${device.name}${if (silent) " silent" else ""}"

        override fun onSuccess() = log.d("sent: $what at_ms=${System.currentTimeMillis()}")

        override fun onFailure(e: Throwable) {
            // Silent = the resend of what's already on the phone after a reconnect.
            if (silent) log.d("not sent: $what: $e") else log.w("not sent: $what", e)
        }
    }
}
