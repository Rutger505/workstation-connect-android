// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.RemoteException
import android.os.SystemClock
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import org.kde.kdeconnect.plugins.clipboard.ClipboardFloatingActivity
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Background clipboard reads (upstream's READ_LOGS trick): a phone copy makes ClipboardService log
 * "Denying clipboard access to <our package>"; a logcat reader sees it and opens upstream's floating
 * read activity. Replaces the one-shot logcat thread in upstream's ClipboardListener (hook: [start]).
 *
 * - Shizuku helper (shell uid, reads all logs without Android 13+'s per-start consent prompt):
 *   preferred, started whenever the helper (re)binds.
 * - In-app logcat: fallback while the helper is missing, started only in the foreground so the
 *   consent prompt is shown instead of auto-declined; keeps running in the background afterwards.
 */
object ClipWatch {
    private val log = AppLog.tag("clipwatch")
    private val main = Handler(Looper.getMainLooper())
    /** All state below is confined to this thread. */
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var app: Context
    private val debounce = ClipWatchLogic.Debounce()
    private val triggers = AtomicInteger()

    @Volatile private var started = false
    @Volatile private var foreground = false
    /** Helper binder our watch runs in (null = in-app fallback). */
    private var watching: ITetherControl? = null
    /** Helper binder whose startClipWatch failed: not retried until it rebinds. */
    private var failed: ITetherControl? = null
    private var appWatcher: LogcatWatcher? = null
    private var appAttempt = 0
    private var deferredLogged = false
    private var firstEvaluation = true

    private val callback = object : IClipWatchCallback.Stub() {
        override fun onClipboardAccess() = trigger("shizuku")
        override fun onLog() = worker.execute { Tether.pullHelperLog() }
    }

    /** Hook from upstream's ClipboardListener (SDK >= Q and READ_LOGS granted). Idempotent. */
    @JvmStatic
    fun start(context: Context) {
        if (Application.getProcessName() != context.packageName) {
            return log.w("start in process ${Application.getProcessName()}: ignored (main process only)")
        }
        if (started) return log.d("start: already running")
        started = true
        app = context.applicationContext
        log.i("clipboard watcher starting (sdk ${Build.VERSION.SDK_INT}, shizuku helper ${if (Tether.ready) "ready" else "not bound"})")
        Tether.listen { worker.execute { evaluate("helper state changed") } }
        main.post {
            ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    foreground = true
                    worker.execute { evaluate("app in foreground") }
                }
                override fun onStop(owner: LifecycleOwner) {
                    foreground = false
                    log.d("app in background")
                }
            })
        }
        worker.execute { evaluate("start") }
    }

    /** Worker thread: Shizuku watcher if the helper is there, else the in-app one (foreground only). Logs changes only. */
    private fun evaluate(why: String) {
        val first = firstEvaluation.also { firstEvaluation = false }
        val helper = Tether.helper
        if (helper == null) {
            failed = null
            if (watching != null) {
                watching = null
                log.w("shizuku watcher lost ($why): falling back to the in-app watcher")
            }
        } else if (helper !== watching && helper !== failed) {
            if (watching != null) {
                watching = null // old helper died with its watch (app update / Shizuku restart)
                log.i("shizuku helper rebound ($why): restarting the watch there")
            }
            if (startInHelper(helper, why)) return
        }
        if (watching != null) return
        if (appWatcher != null) return
        if (!foreground) {
            if (!deferredLogged) {
                deferredLogged = true
                if (first) log.i("app started in background: in-app watcher deferred until foreground")
                else log.i("in-app watcher deferred until foreground ($why)")
            }
            return
        }
        startInApp(why)
    }

    private fun startInHelper(helper: ITetherControl, why: String): Boolean {
        val r = try {
            helper.startClipWatch(app.packageName, callback)
        } catch (e: RemoteException) {
            log.w("shizuku watcher: start call failed ($why)", e); "FAIL ${e.javaClass.simpleName}"
        } catch (e: RuntimeException) {
            log.e("shizuku watcher: start call threw ($why)", e); "FAIL ${e.javaClass.simpleName}"
        }
        Tether.pullHelperLog()
        if (!r.startsWith("OK")) {
            failed = helper
            log.w("shizuku watcher not started ($r): ${if (appWatcher != null) "in-app watcher stays" else "in-app fallback"}")
            return false
        }
        watching = helper
        failed = null
        deferredLogged = false
        log.i("shizuku watcher active ($why): $r")
        appWatcher?.let {
            appWatcher = null
            it.stop("shizuku watcher took over")
        }
        return true
    }

    private fun startInApp(why: String) {
        deferredLogged = false
        log.i("in-app watcher: starting ($why; no shizuku helper, Android 13+ asks consent now, app in foreground)")
        lateinit var w: LogcatWatcher
        w = LogcatWatcher("app", app.packageName, log, restart = false,
            onMatch = { trigger("app") },
            onExit = { ranMs -> worker.execute { onAppExit(w, ranMs) } })
        appWatcher = w
        w.start()
    }

    /** Worker thread: in-app logcat exited by itself. Restarted after backoff if still in the foreground, else on the next foreground. */
    private fun onAppExit(w: LogcatWatcher, ranMs: Long) {
        if (appWatcher !== w) return log.d("in-app watcher exit: already replaced")
        appWatcher = null
        appAttempt = ClipWatchLogic.nextAttempt(appAttempt, ranMs)
        val delay = ClipWatchLogic.backoffMs(appAttempt)
        if (!foreground) {
            deferredLogged = true
            return log.w("in-app watcher exited in background: restart deferred until foreground")
        }
        log.w("in-app watcher exited in foreground: re-evaluating in ${delay / 1000} s (attempt $appAttempt)")
        main.postDelayed({ worker.execute { evaluate("in-app watcher restart") } }, delay)
    }

    /** Any thread: one denial line = one floating read; both watchers seeing the same line (handover) counts once. */
    private fun trigger(mode: String) {
        if (!debounce.allow(SystemClock.elapsedRealtime())) return log.d("$mode watcher: duplicate trigger skipped")
        val n = triggers.incrementAndGet()
        log.d("$mode watcher: clipboard read denied to us → floating read #$n")
        try {
            app.startActivity(ClipboardFloatingActivity.getIntent(app, false))
        } catch (e: RuntimeException) {
            log.w("$mode watcher: starting the floating read activity failed", e)
        }
    }
}

