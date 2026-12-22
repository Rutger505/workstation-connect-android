// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.RemoteException
import com.rutger.workstationconnect.scrcpy.ScrcpyServer
import com.rutger.workstationconnect.scrcpy.ScreenHost
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Shizuku UserService: runs in a separate process as the shell uid (2000), which holds
 * TETHER_PRIVILEGED. Talks to TetheringManager (@SystemApi, so via reflection).
 * TetheringService checks that the caller package matches the calling uid, so the
 * context is rebased onto com.android.shell.
 */
class TetherControlService : ITetherControl.Stub {

    private val log = AppLog.tag("helper")
    private val shell: Context
    private var setupError = ""

    @Suppress("unused") // Shizuku < 13 path
    constructor() : this(systemContext())

    constructor(context: Context) {
        log.i("helper process start: uid=${Process.myUid()} pid=${Process.myPid()}")
        runCatching { HiddenApiBypass.addHiddenApiExemptions("") }
            .onFailure { setupError += "hiddenapi: ${describe(it)}; "; log.e("hidden api exemption failed", it) }
        shell = runCatching { asShell(context) }
            .onSuccess { log.d("context rebased onto $SHELL") }
            .getOrElse { setupError += "asShell: ${describe(it)}; "; log.e("asShell failed, tethering calls will likely be refused", it); context }
        runCatching { initBluetoothFramework() }
            .onFailure { setupError += "bluetooth: ${describe(it)}; "; log.e("bluetooth framework init failed, btRelease and btConnect will fail", it) }
    }

    /** Before the first BluetoothManager: the context caches it with whatever adapter it got. */
    private fun initBluetoothFramework() {
        val initializer = Class.forName("android.bluetooth.BluetoothFrameworkInitializer")
        if (initializer.getMethod("getBluetoothServiceManager").invoke(null) != null) return
        // Normally set by ActivityThread.initializeMainlineModules(), which this app_process never runs:
        // without it BluetoothManager.getAdapter() returns null
        val serviceManager = Class.forName("android.os.BluetoothServiceManager")
        initializer.getMethod("setBluetoothServiceManager", serviceManager).invoke(null, serviceManager.getConstructor().newInstance())
        log.d("bluetooth framework initialized")
    }

    private val manager: Any get() = shell.getSystemService("tethering") ?: error("tethering service unavailable")
    private val managerClass = Class.forName("android.net.TetheringManager")

    override fun whoami(): String =
        "uid=${Process.myUid()} pid=${Process.myPid()} sdk=${Build.VERSION.SDK_INT} " +
            "build=${Build.DISPLAY} pkg=${shell.opPackageName}" +
            (if (setupError.isEmpty()) "" else " SETUP ERRORS: $setupError")

    override fun startHotspot(): String {
        log.i("startHotspot")
        val exempt = startOnce(WIFI, exemptFromEntitlement = true)
        if (exempt.ok) return "OK ${exempt.line}"
        log.w("exempt start failed (${exempt.line}): retry without the entitlement exemption")
        val plain = startOnce(WIFI, exemptFromEntitlement = false)
        return if (plain.ok) "OK ${plain.line}" else "FAIL exempt[${exempt.line}] plain[${plain.line}]".also { log.e("startHotspot: $it") }
    }

    override fun stopHotspot(): String = runCatching {
        log.i("stopHotspot")
        val t0 = System.nanoTime()
        managerClass.getMethod("stopTethering", Int::class.javaPrimitiveType).invoke(manager, WIFI)
        "OK stopTethering(wifi) in ${ms(t0)} ms".also { log.i(it) }
    }.getOrElse { log.e("stopTethering failed", it); "FAIL stopTethering: ${describe(it)}" }

    override fun shell(command: String): String = runCatching {
        val t0 = System.nanoTime()
        val p = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        val code = p.waitFor()
        log.i("shell: $command → exit $code in ${ms(t0)} ms") // output only in the caller's line (shortened)
        "exit $code${if (out.isEmpty()) "" else ": $out"}"
    }.getOrElse { log.e("shell: $command failed", it); "FAIL ${describe(it)}" }

    override fun takeLog(): String = AppLog.take().joinToString("\n")

    // Clipboard watcher (ClipWatch): shell uid reads all logs, no Android 13+ logcat consent prompt.
    private var clipWatch: LogcatWatcher? = null
    @Volatile private var clipCallback: IClipWatchCallback? = null

