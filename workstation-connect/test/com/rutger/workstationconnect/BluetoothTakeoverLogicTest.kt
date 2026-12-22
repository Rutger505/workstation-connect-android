// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect

import android.bluetooth.BluetoothProfile.STATE_CONNECTED
import android.bluetooth.BluetoothProfile.STATE_CONNECTING
import android.bluetooth.BluetoothProfile.STATE_DISCONNECTED
import com.rutger.workstationconnect.bluetooth.BluetoothTakeoverLogic.Attempt
import com.rutger.workstationconnect.bluetooth.BluetoothTakeoverLogic.attempt
import com.rutger.workstationconnect.bluetooth.BluetoothTakeoverLogic.skipReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class BluetoothTakeoverLogicTest {
    @Test fun refusedDeviceIsStuckAtOnce() = assertEquals(Attempt.STUCK, attempt(listOf(STATE_DISCONNECTED), 300))

    @Test fun unreachableDeviceIsStuckAfterGrace() {
        assertEquals(Attempt.WAIT, attempt(listOf(STATE_CONNECTING), 1_999))
        assertEquals(Attempt.STUCK, attempt(listOf(STATE_CONNECTING), 2_000))
    }

    @Test fun oneFailedProfileWaitsForTheOther() =
        assertEquals(Attempt.WAIT, attempt(listOf(STATE_DISCONNECTED, STATE_CONNECTING), 500))

    @Test fun anyConnectedProfileCounts() =
        assertEquals(Attempt.CONNECTED, attempt(listOf(STATE_CONNECTED, STATE_CONNECTING), 5_000))

    @Test fun userAttemptTakesTheDevice() {
        assertNull(skipReason(now = 5_000, bluetoothOnAt = null, laptopAskedAt = null))
        assertNull(skipReason(now = 100_000, bluetoothOnAt = 90_000, laptopAskedAt = 90_000))
    }

    @Test fun automaticReconnectAndLaptopConnectAreLeftAlone() {
        assertNotNull(skipReason(now = 100_000, bluetoothOnAt = 90_001, laptopAskedAt = null))
        assertNotNull(skipReason(now = 100_000, bluetoothOnAt = null, laptopAskedAt = 90_001))
    }
}