/** Pure parts of [ClipWatch]/[LogcatWatcher] (JVM tests). */
object ClipWatchLogic {
    const val BACKOFF_START_MS = 2_000L
    const val BACKOFF_MAX_MS = 60_000L
    /** A logcat that ran this long was healthy: backoff starts over. */
    const val STABLE_MS = 60_000L
    const val DEBOUNCE_MS = 500L

    /**
     * Upstream's ClipboardListener logcat args (same SDK-dependent filter). -T as epoch seconds instead of
     * upstream's local date: the helper process' default time zone may differ from logcat's, which would replay old lines.
     */
    fun command(sdk: Int, nowMs: Long): List<String> {
        val filter = if (sdk > Build.VERSION_CODES.VANILLA_ICE_CREAM) "E ClipboardService" else "ClipboardService:E"
        return listOf("logcat", "-T", String.format(Locale.US, "%d.%03d", nowMs / 1000, nowMs % 1000), filter, "*:S")
    }

    fun matches(line: String, pkg: String) = line.contains(pkg)

    /** Attempt after a logcat that ran [ranMs]: 1 after a healthy run, else one more. */
    fun nextAttempt(attempt: Int, ranMs: Long) = if (ranMs >= STABLE_MS) 1 else attempt + 1

    /** 2 s doubling to 60 s; attempt 1 = first restart. */
    fun backoffMs(attempt: Int): Long = minOf(BACKOFF_MAX_MS, BACKOFF_START_MS shl (attempt - 1).coerceIn(0, 10))

