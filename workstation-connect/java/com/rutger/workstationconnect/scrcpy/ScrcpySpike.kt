// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect.scrcpy

import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.rutger.workstationconnect.AppLog
import com.rutger.workstationconnect.ITetherControl
import com.rutger.workstationconnect.Tether
import com.rutger.workstationconnect.logs.LogUpload
import com.rutger.workstationconnect.logs.LogUploadLogic.Reason

/**
 * scrcpy feasibility spike, app side (LogActivity "scrcpy-test" button): can the Shizuku helper (shell uid) run
 * scrcpy-server without adb, and can the app process itself connect to its socket (SELinux)? Verdicts as
 * AppLog tag "scrcpy" ("verdict shell-uid:", "verdict app-uid:", "verdict tcp-listen"), then a log upload (reason scrcpy-spike).
 */
object ScrcpySpike {
    private val log = AppLog.tag("scrcpy")
    @Volatile var running = false
        private set

    /** Background thread; [done] gets a short summary (any thread). */
    fun run(context: Context, done: (String) -> Unit) {
        if (running) return done("loopt al").also { log.d("spike: already running, ignored") }
        running = true
        val apk = context.applicationInfo.sourceDir
        Thread({
            val summary = try { runBlocking(apk) } catch (e: Exception) { log.e("spike crashed", e); "FAIL ${e.javaClass.simpleName}" }
            running = false
            done(summary)
        }, "scrcpy-spike").start()
    }

    private fun runBlocking(apk: String): String {
        log.i("spike requested: sdk=${Build.VERSION.SDK_INT} scrcpy-server ${ScrcpyProbe.VERSION}")
        val helper = Tether.helper ?: return "FAIL no shizuku helper".also {
            log.e("verdict shell-uid: FAIL stage=no shizuku helper (running=${Tether.shizukuRunning} allowed=${Tether.shizukuAllowed})")
            upload()
        }
        val shellVerdict = try {
            helper.scrcpySpike(apk, WINDOW_MS)
        } catch (e: Exception) {
            log.e("verdict shell-uid: FAIL stage=helper call", e); "FAIL helper call"
        } finally {
            Tether.pullHelperLog()
        }
        val appVerdict = appUidTest(helper, apk)
        upload()
        return "shell: ${shellVerdict.substringAfter(": ").take(60)}\napp: ${appVerdict.take(60)}"
    }

    /** Server started by the helper, socket read from this (app uid) process. */
    private fun appUidTest(helper: ITetherControl, apk: String): String {
        val started = try { helper.scrcpyStart(apk) } catch (e: Exception) { log.e("app-uid: scrcpyStart failed", e); "FAIL helper call" }
        Tether.pullHelperLog()
        if (!started.startsWith("OK")) return verdict("FAIL stage=server start: $started")
        val name = started.substringAfter("socket=").trim()
        val t0 = SystemClock.elapsedRealtime()
        var connectError: Exception? = null
        val r = ScrcpyServer.connect(name) { connectError = it }?.use { sock ->
            log.i("app-uid: connected to $name after ${SystemClock.elapsedRealtime() - t0} ms")
            sock.soTimeout = ScrcpyServer.READ_TIMEOUT_MS
            try {
                ScrcpyProbe.read(sock.inputStream, t0, APP_WINDOW_MS, SystemClock::elapsedRealtime) { log.d("app-uid stream: $it") }
            } catch (e: Exception) {
                log.e("app-uid read failed", e); ScrcpyProbe.Result("meta", "${e.javaClass.simpleName}: ${e.message}")
            }
        }
        val stopped = try { helper.scrcpyStop() } catch (e: Exception) { log.e("app-uid: scrcpyStop failed", e); "stop failed" }
        Tether.pullHelperLog()
        if (r == null) {
            log.w("app-uid: connect to $name failed", connectError)
            return verdict("FAIL stage=socket connect (${connectError?.javaClass?.simpleName}: ${connectError?.message}); $stopped")
        }
        return verdict(if (r.ok) r.summary() else "${r.summary()}; $stopped")
    }

    private fun verdict(text: String) = text.also { if (it.startsWith("OK")) log.i("verdict app-uid: $it") else log.e("verdict app-uid: $it") }

    private fun upload() {
        val r = runCatching { LogUpload.uploadNow(Reason.SCRCPY_SPIKE, "scrcpy spike ${ScrcpyProbe.VERSION}") }
        r.onFailure { log.w("spike: log upload failed", it) }.onSuccess { log.i("spike: log upload ${if (it != null) "done" else "had nothing new"}") }
    }

    private const val WINDOW_MS = 5_000L
    private const val APP_WINDOW_MS = 3_000L
}
