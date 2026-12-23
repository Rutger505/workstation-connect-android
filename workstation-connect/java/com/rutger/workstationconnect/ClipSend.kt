// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect

import android.content.ClipData
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.kde.kdeconnect.Device
import org.kde.kdeconnect.KdeConnect
import org.kde.kdeconnect.NetworkPacket
import org.kde.kdeconnect.plugins.Plugin
import org.kde.kdeconnect.plugins.clipboard.ClipboardListener
import org.kde.kdeconnect.plugins.clipboard.ClipboardPlugin
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Image clipboard to the laptop (#10, hook in upstream ClipboardListener.onClipboardChanged, so both the
 * foreground listener and ClipWatch-triggered reads land here). Sent as `kdeconnect.clipboard.file` like
 * kdeconnectd sends images to us: body only `filename` (`<millis>.<ext>`), image bytes as payload; kdeconnectd
 * stores it in a temp dir and puts the file URL on its clipboard. Content URI → cache/clipboard-out/<millis>.<ext>
 * first (exact payload size, read grant may end once the clip changes). Logs size/mime only, never URIs or content.
 */
object ClipSend {
    private const val DIR = "clipboard-out"
    private val log = AppLog.tag("clipsend")

    // One at a time, off the main thread: reading another app's content URI can be slow.
    // Text form (content URI) of the current file clip, phone- or laptop-side: never sent as text,
    // also not by upstream's reconnect resend (ClipboardPlugin.sendConnectPacket hook).
    @Volatile private var fileClipText: String? = null

    @JvmStatic
    fun markFileClip(text: String?) { fileClipText = text }

    @JvmStatic
    fun isFileClipText(text: String?): Boolean = text != null && text == fileClipText

    /** [ClipDescription.getTimestamp] of the last file clip handled: one copy arrives twice (listener + floating read). */
    private var lastCopyAt = 0L

    /** The same photo copied again has the same URI but a newer timestamp. Main thread. */
    @JvmStatic
    fun isCopiedAgain(context: Context, clip: ClipData): Boolean {
        val item = clip.getItemAt(0) ?: return false
        if (!ClipSendLogic.isFileClip(item.text != null, item.uri != null, mimes(clip))) return false
        if (item.uri.authority == "${context.packageName}.clipboard") return false
        return clip.description.timestamp != lastCopyAt
    }

    @JvmStatic
    fun readFailed(e: Exception) = log.w("reading the clipboard failed", e)

