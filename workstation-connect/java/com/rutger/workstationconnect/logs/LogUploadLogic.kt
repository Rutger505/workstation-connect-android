// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect.logs

import com.rutger.workstationconnect.KdeLogFilter
import com.rutger.workstationconnect.LogFormat
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Pure parts of [LogUpload] (JVM unit tests): reasons, object keys, marker, body cap. */
object LogUploadLogic {
    enum class Reason(val key: String) {
        START("start"), LINK_CONNECT("link-connect"), LINK_LOST("link-lost"),
        HOTSPOT_ON("hotspot-on"), HOTSPOT_FAIL("hotspot-fail"), UPDATE("update"),
        CRASH("crash"), PERIODIC("periodic"), MANUAL("manual"), SCRCPY_SPIKE("scrcpy-spike"),
        /** A W/E line was logged ([triggersUpload]). */
        WARN("warn"),
    }

    /** Triggers within this window become one upload. */
    const val DEBOUNCE_MS = 5_000L
    /** Between two counted attempts, failed ones too (crash excepted), like Fastify's core and the laptop. */
    const val MIN_INTERVAL_MS = 5 * 60_000L
    /** Successful counted uploads per rolling 24 h. Failed attempts don't count: offline they would use up the day. */
    const val DAILY_CAP = 12
    private const val DAY_MS = 24 * 3_600_000L

    enum class Wait { DEBOUNCE, MIN_INTERVAL, DAILY_CAP }

    /**
     * When the pending automatic upload may run (periodic ones are never pending: not limited, not counted).
     * [recent]: epoch ms of earlier successful counted uploads; [lastAttempt]: the last counted attempt, failed or not.
     */
    fun delay(recent: List<Long>, lastAttempt: Long?, reasons: Collection<Reason>, now: Long): Pair<Long, Wait> {
        var delay = DEBOUNCE_MS to Wait.DEBOUNCE
        val r = recent.filter { now - it < DAY_MS }.sorted()
        fun later(until: Long, wait: Wait) {
            if (until - now > delay.first) delay = (until - now) to wait
        }
        val last = listOfNotNull(r.lastOrNull(), lastAttempt).maxOrNull()
        if (last != null && Reason.CRASH !in reasons) later(last + MIN_INTERVAL_MS, Wait.MIN_INTERVAL)
        // Room again once the oldest counted attempt leaves the window.
        if (r.size >= DAILY_CAP) later(r[r.size - DAILY_CAP] + DAY_MS, Wait.DAILY_CAP)
        return delay
    }

    /** [recent] plus a successful upload at [now], without entries older than the cap window. */
    fun record(recent: List<Long>, now: Long): List<Long> = (recent.filter { now - it < DAY_MS } + now).sorted()

    /**
     * A freshly logged line that uploads the log: W/E, except our own upload lines (else a failed upload causes the
     * next one) and upstream KDE Connect lines (routine network errors at E used up the daily cap): those wait for
     * the periodic upload ([hasNewLines]).
     */
    fun triggersUpload(line: String): Boolean {
        val p = LogFormat.parse(line)
        return when {
            p.level != LogFormat.Level.W && p.level != LogFormat.Level.E -> false
            p.tag == TAG -> false
            p.tag?.startsWith(KdeLogFilter.PREFIX) == true -> false
            else -> true
        }
    }

    /** Body cap: the newest lines win. */
    const val MAX_BODY = 1_000_000

    /** AppLog tag of our own upload lines: they don't count as "new" (else every periodic upload causes the next one). */
    const val TAG = "upload"
    private const val LEGACY_OWN_PREFIX = "log upload: "

    private val keyTime = DateTimeFormatter.ofPattern("yyyy-MM-dd/HHmmss").withZone(ZoneOffset.UTC)
    private val amz = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
    private val iso = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC)

    fun sanitize(s: String): String =
        s.map { if (it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "-_.") it else '_' }.joinToString("").ifEmpty { "unknown" }

    /** phone/<model>/<YYYY-MM-DD>/<HHMMSS>-<reason>.log (UTC) */
    fun objectKey(model: String, reason: Reason, epochMs: Long): String =
        "phone/${sanitize(model)}/${keyTime.format(Instant.ofEpochMilli(epochMs))}-${reason.key}.log"

    fun amzDate(epochMs: Long): String = amz.format(Instant.ofEpochMilli(epochMs))
    fun isoUtc(epochMs: Long): String = iso.format(Instant.ofEpochMilli(epochMs))

    /**
     * Lines after the marker (= the last line of the previous successful upload, timestamped so
     * effectively unique). Marker null or gone (log rotated/cleared): everything, found = false.
     */
    fun since(lines: List<String>, marker: String?): Pair<List<String>, Boolean> {
        if (marker == null) return lines to false
        val i = lines.lastIndexOf(marker)
        return if (i < 0) lines to false else lines.subList(i + 1, lines.size) to true
    }

    /**
     * Worth a periodic upload: any info/warn/error line that isn't our own upload bookkeeping. Debug lines
     * alone don't trigger one (they ride along with the next upload). Old-format lines (no level) count.
     * Upstream KDE Connect lines ("kde/…", chatty at info/warn) only count at error.
     */
    fun hasNewLines(lines: List<String>) = lines.any {
        val p = LogFormat.parse(it)
        when {
            p.level == null -> !p.msg.startsWith(LEGACY_OWN_PREFIX)
            p.level == LogFormat.Level.D -> false
            p.tag?.startsWith(KdeLogFilter.PREFIX) == true -> p.level == LogFormat.Level.E
            else -> p.tag != TAG
        }
    }

    /** S3 error body → "<Code>: <Message>" only (the full body can echo the access key + string to sign). */
    fun s3Error(body: String): String {
        fun el(name: String) = Regex("<$name>([^<]*)</$name>").find(body)?.groupValues?.get(1)
        val code = el("Code") ?: return "no S3 error code"
        return listOfNotNull(code, el("Message")).joinToString(": ").take(200)
    }

    /** Keeps the newest [max] bytes (UTF-8), cut at a line start. */
    fun tail(text: String, max: Int): String {
        val bytes = text.toByteArray()
        if (bytes.size <= max) return text
        var start = bytes.size - max
        while (start < bytes.size && bytes[start] != '\n'.code.toByte()) start++
        start = (start + 1).coerceAtMost(bytes.size)
        return "[… $start older bytes cut]\n" + String(bytes, start, bytes.size - start)
    }

    /** Reasons of a failed upload to keep pending: manual is the user's to repeat, periodic comes back by itself. */
    fun retryable(reasons: List<Reason>): List<Reason> = reasons.filter { it != Reason.MANUAL && it != Reason.PERIODIC }

    /** Merges a reason into the pending list, no duplicates. */
    fun merge(pending: MutableList<Reason>, r: Reason) {
        if (r !in pending) pending.add(r)
    }
}
