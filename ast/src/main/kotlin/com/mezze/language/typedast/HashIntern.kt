package com.mezze.language.typedast

/**
 * One build's [Hash]es, each made once.
 *
 * A build reads the same hash many times over — in its final index, in every
 * lowered unit's header that names it, in the closure it packs — and each read
 * used to make a new [Hash]: a 128-digit string and its object, ~330 bytes with
 * the scratch they are made through, for a value already in the heap. While a
 * table is [open], a hash read through [of] is looked up by its raw bytes first,
 * and made only when it is new.
 *
 * A table lives for one build ([open] … [close]): `mez dev` keeps nothing of a
 * program between reloads, so neither does this. Outside one, [of] makes a new
 * [Hash] each time, as before. Safe to use from every core at once.
 */
object HashIntern {
    private const val STRIPES = 64

    private class Stripe {
        var table = arrayOfNulls<Hash>(64)
        var size = 0
    }

    @Volatile private var stripes: Array<Stripe>? = null

    /** Start a build's table (dropping any earlier one). */
    fun open() { stripes = Array(STRIPES) { Stripe() } }

    /** Drop the table: what it held goes with the build. */
    fun close() { stripes = null }

    private val DIGITS = "0123456789abcdef".toByteArray()

    /** The hash whose raw bytes are [raw]'s [len] from [off]: the build's own, or a new one. */
    fun of(raw: ByteArray, off: Int, len: Int): Hash {
        val s = stripes ?: return make(raw, off, len)
        var h = 0
        for (i in 0 until minOf(len, 8)) h = (h shl 8) or (raw[off + i].toInt() and 0xff) xor (h ushr 24)
        h = h xor (len * 31)
        val stripe = s[(h ushr 1) and (STRIPES - 1)]
        synchronized(stripe) {
            val t = stripe.table
            var i = (h ushr 7) and (t.size - 1)
            while (true) {
                val e = t[i] ?: break
                if (same(e.hex, raw, off, len)) return e
                i = (i + 1) and (t.size - 1)
            }
            val made = make(raw, off, len)
            t[i] = made
            if (++stripe.size * 2 > t.size) grow(stripe)
            return made
        }
    }

    /** [hex] as the build's own hash, when it is lowercase hex of even length; else a new [Hash] of it. */
    fun of(hex: String): Hash {
        if (stripes == null || hex.length % 2 != 0 || hex.length > 508) return Hash(hex)
        val raw = ByteArray(hex.length / 2)
        for (i in raw.indices) {
            val a = nibble(hex[2 * i]); val b = nibble(hex[2 * i + 1])
            if (a < 0 || b < 0) return Hash(hex)
            raw[i] = ((a shl 4) or b).toByte()
        }
        return of(raw, 0, raw.size)
    }

    private fun nibble(c: Char): Int = when (c) { in '0'..'9' -> c - '0'; in 'a'..'f' -> c - 'a' + 10; else -> -1 }

    private fun grow(stripe: Stripe) {
        val old = stripe.table
        val t = arrayOfNulls<Hash>(old.size * 2)
        for (e in old) {
            if (e == null) continue
            val raw = ByteArray(e.hex.length / 2) { i -> ((nibble(e.hex[2 * i]) shl 4) or nibble(e.hex[2 * i + 1])).toByte() }
            var h = 0
            for (i in 0 until minOf(raw.size, 8)) h = (h shl 8) or (raw[i].toInt() and 0xff) xor (h ushr 24)
            h = h xor (raw.size * 31)
            var i = (h ushr 7) and (t.size - 1)
            while (t[i] != null) i = (i + 1) and (t.size - 1)
            t[i] = e
        }
        stripe.table = t
    }

    /** Whether [hex] spells [raw]'s [len] bytes from [off]. */
    private fun same(hex: String, raw: ByteArray, off: Int, len: Int): Boolean {
        if (hex.length != 2 * len) return false
        for (i in 0 until len) {
            val v = raw[off + i].toInt() and 0xff
            if (hex[2 * i].code != DIGITS[v ushr 4].toInt() || hex[2 * i + 1].code != DIGITS[v and 0x0f].toInt()) return false
        }
        return true
    }

    private fun make(raw: ByteArray, off: Int, len: Int): Hash {
        val out = ByteArray(len * 2)
        for (i in 0 until len) {
            val v = raw[off + i].toInt() and 0xff
            out[2 * i] = DIGITS[v ushr 4]; out[2 * i + 1] = DIGITS[v and 0x0f]
        }
        return Hash(String(out, Charsets.ISO_8859_1))
    }
}
