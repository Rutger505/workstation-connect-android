// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.work.WorkManager
import java.io.File

/**
 * TRANSITIONAL (Dec 2026): moves what installs from before the wsconnect → workstation-connect rename stored
 * under the old name. Runs before anything reads those files. A step that fails keeps the old data and is
 * retried at the next start. Remove once the phone logged "migrate:" lines.
 */
object PrefsMigration {
    private val FILES = mapOf(
        "wsconnect" to "workstation-connect",
        "wsconnect_clipboard" to "workstation_connect_clipboard",
        "wsconnect-tether" to "workstation-connect-tether",
        "wsconnect-logs" to "workstation-connect-logs",
        "wsconnect-update" to "workstation-connect-update",
        "wsconnect_trackpad" to "workstation_connect_trackpad",
    )
    private const val OLD_TAILSCALE_KEY = "wsconnect_tailscale_laptops"
    private const val OLD_LOG = "wsconnect.log"
    private const val OLD_WORK = "wsconnect-update-check"
    private val log = AppLog.tag("app")

    /** Main process, first thing in [WorkstationConnect.init] (AppLog keeps these lines in memory until its own init). */
    fun run(app: Application) {
        FILES.forEach { (old, new) -> step("prefs $old") { movePrefs(app, old, new) } }
        step("tailscale laptops") { moveTailscaleKey(app) }
        listOf("", ".1").forEach { ext ->
            step("log file $OLD_LOG$ext") { moveFile(File(app.filesDir, OLD_LOG + ext), File(app.filesDir, AppLog.FILE + ext)) }
        }
    }

    /** The periodic worker is stored by name: without this the old one keeps running next to the new one. */
    fun cancelOldWork(workManager: WorkManager) = step("worker $OLD_WORK") {
        workManager.cancelUniqueWork(OLD_WORK)
        log.d("migrate: worker $OLD_WORK cancelled if it was still scheduled")
    }

    private fun step(what: String, block: () -> Unit) {
        runCatching(block).onFailure { log.w("migrate: $what failed, old data kept", it) }
    }

    private fun movePrefs(c: Context, old: String, new: String) {
        if (!File(c.dataDir, "shared_prefs/$old.xml").exists()) return
        val from = c.getSharedPreferences(old, Context.MODE_PRIVATE)
        val to = c.getSharedPreferences(new, Context.MODE_PRIVATE)
        val values = PrefsMigrationLogic.missing(from.all, to.all)
        val edit = to.edit()
        values.forEach { (k, v) -> edit.putAny(k, v) }
        check(edit.commit()) { "writing $new failed" }
        check(c.deleteSharedPreferences(old)) { "deleting $old failed" }
        log.i("migrate: prefs $old → $new (${values.size} values)")
    }

    private fun moveTailscaleKey(c: Context) {
        val p = c.getSharedPreferences("${c.packageName}_preferences", Context.MODE_PRIVATE)
        val old = p.getString(OLD_TAILSCALE_KEY, null) ?: return
        val edit = p.edit().remove(OLD_TAILSCALE_KEY)
        if (!p.contains(Tailscale.PREF_KEY)) edit.putString(Tailscale.PREF_KEY, old)
        check(edit.commit()) { "writing ${Tailscale.PREF_KEY} failed" }
        log.i("migrate: pref $OLD_TAILSCALE_KEY → ${Tailscale.PREF_KEY}")
    }

    private fun moveFile(from: File, to: File) {
        if (!from.exists() || to.exists()) return
        check(from.renameTo(to)) { "rename to ${to.name} failed" }
        log.i("migrate: ${from.name} → ${to.name}")
    }

    @Suppress("UNCHECKED_CAST") // SharedPreferences only holds these types, its sets are Set<String>
    private fun SharedPreferences.Editor.putAny(key: String, v: Any) {
        when (v) {
            is String -> putString(key, v)
            is Boolean -> putBoolean(key, v)
            is Int -> putInt(key, v)
            is Long -> putLong(key, v)
            is Float -> putFloat(key, v)
            is Set<*> -> putStringSet(key, v as Set<String>)
            else -> error("$key: unexpected type ${v.javaClass.simpleName}")
        }
    }
}

object PrefsMigrationLogic {
    /** Old values to copy: a value already written under the new name is newer and wins. */
    fun missing(old: Map<String, *>, new: Map<String, *>): Map<String, Any> =
        old.mapNotNull { (k, v) -> v?.takeIf { k !in new }?.let { k to it } }.toMap()
}