    @Synchronized
    override fun startClipWatch(packageName: String, callback: IClipWatchCallback): String {
        try {
            callback.asBinder().linkToDeath({ onAppGone(callback) }, 0)
        } catch (e: RemoteException) {
            log.w("clip watch: app process already gone", e)
            return "FAIL app process gone"
        }
        clipCallback = callback
        if (clipWatch?.alive == true) return "OK already running, callback replaced".also { log.i("clip watch: $it") }
        log.i("clip watch: start for $packageName")
        clipWatch = LogcatWatcher("shizuku", packageName, log, restart = true, onMatch = ::deliverClip, onEvent = ::notifyLog)
            .also { it.start() }
        return "OK started"
    }

    private fun deliverClip() {
        val cb = clipCallback ?: return log.d("clip watch: match without app callback, dropped")
        try {
            cb.onClipboardAccess()
        } catch (e: RemoteException) {
            log.w("clip watch: app callback failed", e)
            onAppGone(cb)
        }
    }

    /** Tells the app to pull our log lines (oneway, best effort: the app also pulls after every call). */
    private fun notifyLog() {
        val cb = clipCallback ?: return
        try {
            cb.onLog()
        } catch (e: RemoteException) {
            log.d("clip watch: log notify failed: ${e.javaClass.simpleName}")
        }
    }

    @Synchronized
    private fun onAppGone(cb: IClipWatchCallback) {
        if (clipCallback?.asBinder() !== cb.asBinder()) return log.d("clip watch: old app callback died (already replaced)")
        clipCallback = null
        clipWatch?.stop("app process gone")
        clipWatch = null
    }

    // scrcpy spike (scrcpy/ScrcpyServer.kt)
    private val scrcpy = ScrcpyServer()
    override fun scrcpySpike(apkPath: String, windowMs: Long): String = scrcpy.spike(apkPath, windowMs)
    override fun scrcpyStart(apkPath: String): String = scrcpy.start(apkPath)
    override fun scrcpyStop(): String = scrcpy.stop()

    // Screen session (scrcpy/ScreenHost)
    private val screen = ScreenHost()
    override fun screenOpen(session: Int, key: ByteArray, callback: IScreenCallback): String = screen.open(session, key, callback)
    override fun screenClose(reason: String): String = screen.close(reason)

    override fun btRelease(mac: String): String = runCatching {
        val adapter = shell.getSystemService(BluetoothManager::class.java)?.adapter ?: return "FAIL no Bluetooth adapter"
        val device = adapter.getRemoteDevice(mac)
        if (!isConnected(device)) return "OK not-connected".also { log.d("btRelease $mac: not connected") }
        val t0 = System.nanoTime()
        val code = BluetoothDevice::class.java.getMethod("disconnect").invoke(device) as Int
        if (code != BT_SUCCESS) return "FAIL disconnect returned $code".also { log.w("btRelease $mac: $it") }
        val deadline = t0 + BT_RELEASE_TIMEOUT_MS * 1_000_000
        while (isConnected(device) && System.nanoTime() < deadline) Thread.sleep(BT_POLL_MS)
        if (isConnected(device)) "FAIL still connected after ${BT_RELEASE_TIMEOUT_MS / 1000}s".also { log.w("btRelease $mac: $it") }
        else "OK released".also { log.i("btRelease $mac: released in ${ms(t0)} ms") }
    }.getOrElse { log.e("btRelease $mac failed", it); "FAIL ${describe(it)}" }

    override fun btConnect(mac: String): String = runCatching {
        val adapter = shell.getSystemService(BluetoothManager::class.java)?.adapter ?: return "FAIL no Bluetooth adapter"
        val code = BluetoothDevice::class.java.getMethod("connect").invoke(adapter.getRemoteDevice(mac)) as Int
        if (code == BT_SUCCESS) "OK connecting".also { log.d("btConnect $mac: $it") }
        else "FAIL connect returned $code".also { log.w("btConnect $mac: $it") }
    }.getOrElse { log.e("btConnect $mac failed", it); "FAIL ${describe(it)}" }

    private fun isConnected(device: BluetoothDevice): Boolean =
        BluetoothDevice::class.java.getMethod("isConnected").invoke(device) as Boolean

    override fun destroy() {
        log.i("destroy: helper process exits")
        clipWatch?.stop("helper destroyed")
        screen.close("helper destroyed")
        scrcpy.stop()
        exitProcess(0)
    }

    private class Result(val ok: Boolean, val line: String)

