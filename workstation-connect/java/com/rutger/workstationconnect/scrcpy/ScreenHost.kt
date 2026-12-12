// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect.scrcpy

import android.net.LocalSocket
import android.os.RemoteException
import android.os.SystemClock
import com.rutger.workstationconnect.AppLog
import com.rutger.workstationconnect.IScreenCallback
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLongArray

/**
 * Screen session host in the Shizuku helper (shell uid): one TCP listener on all interfaces (hotspot, Wi-Fi,
 * Tailscale) per session, laptop authenticates with the one-time key from the RFCOMM reply ([ScreenWire]),
 * pushes its scrcpy-server jar, starts it, and gets each scrcpy socket relayed over its own connection.
 * Wire format: laptop README "Screen session wire format". One session at a time.
 */
class ScreenHost {
    private val log = AppLog.tag("screen")
    private var session: Session? = null

    /** "OK port=<n>" / "FAIL …". Ends a running session first. */
    @Synchronized
    fun open(id: Int, key: ByteArray, callback: IScreenCallback): String {
        session?.end("replaced by a new session")
        if (key.size != ScreenWire.KEY_LEN) return "FAIL key must be ${ScreenWire.KEY_LEN} bytes".also { log.w("open: $it") }
        val s = Session(id, key.copyOf(), callback)
        try {
            callback.asBinder().linkToDeath(s.death, 0)
        } catch (e: RemoteException) {
            log.w("open: app process already gone", e)
            return "FAIL app process gone"
        }
        return try {
            s.listen()
            session = s
            "OK port=${s.port}"
        } catch (e: IOException) {
            log.e("open: listen failed", e)
            s.end("listen failed")
            "FAIL listen: ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    @Synchronized
    fun close(reason: String): String {
        val s = session ?: return "OK no session".also { log.d("close ($reason): no session") }
        s.end(reason)
        return "OK closed"
    }

    @Synchronized
    private fun forget(s: Session) { if (session === s) session = null }

    private inner class Session(val id: Int, private val key: ByteArray, private val cb: IScreenCallback) {
        private val sid = "%08x".format(id)
        private val ended = AtomicBoolean(false)
        private val t0 = SystemClock.elapsedRealtime()
        private val closeables: MutableSet<Closeable> = ConcurrentHashMap.newKeySet()
        private val failedAuths = AtomicInteger()
        private val accepted = AtomicInteger()
        private val handshaking = AtomicInteger()
        private val streamIndexes: MutableSet<Int> = ConcurrentHashMap.newKeySet()
        val death = android.os.IBinder.DeathRecipient { end("app process gone") }
        /** Per stream index: [i*2] phone → laptop, [i*2+1] laptop → phone (bytes of payload). */
        private val bytes = AtomicLongArray(6)
        private val jar = File("/data/local/tmp/workstation-connect-scrcpy-$sid.jar")
        private lateinit var listener: ServerSocket
        private var idle: ScheduledFuture<*>? = null
        @Volatile private var control: Conn? = null
        @Volatile private var server: ServerProcess? = null
        @Volatile private var scid: String? = null
        @Volatile private var exitCode: Int? = null
        val port get() = listener.localPort

        fun listen() {
            listener = ServerSocket(0) // wildcard: every interface, only while this session lives
            closeables.add(listener)
            // Inbound TCP to the shell uid over hotspot/Tailscale is unverified on the Pixel (design risk 1):
            // the idle end below says whether anything reached this listener at all.
            log.i("session $sid: listening on ${listener.inetAddress.hostAddress}:$port (all interfaces, shell uid)")
            Thread(::acceptLoop, "screen-accept").apply { isDaemon = true }.start()
            idle = timer.schedule(Runnable {
                if (control != null) return@Runnable
                val n = accepted.get()
                if (n == 0) log.w("session $sid: no TCP connection reached port $port in ${IDLE_MS / 1000} s: laptop gave up, or inbound to the shell-uid listener is blocked on this network (hotspot/Tailscale)")
                end(if (n == 0) "no connection reached the listener within ${IDLE_MS / 1000} s" else "no authenticated laptop within ${IDLE_MS / 1000} s ($n connection(s))")
            }, IDLE_MS, TimeUnit.MILLISECONDS)
            notifyLog()
        }

        private fun acceptLoop() {
            while (!ended.get()) {
                val s = try { listener.accept() } catch (e: IOException) {
                    if (!ended.get()) end("listener failed: ${e.javaClass.simpleName}: ${e.message}")
                    return
                }
                closeables.add(s)
                if (accepted.incrementAndGet() == 1) log.i("session $sid: first connection reached the listener from ${s.inetAddress?.hostAddress}")
                // Each pending handshake holds a thread for ≤ HANDSHAKE_MS: cap them (listener is on every interface, also public Wi-Fi).
                if (handshaking.incrementAndGet() > MAX_HANDSHAKES) {
                    handshaking.decrementAndGet()
                    drop(s, "w", "connection from ${s.inetAddress?.hostAddress} refused: $MAX_HANDSHAKES handshakes pending")
                    continue
                }
                Thread({ handle(s) }, "screen-conn").apply { isDaemon = true }.start()
            }
        }

        private fun handle(s: Socket) {
            val peer = s.inetAddress?.hostAddress ?: "?"
            val c0 = SystemClock.elapsedRealtime()
            // Whole hello + AUTH within HANDSHAKE_MS (soTimeout alone is per read: a trickling peer would reset it).
            val timedOut = AtomicBoolean(false)
            val deadline = timer.schedule(Runnable { timedOut.set(true); close(s) }, HANDSHAKE_MS.toLong(), TimeUnit.MILLISECONDS)
            val (hello, conn) = try {
                handshake(s, peer, timedOut)
            } finally {
                deadline.cancel(false)
                handshaking.decrementAndGet()
            } ?: return
            val what = if (hello.kind == ScreenWire.KIND_CONTROL) "control" else "stream ${hello.index}"
            log.d("session $sid: $peer authenticated ($what) in ${SystemClock.elapsedRealtime() - c0} ms")
            try {
                if (hello.kind == ScreenWire.KIND_CONTROL) control(conn, peer) else stream(conn, hello.index)
            } catch (e: Exception) { // IO, bad record (GeneralSecurityException), callback
                if (!ended.get()) {
                    log.e("session $sid: $what failed", e)
                    end("$what error: ${e.javaClass.simpleName}")
                }
            }
        }

        /** Hello, server nonce, AUTH. Null = connection dropped (logged; failed auth counted where it was a key guess or timeout). */
        private fun handshake(s: Socket, peer: String, timedOut: AtomicBoolean): Pair<ScreenWire.Hello, Conn>? {
            try {
                s.tcpNoDelay = true
                s.soTimeout = HANDSHAKE_MS
                val input = DataInputStream(s.getInputStream().buffered(ScreenWire.STREAM_CHUNK + 64))
                val raw = ByteArray(ScreenWire.HELLO_LEN).also(input::readFully)
                val hello = ScreenWire.parseHello(raw) ?: return drop(s, "w", "bad hello from $peer").let { null }
                if (hello.session != id) return drop(s, "d", "hello from $peer for another session, closed").let { null }
                val serverNonce = ByteArray(ScreenWire.NONCE_LEN).also { SecureRandom().nextBytes(it) }
                val out = s.getOutputStream()
                out.write(serverNonce); out.flush()
                val (c2s, s2c) = ScreenWire.keys(key, hello.nonce, serverNonce)
                val conn = Conn(s, input, out, ScreenWire.Aead(c2s, hello.raw, false), ScreenWire.Aead(s2c, hello.raw, true))
                val auth = try { ScreenWire.readRecord(input, ScreenWire.AUTH_MAX_RECORD) } catch (e: SocketTimeoutException) { throw e } catch (e: IOException) {
                    if (timedOut.get()) throw e
                    return authFailed(s, peer, "bad AUTH record: ${e.message}").let { null }
                }
                // Clean close before AUTH = no key guess (e.g. the laptop's losing parallel address attempts): not a failed auth.
                    ?: return drop(s, "d", "$peer closed before AUTH").let { null }
                val pt = try { conn.open.open(auth) } catch (e: GeneralSecurityException) { return authFailed(s, peer, "wrong key").let { null } }
                if (pt.size != 1 || pt[0] != ScreenWire.T_AUTH) return authFailed(s, peer, "first record not AUTH").let { null }
                if (timedOut.get()) throw SocketTimeoutException()
                s.soTimeout = 0
                return hello to conn
            } catch (e: IOException) {
                if (e is SocketTimeoutException || timedOut.get()) return authFailed(s, peer, "no AUTH within ${HANDSHAKE_MS / 1000} s").let { null }
                return drop(s, "w", "handshake with $peer failed: ${e.javaClass.simpleName}: ${e.message}").let { null }
            }
        }

        private fun drop(s: Socket, level: String, msg: String) {
            if (level == "w") log.w("session $sid: $msg") else log.d("session $sid: $msg")
            close(s)
        }

        private fun authFailed(s: Socket, peer: String, why: String) {
            close(s)
            val n = failedAuths.incrementAndGet()
            log.w("session $sid: auth from $peer failed ($why), $n/$MAX_FAILED_AUTHS")
            notifyLog()
            if (n >= MAX_FAILED_AUTHS) end("$n failed auths")
        }

        // Every authenticated control connection is a candidate: the laptop races all addresses and closes the
        // losers right after their handshake. The first one that sends PUSH/START claims the session; EOF on an
        // unclaimed candidate is a no-op (README "Screen session wire format").
        private fun control(c: Conn, peer: String) {
            log.d("session $sid: control candidate from $peer authenticated")
            c.send(ScreenWire.T_OK)
            while (!ended.get()) {
                val rec = ScreenWire.readRecord(c.input)
                if (rec == null) {
                    if (control === c) return end("laptop closed the control connection")
                    close(c.socket)
                    return log.d("session $sid: unclaimed control candidate from $peer closed")
                }
                val pt = c.open.open(rec)
                if (pt.isEmpty()) { c.send(ScreenWire.T_ERR, "empty record"); continue }
                if (pt[0] == ScreenWire.T_PUSH || pt[0] == ScreenWire.T_START || pt[0] == ScreenWire.T_STOP) {
                    if (!claim(c, peer)) { c.send(ScreenWire.T_ERR, "control already claimed"); close(c.socket); return }
                }
                when (pt[0]) {
                    ScreenWire.T_PUSH -> push(c, pt)
                    ScreenWire.T_START -> start(c, pt)
                    ScreenWire.T_STOP -> return end("laptop sent STOP")
                    else -> { log.w("session $sid: unknown control record type ${pt[0]}"); c.send(ScreenWire.T_ERR, "unknown record type ${pt[0]}") }
                }
            }
        }

        private fun claim(c: Conn, peer: String): Boolean {
            synchronized(this) {
                if (control === c) return true
                if (control != null) { log.w("session $sid: control from $peer refused, already claimed"); return false }
                control = c
            }
            idle?.cancel(false)
            log.i("session $sid: laptop $peer connected (control claimed)")
            notifyLog()
            return true
        }

        private fun push(c: Conn, pt: ByteArray) {
            if (server != null) return c.send(ScreenWire.T_ERR, "server already started").also { log.w("session $sid: PUSH after START refused") }
            val n = pt.size - 1
            if (n !in 1..ScreenWire.MAX_JAR) return c.send(ScreenWire.T_ERR, "jar size $n").also { log.w("session $sid: PUSH of $n bytes refused") }
            try {
                jar.outputStream().use { it.write(pt, 1, n) }
            } catch (e: IOException) {
                log.e("session $sid: writing $jar failed", e)
                return c.send(ScreenWire.T_ERR, "write failed: ${e.javaClass.simpleName}")
            }
            log.i("session $sid: jar pushed ($n bytes)")
            c.send(ScreenWire.T_OK)
        }

        private fun start(c: Conn, pt: ByteArray) {
            if (server != null) return c.send(ScreenWire.T_ERR, "server already started").also { log.w("session $sid: second START refused") }
            if (!jar.isFile) return c.send(ScreenWire.T_ERR, "no jar pushed").also { log.w("session $sid: START before PUSH refused") }
            val args = String(pt, 1, pt.size - 1, Charsets.UTF_8).split('\u0000')
            val newScid = try { ScreenWire.checkArgs(args) } catch (e: IllegalArgumentException) {
                log.w("session $sid: START args refused: ${e.message}")
                return c.send(ScreenWire.T_ERR, "bad args: ${e.message}")
            }
            // Writer lock held until OK is out: server output (OUT) can't overtake the reply.
            synchronized(c.writeLock) {
                try {
                    scid = newScid
                    server = ServerProcess.spawn(jar.path, args, log, onLine = { line -> outLine(c, line) }, onExit = ::serverExited)
                } catch (e: IOException) {
                    log.e("session $sid: spawn failed", e)
                    return c.send(ScreenWire.T_ERR, "spawn failed: ${e.javaClass.simpleName}")
                }
                log.i("session $sid: server started (scid $newScid)")
                c.send(ScreenWire.T_OK)
            }
            notifyLog()
        }

        private fun outLine(c: Conn, line: String) {
            if (ended.get()) return
            try {
                c.send(ScreenWire.T_OUT, line.take(OUT_MAX))
            } catch (e: IOException) {
                log.d("session $sid: OUT not sent: ${e.javaClass.simpleName}")
            }
        }

        private fun serverExited(code: Int) {
            exitCode = code
            if (ended.get()) return
            try {
                control?.send(ScreenWire.T_EXIT, ByteBuffer.allocate(4).putInt(code).array())
            } catch (e: IOException) {
                log.d("session $sid: EXIT not sent: ${e.javaClass.simpleName}")
            }
            end("server exited ($code)")
        }

        private fun stream(c: Conn, index: Int) {
            val sc = scid
            val why = when {
                sc == null -> "server not started"
                index !in 0..2 -> "bad stream index"
                !streamIndexes.add(index) -> "stream $index already open"
                else -> null
            }
            if (why != null) {
                log.w("session $sid: stream $index refused ($why)")
                c.send(ScreenWire.T_ERR, why)
                return close(c.socket)
            }
            val c0 = SystemClock.elapsedRealtime()
            val local = ScrcpyServer.connect("scrcpy_$sc", STREAM_CONNECT_MS) { log.w("session $sid: stream $index: scrcpy_$sc connect failed", it) }
                ?: run {
                    c.send(ScreenWire.T_ERR, "scrcpy socket not reachable")
                    return end("stream $index: scrcpy socket not reachable within ${STREAM_CONNECT_MS / 1000} s")
                }
            closeables.add(local)
            c.send(ScreenWire.T_OK)
            log.d("session $sid: stream $index relaying (socket after ${SystemClock.elapsedRealtime() - c0} ms)")
            Thread({ down(c, local, index) }, "screen-down-$index").apply { isDaemon = true }.start()
            up(c, local, index)
        }

        /** laptop → scrcpy-server. */
        private fun up(c: Conn, local: LocalSocket, index: Int) {
            val out = local.outputStream
            while (!ended.get()) {
                val rec = ScreenWire.readRecord(c.input, ScreenWire.STREAM_MAX_RECORD) ?: return end("laptop closed stream $index")
                val pt = c.open.open(rec)
                if (pt[0] != ScreenWire.T_DATA) throw IOException("stream $index: record type ${pt[0]} instead of DATA")
                out.write(pt, 1, pt.size - 1)
                bytes.addAndGet(index * 2 + 1, pt.size - 1L)
            }
        }

        /** scrcpy-server → laptop. */
        private fun down(c: Conn, local: LocalSocket, index: Int) {
            val buf = ByteArray(1 + ScreenWire.STREAM_CHUNK).also { it[0] = ScreenWire.T_DATA }
            try {
                val input = local.inputStream
                while (!ended.get()) {
                    val n = input.read(buf, 1, ScreenWire.STREAM_CHUNK)
                    if (n < 0) return end("server closed stream $index")
                    if (n == 0) continue
                    c.sendRaw(buf, 1 + n)
                    bytes.addAndGet(index * 2, n.toLong())
                }
            } catch (e: IOException) {
                if (!ended.get()) { log.e("session $sid: stream $index relay to laptop failed", e); end("stream $index error: ${e.javaClass.simpleName}") }
            }
        }

        /** Idempotent, first reason wins. Any thread. */
        fun end(reason: String) {
            if (!ended.compareAndSet(false, true)) return
            idle?.cancel(false)
            try { cb.asBinder().unlinkToDeath(death, 0) } catch (e: java.util.NoSuchElementException) { log.d("session $sid: death link already gone") }
            closeables.forEach(::close)
            val code = server?.stop() ?: exitCode
            if (jar.exists() && !jar.delete()) log.w("session $sid: could not delete $jar")
            val traffic = streamIndexes.sorted().joinToString(", ") { "stream $it ↓${bytes.get(it * 2)} ↑${bytes.get(it * 2 + 1)} B" }.ifEmpty { "no streams" }
            log.i("session $sid ended: $reason after ${(SystemClock.elapsedRealtime() - t0) / 1000} s, server exit ${code ?: "-"}, $traffic")
            forget(this)
            try {
                cb.onEnded(id, reason)
                cb.onLog()
            } catch (e: RemoteException) {
                log.d("session $sid: app callback failed: ${e.javaClass.simpleName}")
            }
        }

        private fun notifyLog() {
            try { cb.onLog() } catch (e: RemoteException) { log.d("session $sid: log notify failed: ${e.javaClass.simpleName}") }
        }

        private fun close(c: Closeable) {
            try { c.close() } catch (e: IOException) { log.d("session $sid: close: ${e.javaClass.simpleName}") }
        }
    }

    /** One authenticated connection. [open] only used by its reader thread; writes serialized on [writeLock]. */
    private class Conn(val socket: Socket, val input: DataInputStream, private val out: OutputStream, val open: ScreenWire.Aead, private val seal: ScreenWire.Aead) {
        val writeLock = Any()

        fun send(type: Byte, payload: ByteArray = ByteArray(0)) = synchronized(writeLock) {
            ScreenWire.writeRecord(out, seal.seal(byteArrayOf(type) + payload))
        }

        fun send(type: Byte, text: String) = send(type, text.toByteArray(Charsets.UTF_8))

        /** [buf] already starts with the record type. */
        fun sendRaw(buf: ByteArray, n: Int) = synchronized(writeLock) { ScreenWire.writeRecord(out, seal.seal(buf, 0, n)) }
    }

    private companion object {
        /** Idle + handshake deadlines of every session. */
        val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "screen-timer").apply { isDaemon = true } }
        const val IDLE_MS = 30_000L
        const val HANDSHAKE_MS = 5_000
        const val STREAM_CONNECT_MS = 10_000L
        const val MAX_FAILED_AUTHS = 5
        const val MAX_HANDSHAKES = 16
        const val OUT_MAX = 1000
    }
}
