// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect.scrcpy

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.os.SystemClock
import com.rutger.workstationconnect.AppLog
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/**
 * scrcpy feasibility spike, Shizuku helper side (shell uid): copies the bundled scrcpy-server.jar out of our APK to
 * /data/local/tmp, runs it with app_process as our child and reads its video socket. No adb involved.
 * One server at a time (synchronized).
 */
class ScrcpyServer {
    private val log = AppLog.tag("scrcpy")
    private var proc: java.lang.Process? = null
    private var scid = 0
    private val tail = ArrayDeque<String>()
    private var startedAt = 0L

    /** Full shell-uid test: start, connect, read [windowMs], stop. Returns the verdict line (also logged). */
    @Synchronized
    fun spike(apkPath: String, windowMs: Long): String {
        log.i("spike start: uid=${android.os.Process.myUid()} sdk=${Build.VERSION.SDK_INT} ${debugState()}")
        tcpListenCheck()
        val started = start(apkPath)
        if (!started.startsWith("OK")) return verdict("shell-uid", started)
        val r = try {
            val sock = connect(socketName()) { log.w("shell-uid connect to ${socketName()} failed", it) } ?: return verdict("shell-uid", "FAIL stage=socket connect (no socket ${socketName()} within ${CONNECT_TIMEOUT_MS} ms); ${stop()}")
            sock.use {
                it.soTimeout = READ_TIMEOUT_MS
                ScrcpyProbe.read(it.inputStream, startedAt, windowMs, SystemClock::elapsedRealtime) { e -> log.d("shell-uid stream: $e") }
            }
        } catch (e: Exception) {
            log.e("shell-uid read failed", e)
            ScrcpyProbe.Result("meta", "${e.javaClass.simpleName}: ${e.message}")
        }
        val stopped = stop()
        return verdict("shell-uid", if (r.ok) "${r.summary()} ($stopped)" else "${r.summary()}; $stopped")
    }

    private fun verdict(who: String, text: String): String {
        val line = "verdict $who: $text"
        if (text.startsWith("OK")) log.i(line) else log.e(line)
        return line
    }

    /** "OK scid=<hex> socket=<name>" or "FAIL stage=… ". Kills a previous server first. */
    @Synchronized
    fun start(apkPath: String): String {
        if (proc != null) { log.w("start: previous server still running, stopping it"); stop() }
        val jar = File(JAR_PATH)
        try {
            val t0 = SystemClock.elapsedRealtime()
            ZipFile(apkPath).use { zip ->
                val entry = zip.getEntry(ASSET) ?: return "FAIL stage=copy jar: $ASSET not in the APK".also { log.e(it) }
                zip.getInputStream(entry).use { input -> jar.outputStream().use { input.copyTo(it) } }
            }
            log.i("jar copied: ${jar.length()} bytes to $JAR_PATH in ${SystemClock.elapsedRealtime() - t0} ms")
        } catch (e: Exception) {
            log.e("copy jar from $apkPath failed", e)
            return "FAIL stage=copy jar: ${e.javaClass.simpleName}: ${e.message}"
        }
        scid = SecureRandom().nextInt() and 0x7fffffff
        val cmd = listOf("app_process", "/", "com.genymobile.scrcpy.Server") + ScrcpyProbe.serverArgs(scid)
        return try {
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            pb.environment()["CLASSPATH"] = JAR_PATH
            startedAt = SystemClock.elapsedRealtime()
            val p = pb.start()
            proc = p
            synchronized(tail) { tail.clear() }
            Thread({ pump(p) }, "scrcpy-server-out").apply { isDaemon = true }.start()
            log.i("server spawned: ${cmd.joinToString(" ")}")
            "OK scid=%08x socket=${socketName()}".format(scid)
        } catch (e: Exception) {
            log.e("spawn failed", e)
            "FAIL stage=spawn: ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    /** Kills the server; returns "exit <code>, output tail: …" (also logged at debug). */
    @Synchronized
    fun stop(): String {
        val p = proc ?: return "no server running"
        proc = null
        val alive = p.isAlive
        if (alive) {
            p.destroy()
            if (!p.waitFor(2, TimeUnit.SECONDS)) { log.w("server ignored SIGTERM, killing"); p.destroyForcibly(); p.waitFor(2, TimeUnit.SECONDS) }
        }
        val code = runCatching { p.exitValue() }.getOrDefault(-999)
        val out = synchronized(tail) { tail.joinToString(" | ") }
        log.i("server stopped: ${if (alive) "killed by us" else "had exited itself"}, exit $code after ${SystemClock.elapsedRealtime() - startedAt} ms")
        out.split(" | ").filter { it.isNotBlank() }.forEach { log.d("server out: $it") }
        return "server ${if (alive) "killed" else "EXITED ITSELF"} exit=$code tail=[${out.takeLast(1500)}]"
    }

    fun socketName() = ScrcpyProbe.socketName(scid)

    private fun pump(p: java.lang.Process) {
        runCatching {
            p.inputStream.bufferedReader().forEachLine { line ->
                synchronized(tail) { tail.addLast(line.take(300)); while (tail.size > TAIL_LINES) tail.removeFirst() }
            }
        }.onFailure { log.d("server output reader ended: ${it.javaClass.simpleName}") }
    }

    private fun debugState(): String {
        fun setting(key: String) = runCatching {
            val p = ProcessBuilder("settings", "get", "global", key).redirectErrorStream(true).start()
            p.inputStream.bufferedReader().readText().trim().also { p.waitFor() }
        }.getOrElse { log.w("settings get $key failed", it); "?" }
        return "adb_wifi_enabled=${setting("adb_wifi_enabled")} adb_enabled=${setting("adb_enabled")}"
    }

    private fun tcpListenCheck() {
        try {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { log.i("verdict tcp-listen (shell uid): OK 127.0.0.1:${it.localPort}") }
        } catch (e: Exception) {
            log.e("verdict tcp-listen (shell uid): FAIL", e)
        }
    }

    companion object {
        const val JAR_PATH = "/data/local/tmp/workstation-connect-scrcpy-server.jar"
        const val ASSET = "assets/scrcpy-server.jar"
        const val CONNECT_TIMEOUT_MS = 5_000L
        const val READ_TIMEOUT_MS = 3_000
        private const val TAIL_LINES = 25

        /** Connects to the abstract socket, retrying every 100 ms (server needs time to start). Any process/uid. */
        fun connect(name: String, timeoutMs: Long = CONNECT_TIMEOUT_MS, onFail: (Exception) -> Unit = {}): LocalSocket? {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            var last: Exception? = null
            while (SystemClock.elapsedRealtime() < deadline) {
                val s = LocalSocket()
                try {
                    s.connect(LocalSocketAddress(name, LocalSocketAddress.Namespace.ABSTRACT))
                    return s
                } catch (e: Exception) {
                    last = e
                    runCatching { s.close() }
                    SystemClock.sleep(100)
                }
            }
            last?.let(onFail)
            return null
        }
    }
}