    private fun startOnce(type: Int, exemptFromEntitlement: Boolean): Result = runCatching {
        val builderClass = Class.forName("android.net.TetheringManager\$TetheringRequest\$Builder")
        val builder = builderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(type)
        if (exemptFromEntitlement) {
            builderClass.getMethod("setExemptFromEntitlementCheck", Boolean::class.javaPrimitiveType)
                .invoke(builder, true)
        }
        val request = builderClass.getMethod("build").invoke(builder)

        val callbackClass = Class.forName("android.net.TetheringManager\$StartTetheringCallback")
        val latch = CountDownLatch(1)
        var outcome = "timeout after ${START_TIMEOUT_MS} ms"
        var ok = false
        val callback = Proxy.newProxyInstance(callbackClass.classLoader, arrayOf(callbackClass)) { _, m, args ->
            when (m.name) {
                "onTetheringStarted" -> { ok = true; outcome = "started"; latch.countDown() }
                "onTetheringFailed" -> {
                    val code = args?.firstOrNull() as? Int
                    outcome = "failed error=$code ${ERRORS[code] ?: "?"}"
                    latch.countDown()
                }
                else -> log.d("tethering callback ${m.name} ignored")
            }
            null
        }

        val t0 = System.nanoTime()
        managerClass.getMethod(
            "startTethering",
            Class.forName("android.net.TetheringManager\$TetheringRequest"),
            Executor::class.java,
            callbackClass,
        ).invoke(manager, request, Executor { it.run() }, callback)
        if (!latch.await(START_TIMEOUT_MS, TimeUnit.MILLISECONDS)) log.w("startTethering: no callback within $START_TIMEOUT_MS ms")
        val tag = if (exemptFromEntitlement) "exempt" else "plain"
        Result(ok, "wifi $tag: $outcome in ${ms(t0)} ms").also { if (ok) log.i(it.line) else log.w(it.line) }
    }.getOrElse {
        log.e("startTethering (${if (exemptFromEntitlement) "exempt" else "plain"}) threw", it)
        Result(false, describe(it))
    }

    private companion object {
        const val SHELL = "com.android.shell"
        const val WIFI = 0 // TetheringManager.TETHERING_WIFI
        const val START_TIMEOUT_MS = 20_000L
        const val BT_SUCCESS = 0 // BluetoothStatusCodes.SUCCESS
        const val BT_RELEASE_TIMEOUT_MS = 4_000L
        const val BT_POLL_MS = 100L

        val ERRORS = mapOf(
            0 to "NO_ERROR", 1 to "UNKNOWN_IFACE", 2 to "SERVICE_UNAVAIL", 3 to "UNSUPPORTED",
            4 to "UNAVAIL_IFACE", 5 to "INTERNAL_ERROR", 6 to "TETHER_IFACE_ERROR",
            7 to "UNTETHER_IFACE_ERROR", 8 to "ENABLE_FORWARDING_ERROR", 9 to "DISABLE_FORWARDING_ERROR",
            10 to "IFACE_CFG_ERROR", 11 to "PROVISIONING_FAILED", 12 to "DHCPSERVER_ERROR",
            13 to "ENTITLEMENT_UNKNOWN", 14 to "NO_CHANGE_TETHERING_PERMISSION",
            15 to "NO_ACCESS_TETHERING_PERMISSION", 16 to "UNKNOWN_TYPE", 17 to "UNKNOWN_REQUEST",
            18 to "DUPLICATE_REQUEST", 19 to "BLUETOOTH_SERVICE_PENDING", 20 to "SOFT_AP_CALLBACK_PENDING",
        )

        fun ms(t0: Long) = (System.nanoTime() - t0) / 1_000_000
        fun describe(t: Throwable): String {
            val root = generateSequence(t) { it.cause }.last()
            return "${root.javaClass.simpleName}: ${root.message}"
        }

        @SuppressLint("PrivateApi")
        fun systemContext(): Context {
            val at = Class.forName("android.app.ActivityThread")
            val thread = at.getMethod("systemMain").invoke(null)
            return at.getMethod("getSystemContext").invoke(thread) as Context
        }

        @SuppressLint("DiscouragedPrivateApi")
        fun asShell(context: Context): Context {
            val shell = context.createPackageContext(SHELL, 0)
            val field = shell.javaClass.getDeclaredField("mAttributionSource").apply { isAccessible = true }
            val source = field.get(shell)
            field.set(shell, source.javaClass.getMethod("withPackageName", String::class.java).invoke(source, SHELL))
            return shell
        }
    }
}
