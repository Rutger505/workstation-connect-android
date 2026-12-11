// SPDX-License-Identifier: GPL-3.0-or-later
package com.rutger.workstationconnect.scrcpy

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Screen session wire format v1 (laptop README "Screen without wireless debugging", laptop `screenwire.rs`).
 * Pure: framing, HKDF, AES-256-GCM records. The phone is the server: opens c2s, seals s2c.
 *
 * - hello (client, plain): "WSCS", version 1, session u32, kind (0 control, 1 stream), stream index, client nonce (16)
 * - server nonce (16, plain), only if the session matches
 * - keys: HKDF-SHA256(ikm = session key, salt = client nonce ‖ server nonce, info = "wsc-screen 1 c2s" / "… s2c")
 * - records: [len u32 BE][ciphertext ‖ tag] of [type][body], GCM nonce = 4 zero bytes ‖ u64 BE counter per direction, AAD = hello
 */
object ScreenWire {
    val MAGIC = byteArrayOf('W'.code.toByte(), 'S'.code.toByte(), 'C'.code.toByte(), 'S'.code.toByte())
    const val VERSION: Byte = 1
    const val NONCE_LEN = 16
    const val HELLO_LEN = 4 + 1 + 4 + 1 + 1 + NONCE_LEN
    const val KEY_LEN = 32
    const val TAG_LEN = 16

    const val KIND_CONTROL = 0
    const val KIND_STREAM = 1

    // Record type = first plaintext byte of every record.
    const val T_AUTH: Byte = 0  // L→P, empty: proves the key
    const val T_OK: Byte = 1    // P→L
    const val T_ERR: Byte = 2   // P→L, + utf-8 reason
    const val T_PUSH: Byte = 3  // L→P, + jar bytes
    const val T_START: Byte = 4 // L→P, + server args \0-joined (version first)
    const val T_STOP: Byte = 5  // L→P
    const val T_OUT: Byte = 6   // P→L, + utf-8 output line
    const val T_EXIT: Byte = 7  // P→L, + i32 BE exit code
    const val T_DATA: Byte = 8  // both ways on stream connections, + 1..64 KiB raw scrcpy socket bytes

    const val MAX_JAR = 4 shl 20
    /** Largest ciphertext (incl. tag) accepted: PUSH record. */
    const val MAX_RECORD = 1 + MAX_JAR + TAG_LEN
    /** DATA body per record. */
    const val STREAM_CHUNK = 64 shl 10
    const val STREAM_MAX_RECORD = 1 + STREAM_CHUNK + TAG_LEN
    /** Before auth only an empty AUTH record is accepted. */
    const val AUTH_MAX_RECORD = 1 + TAG_LEN

    private val INFO_C2S = "wsc-screen 1 c2s".toByteArray()
    private val INFO_S2C = "wsc-screen 1 s2c".toByteArray()

    class Hello(val session: Int, val kind: Int, val index: Int, val nonce: ByteArray, val raw: ByteArray)

    /** Null = not a v1 hello (bad magic/version/kind). */
    fun parseHello(b: ByteArray): Hello? {
        if (b.size != HELLO_LEN) return null
        if (!b.copyOfRange(0, 4).contentEquals(MAGIC) || b[4] != VERSION) return null
        val kind = b[9].toInt() and 0xff
        if (kind != KIND_CONTROL && kind != KIND_STREAM) return null
        return Hello(ByteBuffer.wrap(b, 5, 4).int, kind, b[10].toInt() and 0xff, b.copyOfRange(11, HELLO_LEN), b.copyOf())
    }

    fun encodeHello(session: Int, kind: Int, index: Int, nonce: ByteArray): ByteArray {
        require(nonce.size == NONCE_LEN)
        return ByteBuffer.allocate(HELLO_LEN).put(MAGIC).put(VERSION).putInt(session)
            .put(kind.toByte()).put(index.toByte()).put(nonce).array()
    }

    /** RFC 5869 HKDF-SHA256. */
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, len: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = ByteArray(len)
        var prev = ByteArray(0)
        var pos = 0
        var i = 1
        while (pos < len) {
            mac.update(prev); mac.update(info); mac.update(i.toByte())
            prev = mac.doFinal()
            val n = minOf(prev.size, len - pos)
            System.arraycopy(prev, 0, out, pos, n)
            pos += n; i++
        }
        return out
    }

    /** c2s key (laptop → phone) and s2c key (phone → laptop). */
    fun keys(key: ByteArray, clientNonce: ByteArray, serverNonce: ByteArray): Pair<ByteArray, ByteArray> {
        val salt = clientNonce + serverNonce
        return hkdf(key, salt, INFO_C2S, KEY_LEN) to hkdf(key, salt, INFO_S2C, KEY_LEN)
    }

    /** One direction of records: counter starts at 0, never reused. Not thread-safe (one per direction). */
    class Aead(key: ByteArray, private val aad: ByteArray, private val encrypt: Boolean) {
        private val keySpec = SecretKeySpec(key, "AES")
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private var counter = 0L

        private fun init() {
            val nonce = ByteBuffer.allocate(12).putInt(0).putLong(counter++).array()
            cipher.init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(TAG_LEN * 8, nonce))
            cipher.updateAAD(aad)
        }

        fun seal(plain: ByteArray, off: Int = 0, len: Int = plain.size): ByteArray { check(encrypt); init(); return cipher.doFinal(plain, off, len) }

        /** Throws [javax.crypto.AEADBadTagException] on a wrong key/tampering. */
        fun open(ct: ByteArray): ByteArray { check(!encrypt); init(); return cipher.doFinal(ct) }
    }

    /**
     * START args from the laptop's scrcpy (version first, then key=value): ≤ 64 args, each 1-256 printable ASCII,
     * must contain tunnel_forward=true and scid=<8 hex>. Returns the scid (socket scrcpy_<scid>); throws
     * IllegalArgumentException with the reason.
     */
    fun checkArgs(args: List<String>): String {
        require(args.size in 2..64) { "${args.size} args" }
        args.forEachIndexed { i, a -> require(a.length in 1..256 && a.all { it in ' '..'~' }) { "arg $i not 1-256 printable chars" } }
        require(args[0].all { it.isLetterOrDigit() || it == '.' || it == '-' }) { "bad version arg" }
        args.drop(1).forEachIndexed { i, a -> require(Regex("[a-z_]+=.*").matches(a)) { "arg ${i + 1} not key=value" } }
        require("tunnel_forward=true" in args) { "tunnel_forward=true missing" }
        val scid = args.firstNotNullOfOrNull { Regex("scid=([0-9a-f]{8})").matchEntire(it)?.groupValues?.get(1) }
        return requireNotNull(scid) { "scid=<8 hex> missing" }
    }

    fun writeRecord(out: OutputStream, sealed: ByteArray) {
        val hdr = ByteBuffer.allocate(4).putInt(sealed.size).array()
        out.write(hdr); out.write(sealed); out.flush()
    }

    /** Next sealed record; null on clean EOF before the length. */
    fun readRecord(inp: DataInputStream, max: Int = MAX_RECORD): ByteArray? {
        val len = try { inp.readInt() } catch (e: EOFException) { return null }
        if (len < 1 + TAG_LEN || len > max) throw IOException("record length $len out of range")
        return ByteArray(len).also { inp.readFully(it) }
    }
}
