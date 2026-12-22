// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect.bluetooth

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothLeAudio
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import com.rutger.workstationconnect.AppLog
import com.rutger.workstationconnect.Proto
import com.rutger.workstationconnect.Tether
import com.rutger.workstationconnect.bluetooth.BluetoothTakeoverLogic.Attempt
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The phone connects a Bluetooth audio device (tapped in Android's own Bluetooth settings) that a laptop holds: most
 * refuse a second host. When the attempt doesn't come up, ask the laptops to drop it ([Proto.MSG_BT_RELEASE_REQUEST])
 * and connect it through the Shizuku helper. Counterpart of [BluetoothRelease].
 */
object BluetoothTakeover {
    private class Reply(val laptop: String, val req: Byte, val status: Int)

    private val log = AppLog.tag("bttakeover")
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "workstation-connect-bttakeover") }
    private val states = ConcurrentHashMap<String, Map<String, Int>>() // address → profile action → state
    private val laptopAskedAt = ConcurrentHashMap<String, Long>()
    private val busy: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val replies = LinkedBlockingQueue<Reply>()
    @Volatile private var bluetoothOnAt: Long? = null
    @Volatile private var askLaptops: ((ByteArray) -> Int)? = null
    private var nextReq = 0 // worker thread

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
            val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED)
            profileChanged(device.address, intent.action ?: return, state)
        }
    }

    /** [send] writes a frame to every connected laptop and returns how many there are; any thread. */
    fun start(c: Context, send: (ByteArray) -> Int) {
        askLaptops = send
        c.registerReceiver(receiver, IntentFilter().apply {
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothLeAudio.ACTION_LE_AUDIO_CONNECTION_STATE_CHANGED)
        }, Context.RECEIVER_EXPORTED)
    }

    fun stop(c: Context) {
        askLaptops = null
        states.clear()
        runCatching { c.unregisterReceiver(receiver) }.onFailure { log.w("unregister receiver", it) }
    }

    fun bluetoothTurnedOn() {
        states.clear()
        bluetoothOnAt = SystemClock.elapsedRealtime()
    }

    /** A laptop wants [address] itself: don't take it back, stop a takeover that's still running. */
    fun laptopTakes(address: String) {
        laptopAskedAt[address] = SystemClock.elapsedRealtime()
    }

    /** Laptop cmd [Proto.CMD_BT_RELEASE_REPLY]. */
    fun reply(laptop: String, req: Byte, status: Int) {
        replies.add(Reply(laptop, req, status))
    }

    private fun profileChanged(address: String, profile: String, state: Int) {
        val before = states[address].orEmpty()
        states[address] = before + (profile to state)
        log.d("$address ${profile.substringAfter("bluetooth.").substringBefore(".profile")}: ${STATE_NAMES[state] ?: state}")
        if (state != BluetoothProfile.STATE_CONNECTING || BluetoothProfile.STATE_CONNECTED in before.values) return
        val now = SystemClock.elapsedRealtime()
        BluetoothTakeoverLogic.skipReason(now, bluetoothOnAt, laptopAskedAt[address])?.let { return log.d("$address connecting, laptops not asked: $it") }
        if (!busy.add(address)) return
        worker.execute {
            try {
                takeOver(address, now)
            } catch (e: Exception) {
                log.e("takeover of $address failed", e)
            } finally {
                busy.remove(address)
            }
        }
    }

    private fun takeOver(address: String, startedAt: Long) {
        while (true) {
            when (attempt(address, startedAt)) {
                Attempt.CONNECTED -> return log.d("$address connected by itself")
                Attempt.WAIT -> Thread.sleep(POLL_MS)
                Attempt.STUCK -> break
            }
        }
        if (!release(address)) return
        val releasedAt = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - releasedAt < CONNECT_MS) {
            if (isConnected(address)) return log.i("$address taken over from the laptop in ${SystemClock.elapsedRealtime() - startedAt} ms")
            if ((laptopAskedAt[address] ?: 0) > startedAt) return log.i("takeover of $address stopped: a laptop wants it back")
            if (BluetoothProfile.STATE_CONNECTING !in states[address].orEmpty().values) connect(address)
            Thread.sleep(RETRY_MS)
        }
        log.w("$address released by the laptop, but not connected within ${CONNECT_MS / 1000} s")
    }

    private fun attempt(address: String, startedAt: Long) =
        BluetoothTakeoverLogic.attempt(states[address].orEmpty().values, SystemClock.elapsedRealtime() - startedAt)

    private fun isConnected(address: String) = BluetoothProfile.STATE_CONNECTED in states[address].orEmpty().values

    /** True once a laptop dropped the device. */
    private fun release(address: String): Boolean {
        val req = nextReq++.toByte()
        replies.clear()
        val asked = askLaptops?.invoke(Proto.btReleaseRequest(req, address)) ?: 0
        if (asked == 0) return false.also { log.d("$address doesn't connect, no laptop connected to ask") }
        log.i("$address doesn't connect: asked $asked laptop(s) to release it (req $req)")
        val deadline = SystemClock.elapsedRealtime() + REPLY_MS
        var answered = 0
        while (answered < asked) {
            val reply = replies.poll(deadline - SystemClock.elapsedRealtime(), TimeUnit.MILLISECONDS)
                ?: return false.also { log.w("release of $address req $req: $answered of $asked laptop(s) answered within ${REPLY_MS / 1000} s (old laptop app?)") }
            if (reply.req != req) continue
            answered++
            when (reply.status) {
                Proto.BT_RELEASED -> return true.also { log.i("${reply.laptop} released $address") }
                Proto.BT_NOT_CONNECTED -> log.d("${reply.laptop} doesn't hold $address")
                else -> log.w("${reply.laptop} failed to release $address (status ${reply.status})")
            }
        }
        return false
    }

    private fun connect(address: String) {
        val helper = Tether.helper ?: return log.w("connect $address: no shizuku helper")
        val res = try {
            helper.btConnect(address)
        } catch (e: Exception) { // RemoteException, helper died mid-call
            return log.e("connect $address: helper call failed", e)
        }
        Tether.pullHelperLog()
        if (!res.startsWith("OK")) log.w("connect $address: $res")
    }

    private val STATE_NAMES = mapOf(
        BluetoothProfile.STATE_DISCONNECTED to "disconnected", BluetoothProfile.STATE_CONNECTING to "connecting",
        BluetoothProfile.STATE_CONNECTED to "connected", BluetoothProfile.STATE_DISCONNECTING to "disconnecting",
    )
    private const val POLL_MS = 100L
    private const val RETRY_MS = 1_000L
    private const val REPLY_MS = 8_000L
    private const val CONNECT_MS = 20_000L
}