    private fun mimes(clip: ClipData): List<String> =
        clip.description?.let { d -> (0 until d.mimeTypeCount).map { d.getMimeType(it) } } ?: emptyList()

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "workstation-connect-clipsend").apply { isDaemon = true } }

    /**
     * Hook from upstream ClipboardListener.onClipboardChanged (main thread, after its duplicate check).
     * True = file/image clip: handled here (sent or skipped), caller must not send its URI as text.
     */
    @JvmStatic
    fun fromPhone(context: Context, clip: ClipData): Boolean {
        val item = clip.getItemAt(0) ?: return false
        val uri = item.uri
        val mimes = mimes(clip)
        if (!ClipSendLogic.isFileClip(item.text != null, uri != null, mimes)) return false
        uri!!
        lastCopyAt = clip.description.timestamp
        markFileClip(item.coerceToText(context).toString())
        val app = context.applicationContext
        if (uri.authority == "${app.packageName}.clipboard") {
            log.d("image clip skipped: our own clip from the laptop")
            return true
        }
        val sensitive = ClipboardListener.detectContentType(clip) == ClipboardListener.ClipboardContentType.Password
        if (sensitive) {
            log.d("image clip skipped: marked sensitive")
            return true
        }
        worker.execute { send(app, uri, mimes) }
        return true
    }

    private fun send(app: Context, uri: Uri, described: List<String>) {
        val mime = try {
            app.contentResolver.getType(uri) ?: described.firstOrNull { !it.startsWith("text/") }
        } catch (e: SecurityException) {
            log.w("image clip: no read permission for the clip's URI (type lookup)", e)
            return
        } catch (e: Exception) {
            log.w("image clip: type lookup failed", e)
            described.firstOrNull { !it.startsWith("text/") }
        }
        val reported = querySize(app, uri)
        val devices = targets()
        val max = ClipSendLogic.maxBytes(devices.map { Links.via(it) })
        log.d("image clip: reading ($mime, $reported bytes, limit $max)")
        val ext = when (val d = ClipSendLogic.decide(mime, reported, max)) {
            is ClipSendLogic.Decision.Skip -> { log.d("image clip skipped: ${d.reason} ($mime, $reported bytes)"); return }
            is ClipSendLogic.Decision.Send -> d.ext
        }
        if (devices.isEmpty()) {
            log.d("image clip skipped: no reachable device with clipboard file support ($mime)")
            return
        }
        val root = File(app.cacheDir, DIR)
        prune(root)
        val started = System.currentTimeMillis()
        val file = File(root, "$started.$ext")
        val size = try {
            if (!root.mkdirs() && !root.isDirectory) throw IllegalStateException("mkdirs failed")
            val input = app.contentResolver.openInputStream(uri) ?: throw IllegalStateException("openInputStream returned null")
            input.use { inp -> file.outputStream().buffered().use { out -> copyCapped(inp, out, max) } }
        } catch (e: TooBig) {
            log.d("image clip skipped: too big while reading (> $max bytes, $mime)")
            file.delete()
            return
        } catch (e: SecurityException) {
            log.w("image clip: no read permission for the clip's URI ($mime)", e)
            file.delete()
            return
        } catch (e: Exception) {
            log.w("image clip: reading failed ($mime)", e)
            file.delete()
            return
        }
        if (size == 0L) {
            log.d("image clip skipped: empty ($mime)")
            file.delete()
            return
        }
        val pending = AtomicInteger(devices.size)
        val done = { if (pending.decrementAndGet() == 0 && !file.delete()) log.w("image clip: temp file not deleted") }
        for (device in devices) {
            val np = NetworkPacket(ClipFile.PACKET_TYPE)
            np["filename"] = file.name
            try {
                np.payload = NetworkPacket.Payload(FileInputStream(file), size)
            } catch (e: Exception) {
                log.w("image clip: opening temp file failed", e)
                done()
                continue
            }
            device.sendPacket(np, object : Device.SendPacketStatusCallback() {
                override fun onSuccess() {
                    log.d("image clip sent to ${device.name} ($size bytes, $mime, ${System.currentTimeMillis() - started} ms)")
                    done()
                }

                override fun onFailure(e: Throwable) {
                    log.w("image clip: send to ${device.name} failed ($size bytes, $mime)", e)
                    np.payload?.close()
                    done()
                }
            })
        }
    }

    /** Paired + reachable devices with the clipboard plugin loaded that accept `kdeconnect.clipboard.file`. */
    private fun targets(): List<Device> {
        val key = Plugin.getPluginKey(ClipboardPlugin::class.java)
        return KdeConnect.getInstance().devices.values.filter {
            it.isPaired && it.isReachable && it.loadedPlugins.containsKey(key) && it.supportsPacketType(ClipFile.PACKET_TYPE)
        }
    }

    /** Provider-reported size, -1 if unknown. */
    private fun querySize(app: Context, uri: Uri): Long = try {
        app.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            val i = c.getColumnIndex(OpenableColumns.SIZE)
            if (c.moveToFirst() && i >= 0 && !c.isNull(i)) c.getLong(i) else -1L
        } ?: -1L
    } catch (e: SecurityException) {
        log.w("image clip: size query denied (continuing, capped while reading)", e)
        -1L
    } catch (e: Exception) {
        log.d("image clip: size query failed (continuing, capped while reading): $e")
        -1L
    }

    private class TooBig : Exception()

    private fun copyCapped(input: java.io.InputStream, out: java.io.OutputStream, max: Long): Long {
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) return total
            total += n
            if (total > max) throw TooBig()
            out.write(buf, 0, n)
        }
    }

    /** Leftovers of sends that never called back (link dropped mid-send); older than a minute. */
    private fun prune(root: File) {
        val cutoff = System.currentTimeMillis() - 60_000
        val old = root.listFiles()?.filter { it.lastModified() < cutoff } ?: return
        if (old.isEmpty()) return
        val failed = old.count { !it.delete() }
        if (failed > 0) log.w("prune: $failed of ${old.size} old outgoing clips not deleted")
        else log.d("prune: removed ${old.size} old outgoing clips")
    }
}

object ClipSendLogic {
    /** Camera originals are 20-60 MB. kdeconnectd has no limit on what it receives. */
    const val MAX_BYTES = 128L * 1024 * 1024
    /** Bluetooth is slow and carries the control link too. */
    const val MAX_BYTES_BLUETOOTH = 16L * 1024 * 1024

    fun maxBytes(links: List<Links.Via?>): Long =
        if (links.any { it == Links.Via.BLUETOOTH }) MAX_BYTES_BLUETOOTH else MAX_BYTES

    sealed class Decision {
        data class Send(val ext: String) : Decision()
        data class Skip(val reason: String) : Decision()
    }

    private val EXT = mapOf(
        "image/png" to "png", "image/jpeg" to "jpg", "image/jpg" to "jpg", "image/gif" to "gif",
        "image/webp" to "webp", "image/bmp" to "bmp", "image/heic" to "heic", "image/heif" to "heif",
        "image/avif" to "avif",
    )

    /** URI-only clip whose described types aren't text: an image/file, not something coerceToText handles well. */
    fun isFileClip(hasText: Boolean, hasUri: Boolean, mimes: List<String>): Boolean =
        !hasText && hasUri && mimes.none { it.startsWith("text/") }

    fun extension(mime: String?): String? = mime?.substringBefore(';')?.trim()?.lowercase()?.let { EXT[it] }

    /** Sensitive clips are skipped before this. size: -1 = unknown (cap enforced while reading). */
    fun decide(mime: String?, size: Long, max: Long = MAX_BYTES): Decision {
        val ext = extension(mime) ?: return Decision.Skip("unsupported mime")
        if (size > max) return Decision.Skip("too big")
        return Decision.Send(ext)
    }
}
