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

    fun write(d: DataOutputStream, h: Hash) {
        val s = h.hex
        val n = s.length
        if (n % 2 != 0 || n / 2 >= TEXT || !s.all { it in '0'..'9' || it in 'a'..'f' }) { d.writeByte(TEXT); d.writeUTF(s); return }
        // One write of the length and raw bytes: a byte at a time was a synchronized call into the
        // stream per byte, and an index or unit header writes a hundred thousand hashes.
        val raw = ByteArray(1 + n / 2)
        raw[0] = (n / 2).toByte()
        for (i in 0 until n step 2) raw[1 + i / 2] = ((nibble(s[i]) shl 4) or nibble(s[i + 1])).toByte()
        d.write(raw)
    }

    fun read(d: DataInputStream, scratch: ByteArray = ByteArray(254)): Hash {
        val n = d.readUnsignedByte()
        if (n == TEXT) return Hash(d.readUTF())
        d.readFully(scratch, 0, n)
        // The build's own hash when it has read this one before (an index, a unit header, a closure all name the same ones).
        return com.mezze.language.typedast.HashIntern.of(scratch, 0, n)
    }

    private fun nibble(c: Char): Int = if (c <= '9') c - '0' else c - 'a' + 10
}
