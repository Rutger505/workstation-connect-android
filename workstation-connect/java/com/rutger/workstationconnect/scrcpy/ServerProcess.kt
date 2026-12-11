// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect.scrcpy

import android.os.SystemClock
import com.rutger.workstationconnect.AppLog
import java.util.concurrent.TimeUnit

/**
 * One scrcpy-server child (`app_process / com.genymobile.scrcpy.Server <args>`, CLASSPATH = [jarPath]) of the
 * Shizuku helper (shell uid). argv only, no shell: args can't inject commands. Output lines (stdout + stderr)
 * go to [onLine], then [onExit] with the exit code once the process ended (also after [stop]).
 */
class ServerProcess private constructor(private val p: Process, private val log: AppLog.Logger) {
    val startedAt = SystemClock.elapsedRealtime()
    val alive get() = p.isAlive

    /** SIGTERM, 2 s, SIGKILL. Returns the exit code (-999 unknown). Idempotent. */
    fun stop(): Int {
        if (p.isAlive) {
            p.destroy()
            if (!p.waitFor(2, TimeUnit.SECONDS)) { log.w("server ignored SIGTERM, killing"); p.destroyForcibly(); p.waitFor(2, TimeUnit.SECONDS) }
        }
        return exitCode()
    }

    fun exitCode(): Int = try { p.exitValue() } catch (e: IllegalThreadStateException) { -999 }

    companion object {
        /** Throws on spawn failure (IOException). */
        fun spawn(jarPath: String, args: List<String>, log: AppLog.Logger, onLine: (String) -> Unit, onExit: (Int) -> Unit): ServerProcess {
            val cmd = listOf("app_process", "/", "com.genymobile.scrcpy.Server") + args
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            pb.environment()["CLASSPATH"] = jarPath
            val sp = ServerProcess(pb.start(), log)
            log.i("server spawned (${args.size} args, version ${args.firstOrNull()})")
            log.d("server argv: ${args.joinToString(" ")}")
            Thread({ sp.pump(onLine, onExit) }, "scrcpy-server-out").apply { isDaemon = true }.start()
            return sp
        }
    }

    private fun pump(onLine: (String) -> Unit, onExit: (Int) -> Unit) {
        try {
            p.inputStream.bufferedReader().forEachLine(onLine)
        } catch (e: java.io.IOException) {
            log.d("server output reader ended: ${e.javaClass.simpleName}")
        }
        val code = try { p.waitFor() } catch (e: InterruptedException) { -999 }
        log.d("server process ended: exit $code after ${SystemClock.elapsedRealtime() - startedAt} ms")
        onExit(code)
    }
}
