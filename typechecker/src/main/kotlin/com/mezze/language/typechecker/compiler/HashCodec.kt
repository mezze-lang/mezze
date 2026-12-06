package com.mezze.language.typechecker.compiler

import com.mezze.language.typedast.Hash
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * A [Hash] in a kept record as its raw bytes, not its hex text: half the bytes to
 * read, and read back without `readUTF`'s scratch arrays — a build reads tens of
 * thousands of them. A hash whose text is not lowercase hex of even length is kept
 * as its text, behind a marker, so every hash reads back as it was written.
 */
internal object HashCodec {
    private const val TEXT = 0xFF
    private val DIGITS = "0123456789abcdef".toByteArray()

    fun write(d: DataOutputStream, h: Hash) {
        val s = h.hex
        val n = s.length
        if (n % 2 != 0 || n / 2 >= TEXT || !s.all { it in '0'..'9' || it in 'a'..'f' }) { d.writeByte(TEXT); d.writeUTF(s); return }
        d.writeByte(n / 2)
        for (i in 0 until n step 2) d.writeByte((nibble(s[i]) shl 4) or nibble(s[i + 1]))
    }

    fun read(d: DataInputStream, scratch: ByteArray = ByteArray(254)): Hash {
        val n = d.readUnsignedByte()
        if (n == TEXT) return Hash(d.readUTF())
        d.readFully(scratch, 0, n)
        val out = ByteArray(n * 2)
        for (i in 0 until n) {
            val v = scratch[i].toInt() and 0xff
            out[2 * i] = DIGITS[v ushr 4]; out[2 * i + 1] = DIGITS[v and 0x0f]
        }
        return Hash(String(out, Charsets.ISO_8859_1))
    }

    private fun nibble(c: Char): Int = if (c <= '9') c - '0' else c - 'a' + 10
}