    class Debounce(private val windowMs: Long = DEBOUNCE_MS) {
        private var last = Long.MIN_VALUE
        @Synchronized
        fun allow(nowMs: Long): Boolean {
            if (last != Long.MIN_VALUE && nowMs - last < windowMs) return false
            last = nowMs
            return true
        }
    }
}

/**
 * One logcat reader thread for ClipboardService denials of [pkg]. Used in the Shizuku helper ([restart]: logcat
 * restarted with backoff whenever it exits) and in the app (runs once, [onExit] gets the run time). [onEvent]
 * after each logged state change (helper: tells the app to pull the helper's log).
 */
class LogcatWatcher(
    private val mode: String,
    private val pkg: String,
    private val log: AppLog.Logger,
    private val restart: Boolean,
    private val onMatch: () -> Unit,
    private val onEvent: () -> Unit = {},
    private val onExit: (ranMs: Long) -> Unit = {},
) {
    @Volatile private var stopped = false
    @Volatile private var process: Process? = null
    private var thread: Thread? = null

    val alive: Boolean get() = !stopped && thread?.isAlive == true

    fun start() {
        thread = Thread({ loop() }, "clipwatch-$mode").apply { isDaemon = true; start() }
    }

    /** Destroys the logcat process; no restart, no [onExit]. */
    fun stop(why: String) {
        if (stopped) return
        stopped = true
        log.i("$mode watcher: stopped ($why)")
        process?.destroy()
        thread?.interrupt()
        onEvent()
    }

    private fun loop() {
        var attempt = 0
        while (!stopped) {
            val t0 = SystemClock.elapsedRealtime()
            val exit = runOnce()
            if (stopped) break
            val ran = SystemClock.elapsedRealtime() - t0
            val what = "$mode watcher: logcat ${exit ?: "did not start"} after ${ran / 1000} s"
            if (!restart) {
                log.w(what)
                onEvent()
                onExit(ran)
                break
            }
            attempt = ClipWatchLogic.nextAttempt(attempt, ran)
            val delay = ClipWatchLogic.backoffMs(attempt)
            log.w("$what, restart #$attempt in ${delay / 1000} s")
            onEvent()
            try {
                Thread.sleep(delay)
            } catch (_: InterruptedException) {
                log.d("$mode watcher: backoff interrupted (stopped=$stopped)")
            }
        }
    }

    /** "exited with <code> (<n> lines…)", null if logcat didn't start. */
    private fun runOnce(): String? {
        val cmd = ClipWatchLogic.command(Build.VERSION.SDK_INT, System.currentTimeMillis())
        val p = try {
            ProcessBuilder(cmd).redirectErrorStream(true).start()
        } catch (e: IOException) {
            log.e("$mode watcher: logcat start failed", e)
            return null
        }
        process = p
        if (stopped) { p.destroy(); return null }
        log.i("$mode watcher: logcat started (filter '${cmd[3]}')")
        onEvent()
        var lines = 0
        var other = "" // last non-matching line: logcat's own error on a failed start (ClipboardService lines hold package names only)
        try {
            p.inputStream.bufferedReader().forEachLine { line ->
                lines++
                if (ClipWatchLogic.matches(line, pkg)) onMatch() else other = line
            }
        } catch (e: IOException) {
            if (!stopped) log.w("$mode watcher: reading logcat failed", e)
        }
        val code = try {
            p.waitFor()
        } catch (e: InterruptedException) {
            log.d("$mode watcher: interrupted waiting for logcat (stopped=$stopped)")
            p.destroy()
            -1
        }
        process = null
        return "exited with $code ($lines lines" + (if (code != 0 && other.isNotEmpty()) ", last: ${other.take(160)})" else ")")
    }
}
