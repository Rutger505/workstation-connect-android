// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect.bluetooth

import android.os.SystemClock
import com.rutger.workstationconnect.AppLog
import com.rutger.workstationconnect.Proto
import com.rutger.workstationconnect.Tether
import java.util.concurrent.Executors

/**
 * Laptop cmd [Proto.CMD_BT_RELEASE]: the laptop is about to connect a Bluetooth device (speaker, headset) the phone
 * may hold, so the Shizuku helper disconnects it from the phone first. Reply goes back on the asking link.
 */
object BluetoothRelease {
    private val log = AppLog.tag("btrelease")
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "workstation-connect-btrelease") } // helper call blocks up to ~4 s

    /** Any thread. [send] writes a frame to the laptop that asked (its own writer thread). */
    fun request(laptop: String, req: Byte, mac: ByteArray, send: (ByteArray) -> Unit) {
        val address = Proto.macString(mac)
        BluetoothTakeover.laptopTakes(address)
        worker.execute { release(laptop, req, address, send) }
    }

    private fun release(laptop: String, req: Byte, address: String, send: (ByteArray) -> Unit) {
        val t0 = SystemClock.elapsedRealtime()
        val r = req.toInt() and 0xff
        log.d("release of $address requested by $laptop (req $r)")
        val helper = Tether.helper ?: run {
            log.w("release of $address req $r: no shizuku helper")
            return send(Proto.btReleaseReply(req, Proto.BT_NO_HELPER))
        }
        val res = try {
            helper.btRelease(address)
        } catch (e: Exception) { // RemoteException, helper died mid-call
            log.e("release of $address req $r: helper call failed", e)
            "FAIL helper call: ${e.javaClass.simpleName}"
        }
        Tether.pullHelperLog()
        val ms = SystemClock.elapsedRealtime() - t0
        when {
            res == "OK released" -> {
                log.i("released $address for $laptop in $ms ms")
                send(Proto.btReleaseReply(req, Proto.BT_RELEASED))
            }
            res == "OK not-connected" -> {
                log.d("$address not connected on the phone, nothing to release ($laptop, $ms ms)")
                send(Proto.btReleaseReply(req, Proto.BT_NOT_CONNECTED))
            }
            else -> {
                val reason = res.removePrefix("FAIL ")
                log.w("release of $address for $laptop failed after $ms ms: $reason")
                send(Proto.btReleaseReply(req, Proto.BT_FAILED, reason))
            }
        }
    }
}
