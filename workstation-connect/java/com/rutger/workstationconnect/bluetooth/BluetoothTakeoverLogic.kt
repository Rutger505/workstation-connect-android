// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect.bluetooth

import android.bluetooth.BluetoothProfile

/** Decisions of [BluetoothTakeover]. Times are elapsedRealtime ms, null = never happened. */
object BluetoothTakeoverLogic {
    /** A free device connects within this; longer = most likely held by a laptop. */
    const val GRACE_MS = 2_000L
    /** Android reconnects the last devices by itself after Bluetooth turns on. */
    const val AUTO_CONNECT_MS = 10_000L
    /** The laptop connects the device right after asking us to drop it. */
    const val LAPTOP_CONNECTS_MS = 10_000L

    enum class Attempt { CONNECTED, WAIT, STUCK }

    /** Why a connect attempt starting [now] shouldn't take the device from a laptop; null = it should. */
    fun skipReason(now: Long, bluetoothOnAt: Long?, laptopAskedAt: Long?): String? = when {
        bluetoothOnAt != null && now - bluetoothOnAt < AUTO_CONNECT_MS -> "bluetooth just turned on, probably Android reconnecting"
        laptopAskedAt != null && now - laptopAskedAt < LAPTOP_CONNECTS_MS -> "a laptop is connecting it"
        else -> null
    }

    /** [states]: the device's audio profiles, as BluetoothProfile.STATE_*. */
    fun attempt(states: Collection<Int>, elapsedMs: Long): Attempt = when {
        BluetoothProfile.STATE_CONNECTED in states -> Attempt.CONNECTED
        BluetoothProfile.STATE_CONNECTING in states && elapsedMs < GRACE_MS -> Attempt.WAIT
        else -> Attempt.STUCK
    }
}
