// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect.logs

import android.content.Context
import android.os.Build
import com.rutger.workstationconnect.AppLog
import com.rutger.workstationconnect.logs.LogUploadLogic.Reason
import org.kde.kdeconnect_tp.BuildConfig
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * AppLog upload to a private S3 bucket (SeaweedFS on cdn.rutgerpronk.com, path-style, SigV4), like the
 * laptop's logs.rs. Only lines since the last successful upload ([KEY_MARKER] = its last line), newest
 * [LogUploadLogic.MAX_BODY]. Triggers: events and our own W/E lines ([AppLog] → [LogUploadLogic.triggersUpload]):
 * within [LogUploadLogic.DEBOUNCE_MS] they become one upload, then the limits of [LogUploadLogic.delay]
 * ([KEY_RECENT]). Periodic never waits for those limits ([periodic]). One upload at a time on [exec]. Failure: marker stays, reasons retried with the next trigger. Key: write-only, injected at
 * build time (workstation-connect.gradle); empty = upload off.
 */
object LogUpload {
    private const val HOST = "cdn.rutgerpronk.com"
    private const val BUCKET = "workstation-connect-logs"
    private const val REGION = "us-east-1"
    private const val TIMEOUT_MS = 30_000
    private const val PREFS = "workstation-connect-logs"
    private const val KEY_MARKER = "marker"
    private const val KEY_CRASHED = "crashed"
    private const val KEY_RECENT = "recent"
    private const val KEY_LAST_ATTEMPT = "last_attempt"

    private val creds = SigV4.Credentials(BuildConfig.LOGS_ACCESS_KEY, BuildConfig.LOGS_SECRET_KEY)
    val enabled = creds.access.isNotEmpty() && creds.secret.isNotEmpty()

    private val exec = Executors.newSingleThreadScheduledExecutor { Thread(it, "workstation-connect-logupload").apply { isDaemon = true } }
    private val pending = mutableListOf<Reason>() // guarded by itself
    private var scheduled: ScheduledFuture<*>? = null // guarded by pending
    private lateinit var app: Context
    private val log = AppLog.tag(LogUploadLogic.TAG)

    /** Main process, once (WorkstationConnect.init, after AppLog.init). */
    fun init(context: Context) {
        app = context.applicationContext
        installCrashHandler()
        if (!enabled) return log.w("off (no key at build time)")
        if (prefs().getBoolean(KEY_CRASHED, false)) {
            log.i("crash flagged by the previous process: crash upload")
            prefs().edit().remove(KEY_CRASHED).apply()
            trigger(Reason.CRASH)
        }
        trigger(Reason.START)
    }

    /** Upload soon (debounced, limited); periodic right away, only with new lines. Any thread. */
    fun trigger(r: Reason) {
        if (!enabled || !::app.isInitialized) return
        if (r == Reason.PERIODIC) return exec.execute(::periodic)
        synchronized(pending) {
            // Already waiting for this reason (a burst of warnings): nothing changes, no line per trigger.
            if (r in pending && scheduled != null) return
            LogUploadLogic.merge(pending, r)
            schedule(r.key)
        }
    }

    /**
     * exec thread. Own clock: an upload waiting for the limits (up to 24 h) must not hold this one back. It sends
     * every line so far, so it covers the waiting reasons too.
     */
    private fun periodic() {
        val waiting = synchronized(pending) { pending.toList().also { pending.clear() } }
        attempt(listOf(Reason.PERIODIC) + waiting, null, rethrow = false)
    }

    /** Caller holds [pending]. */
    private fun schedule(cause: String) {
        if (scheduled != null) return log.d("$cause: joins the scheduled upload")
        val (ms, wait) = LogUploadLogic.delay(recent(), lastAttempt(), pending, System.currentTimeMillis())
        log.d("$cause: upload in ${ms / 1000} s (${wait.name.lowercase()})")
        scheduled = exec.schedule(::flush, ms, TimeUnit.MILLISECONDS)
    }

