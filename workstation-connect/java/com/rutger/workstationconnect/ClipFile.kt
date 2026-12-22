// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect

import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import org.kde.kdeconnect.NetworkPacket
import org.kde.kdeconnect.plugins.clipboard.ClipboardListener
import java.io.File
import java.util.concurrent.Executors

/**
 * Image/file clipboard from the laptop (`kdeconnect.clipboard.file`, hook in upstream ClipboardPlugin):
 * kdeconnectd sends a copied image as PNG payload (body only `filename`), a copied file as the file itself.
 * Payload → cache/clipboard/<millis>/<name>, then on the phone clipboard as a [ClipFileProvider] content URI.
 * Not in the text history. Logs name length/size/mime only, never content.
 */
object ClipFile {
    const val PACKET_TYPE = "kdeconnect.clipboard.file"
    private const val DIR = "clipboard"
    private const val MAX_BYTES = 50L * 1024 * 1024 // kdeconnectd's default maxClipboardFileSizeMB
    private const val KEEP = 5 // older clips may still sit in the keyboard's clipboard history
    private val log = AppLog.tag("clipfile")

    // One at a time, off the link thread: a payload read blocks until the transfer is done.
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "workstation-connect-clipfile").apply { isDaemon = true } }

    /** Hook from upstream ClipboardPlugin.onPacketReceived. Takes ownership of the payload. */
    @JvmStatic
    fun fromLaptop(context: Context, np: NetworkPacket): Boolean {
        val app = context.applicationContext
        val name = ClipFileLogic.safeName(np.getString("filename"))
        val size = np.payloadSize
        if (!np.hasPayload()) {
            log.w("file clip without payload (name ${name.length} chars): dropped")
            return true
        }
        if (size > MAX_BYTES) {
            log.w("file clip too big ($size bytes > $MAX_BYTES): dropped")
            np.payload?.close()
            return true
        }
        worker.execute { receive(app, np, name) }
        return true
    }

    private fun receive(app: Context, np: NetworkPacket, name: String) {
        val started = System.currentTimeMillis()
        val dir = File(File(app.cacheDir, DIR), started.toString())
        val file = File(dir, name)
        val mime = mimeOf(name)
        val received = try {
            if (!dir.mkdirs() && !dir.isDirectory) throw IllegalStateException("mkdirs failed")
            val input = np.payload?.inputStream ?: throw IllegalStateException("payload stream is null")
            file.outputStream().buffered().use { out -> copyCapped(input, out) }
        } catch (e: Exception) {
            log.w("file clip receive failed (expected ${np.payloadSize} bytes, $mime)", e)
            dir.deleteRecursively()
            return
        } finally {
            np.payload?.close()
        }
        if (np.payloadSize >= 0 && received < np.payloadSize) {
            log.w("file clip truncated ($received of ${np.payloadSize} bytes, $mime): dropped")
            dir.deleteRecursively()
            return
        }
        log.d("file clip received ($received bytes, $mime, ${System.currentTimeMillis() - started} ms)")
        try {
            val uri = FileProvider.getUriForFile(app, "${app.packageName}.clipboard", file)
            val clip = ClipData(ClipDescription(name, arrayOf(mime)), ClipData.Item(uri))
            ClipSend.markFileClip(ClipData.Item(uri).coerceToText(app).toString())
            if (!ClipboardListener.instance(app).setClip(clip)) {
                log.w("file clip not set: clipboard listener not ready yet")
                dir.deleteRecursively()
                return
            }
            log.i("file clip from laptop on the clipboard ($received bytes, $mime)")
        } catch (e: Exception) {
            log.w("file clip: setting the clipboard failed ($mime)", e)
            dir.deleteRecursively()
            return
        }
        prune(File(app.cacheDir, DIR))
    }

    private fun copyCapped(input: java.io.InputStream, out: java.io.OutputStream): Long {
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) return total
            total += n
            if (total > MAX_BYTES) throw IllegalStateException("over $MAX_BYTES bytes")
            out.write(buf, 0, n)
        }
    }

    private fun prune(root: File) {
        val dirs = root.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name.toLongOrNull() ?: 0L } ?: return
        val old = dirs.drop(KEEP)
        if (old.isEmpty()) return
        val failed = old.count { !it.deleteRecursively() }
        if (failed > 0) log.w("prune: $failed of ${old.size} old file clips not deleted")
        else log.d("prune: removed ${old.size} old file clips")
    }

    internal fun mimeOf(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }
}

object ClipFileLogic {
    /** Last path segment only (kdeconnectd sends a bare name; never trust it), no control chars, hidden or empty names. */
    fun safeName(raw: String?): String {
        val base = raw.orEmpty().substringAfterLast('/').substringAfterLast('\\')
            .filter { it >= ' ' && it != ':' }.trim().trimStart('.')
        return base.take(120).ifEmpty { "clipboard" }
    }
}

/** Own FileProvider subclass (manifest needs a distinct class per provider): serves cache/clipboard/ for [ClipFile]. */
class ClipFileProvider : FileProvider()