    /**
     * Upload right away, blocking (not on the main thread), queued behind a running upload. Returns the
     * object key, null when skipped; throws on failure. Used before an update install and by "Logs uploaden".
     */
    fun uploadNow(r: Reason, extra: String? = null): String? {
        if (!enabled || !::app.isInitialized) error("upload uit: geen sleutel in deze build")
        val reasons = synchronized(pending) { pending.toMutableList().also { LogUploadLogic.merge(it, r); it.remove(r); it.add(0, r) } }
        return try {
            exec.submit<String?> { attempt(reasons, extra, rethrow = true) }.get(2L * TIMEOUT_MS + 10_000, TimeUnit.MILLISECONDS)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    /** exec thread: the timer fired. Still limited (an upload counted meanwhile) → wait again. */
    private fun flush() {
        val now = System.currentTimeMillis()
        val reasons = synchronized(pending) {
            scheduled = null
            if (pending.isEmpty()) return
            if (LogUploadLogic.delay(recent(), lastAttempt(), pending, now).second != LogUploadLogic.Wait.DEBOUNCE) return schedule("still limited")
            pending.toList().also { pending.clear() }
        }
        // Failed attempts hold the next one back too: an error loop while offline doesn't retry every few seconds.
        prefs().edit().putLong(KEY_LAST_ATTEMPT, now).apply()
        val key = attempt(reasons, null, rethrow = false)
        if (key != null) prefs().edit().putString(KEY_RECENT, LogUploadLogic.record(recent(), now).joinToString(",")).apply()
    }

    private fun recent(): List<Long> = prefs().getString(KEY_RECENT, null).orEmpty().split(',').mapNotNull { it.toLongOrNull() }
    private fun lastAttempt(): Long? = prefs().getLong(KEY_LAST_ATTEMPT, 0).takeIf { it > 0 }

    /** exec thread only. */
    private fun attempt(reasons: List<Reason>, extra: String?, rethrow: Boolean): String? = try {
        upload(reasons, extra).also {
            // pending reasons that rode along are done
            synchronized(pending) { pending.removeAll(reasons) }
        }
    } catch (e: Exception) {
        log.w("${reasons.joinToString { it.key }} failed, retried with the next trigger", e)
        synchronized(pending) { LogUploadLogic.retryable(reasons).forEach { LogUploadLogic.merge(pending, it) } } // next trigger retries
        if (rethrow) throw e
        null
    }

    private fun upload(reasons: List<Reason>, extra: String?): String? {
        val all = AppLog.fullLines()
        val marker = prefs().getString(KEY_MARKER, null)
        val (lines, found) = LogUploadLogic.since(all, marker)
        if (reasons == listOf(Reason.PERIODIC) && !LogUploadLogic.hasNewLines(lines)) return null.also { log.d("periodic: nothing new, skipped") }
        val now = System.currentTimeMillis()
        val head = buildString {
            append("device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})\n")
            append("app: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n")
            append("android: ${Build.VERSION.RELEASE} (sdk ${Build.VERSION.SDK_INT})\n")
            append("reason: ${reasons.joinToString { it.key }}\n")
            append("time: ${LogUploadLogic.isoUtc(now)}\n")
            append("log since: ${if (found) "last upload" else "start of log file"}\n")
            if (extra != null) append("\n").append(extra.trimEnd()).append("\n")
            append("\n===== app log (local time) =====\n")
        }
        val logs = lines.joinToString("") { it + "\n" }
        val room = (LogUploadLogic.MAX_BODY - head.toByteArray().size).coerceAtLeast(64 * 1024)
        val body = (head + LogUploadLogic.tail(logs, room)).toByteArray()
        val key = LogUploadLogic.objectKey(Build.MODEL, reasons.first(), now)
        put(key, body, now)
        all.lastOrNull()?.let { prefs().edit().putString(KEY_MARKER, it).apply() }
        val ms = System.currentTimeMillis() - now
        log.i("${reasons.joinToString { it.key }}: $key (${lines.size} lines, ${body.size} bytes, $ms ms${if (found) "" else ", marker gone: whole file"})")
        return key
    }

    private fun put(key: String, body: ByteArray, now: Long) {
        val uri = SigV4.encodePath("/$BUCKET/$key")
        val date = LogUploadLogic.amzDate(now)
        val hash = SigV4.sha256Hex(body)
        val ctype = "text/plain; charset=utf-8"
        val auth = SigV4.authorization(
            creds, REGION, "s3", date, method = "PUT", uri = uri, query = "",
            headers = listOf("content-type" to ctype, "host" to HOST, "x-amz-content-sha256" to hash, "x-amz-date" to date),
            payloadSha256 = hash,
        )
        val c = URL("https://$HOST$uri").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "PUT"
            c.connectTimeout = TIMEOUT_MS
            c.readTimeout = TIMEOUT_MS
            c.doOutput = true
            c.setFixedLengthStreamingMode(body.size)
            c.setRequestProperty("Content-Type", ctype)
            c.setRequestProperty("x-amz-content-sha256", hash)
            c.setRequestProperty("x-amz-date", date)
            c.setRequestProperty("Authorization", auth)
            c.setRequestProperty("User-Agent", "workstation-connect-android/${BuildConfig.VERSION_CODE}")
            c.outputStream.use { it.write(body) }
            val code = c.responseCode
            if (code !in 200..299) {
                val text = runCatching { c.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull().orEmpty()
                error("PUT $key: HTTP $code: ${LogUploadLogic.s3Error(text)}")
            }
        } finally {
            c.disconnect()
        }
    }

    /** Crash: stack trace into AppLog synchronously, flag for a "crash" upload on the next start. */
    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                prefs().edit().putBoolean(KEY_CRASHED, true).commit()
                AppLog.crash(t.name, e)
            }.onFailure { android.util.Log.e("wsc.upload", "crash handler failed", it) }
            previous?.uncaughtException(t, e)
        }
    }

    private fun prefs() = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
