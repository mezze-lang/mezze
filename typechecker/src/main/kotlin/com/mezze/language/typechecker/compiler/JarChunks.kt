package com.mezze.language.typechecker.compiler

import com.mezze.language.store.MezzeStore
import com.mezze.language.typedast.Hash
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * A packed closure as its jar entry carries it: one raw deflate stream made of
 * CHUNKS, a chunk being the closure's functions whose hash starts with the same
 * two hex digits ([COUNT] of them; the closure is in hash order, so each is a run
 * of it). Each chunk is deflated on its own and ends in a full flush, so the
 * chunks concatenated, behind the list's opening byte and before its closing one,
 * are one valid stream (pigz's construction), and the entry's CRC is the chunks'
 * combined ([crc32Combine]).
 *
 * Each chunk is kept in the project store — its digest, CRC, length and deflated
 * bytes — under its place in the entry's closure. A chunk is reused when its
 * DIGEST is the same: of its functions' element digests in order (an element's
 * digest is of its bytes), so the same digest is the same bytes. An edit build
 * reads, and deflates again, only the chunks whose functions it changed: neither
 * the other functions' bytes nor their compression are worked out again.
 *
 * The bytes are those any packing gives: a chunk depends only on its functions'
 * elements, so an edit build's entry is a cold build's of the same program.
 */
object JarChunks {
    const val COUNT = 256
    private const val SCHEME = "jar-chunks-1"

    /** `digest`: reuse a chunk kept at its place whatever it holds — for a test to show the digest is what keeps it fresh. */
    private val omit: Set<String> = System.getProperty("mezze.jar.omit")?.split(',')?.map { it.trim() }?.toSet().orEmpty()

    /** A chunk as kept: what it is ([digest]), its CRC and length uncompressed, and its deflated bytes. */
    class Kept(val digest: ByteArray, val crc: Long, val size: Long, val deflated: ByteArray)

    /** A chunk of the entry: [first] until [end] of the closure, at place [k]; [fresh] when deflated by this build. */
    class Chunk(val k: Int, val first: Int, val end: Int, val digest: ByteArray, val crc: Long, val size: Long, val deflated: ByteArray, val fresh: Boolean)

    /** The entry: its parts deflated, in order, its CRC and length; and the chunks this build deflated, to keep. */
    class Entry(val parts: List<ByteArray>, val crc: Long, val size: Long, val chunks: List<Chunk>) {
        val fresh: List<Chunk> get() = chunks.filter { it.fresh }
    }

    private fun sha(s: String): ByteArray = java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
    private fun hex(b: ByteArray): String = buildString(b.size * 2) { for (x in b) { val v = x.toInt() and 0xff; append("0123456789abcdef"[v ushr 4]); append("0123456789abcdef"[v and 15]) } }

    private val KEY: Hash by lazy { Hash(hex(sha("$SCHEME\u0000key"))) }
    private fun id(entry: String, k: Int) = Hash(hex(sha("$SCHEME\u0000$entry\u0000$k")))

    /** The place of [h]'s chunk: its first two hex digits; -1 for a hash not spelled so. */
    fun placeOf(h: Hash): Int {
        val x = h.hex
        if (x.length < 2) return -1
        val a = Character.digit(x[0], 16); val b = Character.digit(x[1], 16)
        return if (a < 0 || b < 0 || x[0].isUpperCase() || x[1].isUpperCase()) -1 else (a shl 4) or b
    }

    /** The chunks the last build of [entry] kept, by place. */
    fun read(store: MezzeStore, entry: String): Array<Kept?> {
        val out = arrayOfNulls<Kept>(COUNT)
        for (k in 0 until COUNT) {
            val b = store.getLoweredUnit(id(entry, k), KEY) ?: continue
            runCatching {
                val d = java.io.DataInputStream(b.inputStream())
                val digest = ByteArray(32).also { d.readFully(it) }
                val crc = d.readLong(); val size = d.readLong()
                out[k] = Kept(digest, crc, size, b.copyOfRange(48, b.size))
            }
        }
        return out
    }

    /** Keep [chunks] (those this build deflated) for the next build of [entry]. */
    fun keep(store: MezzeStore, entry: String, chunks: List<Chunk>) {
        for (c in chunks) {
            val out = java.io.ByteArrayOutputStream(48 + c.deflated.size)
            val d = java.io.DataOutputStream(out)
            d.write(c.digest); d.writeLong(c.crc); d.writeLong(c.size); d.write(c.deflated)
            store.putLoweredUnit(id(entry, c.k), KEY, out.toByteArray())
        }
    }

    /**
     * The entry for a closure of [n] functions in hash order: [hashes] and element
     * [digests] by position, and [bytes] of a run of positions (joined), asked only
     * for a chunk [kept] does not hold as it is now. Null when the closure is not in
     * hash order (it always is; nothing is reused or kept then).
     */
    fun pack(n: Int, hashes: (Int) -> Hash, digests: (Int) -> ByteArray, bytes: (Int, Int) -> ByteArray, kept: Array<Kept?>): Entry? {
        // The runs, by place.
        val runs = ArrayList<IntArray>()
        var at = 0
        var last = -1
        while (at < n) {
            val k = placeOf(hashes(at))
            if (k < 0 || k <= last) return null
            var end = at + 1
            while (end < n && placeOf(hashes(end)) == k) end++
            runs.add(intArrayOf(k, at, end)); last = k; at = end
        }
        val chunks = runs.parallelStream().map { (k, first, end) ->
            val md = java.security.MessageDigest.getInstance("SHA-256")
            md.update(SCHEME.toByteArray()); md.update(byteArrayOf((k ushr 8).toByte(), k.toByte()))
            for (i in first until end) md.update(digests(i))
            val digest = md.digest()
            val was = kept[k]
            if (was != null && ("digest" in omit || was.digest.contentEquals(digest))) Chunk(k, first, end, digest, was.crc, was.size, was.deflated, fresh = false)
            else {
                val b = bytes(first, end)
                Chunk(k, first, end, digest, CRC32().apply { update(b) }.value, b.size.toLong(), deflate(b, last = false), fresh = true)
            }
        }.toList()
        val open = byteArrayOf(0x9F.toByte()); val close = byteArrayOf(0xFF.toByte())
        var crc = CRC32().apply { update(open) }.value
        var size = 1L
        for (c in chunks) { crc = crc32Combine(crc, c.crc, c.size); size += c.size }
        crc = crc32Combine(crc, CRC32().apply { update(close) }.value, 1); size += 1
        val parts = ArrayList<ByteArray>(chunks.size + 2)
        parts.add(deflate(open, last = false))
        for (c in chunks) parts.add(c.deflated)
        parts.add(deflate(close, last = true))
        return Entry(parts, crc, size, chunks)
    }

    /** [input] deflated raw at the fastest level: ending the stream when [last], else in a full flush (byte-aligned, no reference back across it). */
    fun deflate(input: ByteArray, last: Boolean): ByteArray {
        val d = Deflater(Deflater.BEST_SPEED, true)
        try {
            val out = java.io.ByteArrayOutputStream(input.size / 4 + 64)
            val buf = ByteArray(64 * 1024)
            d.setInput(input)
            if (last) {
                d.finish()
                while (!d.finished()) out.write(buf, 0, d.deflate(buf))
            } else {
                while (true) {
                    val m = d.deflate(buf, 0, buf.size, Deflater.FULL_FLUSH)
                    out.write(buf, 0, m)
                    if (m < buf.size && d.needsInput()) break
                }
            }
            return out.toByteArray()
        } finally {
            d.end()
        }
    }

    // zlib's crc32_combine: the CRC of A then B from CRC(A), CRC(B) and B's length.
    private fun gf2Times(mat: LongArray, vec: Long): Long {
        var v = vec; var sum = 0L; var i = 0
        while (v != 0L) { if (v and 1L != 0L) sum = sum xor mat[i]; v = v ushr 1; i++ }
        return sum
    }

    private fun gf2Square(square: LongArray, mat: LongArray) { for (k in 0 until 32) square[k] = gf2Times(mat, mat[k]) }

    fun crc32Combine(crc1: Long, crc2: Long, len2: Long): Long {
        if (len2 <= 0) return crc1
        val even = LongArray(32); val odd = LongArray(32)
        odd[0] = 0xedb88320L
        var row = 1L
        for (k in 1 until 32) { odd[k] = row; row = row shl 1 }
        gf2Square(even, odd); gf2Square(odd, even)
        var c1 = crc1; var len = len2
        while (true) {
            gf2Square(even, odd)
            if (len and 1L != 0L) c1 = gf2Times(even, c1)
            len = len shr 1
            if (len == 0L) break
            gf2Square(odd, even)
            if (len and 1L != 0L) c1 = gf2Times(odd, c1)
            len = len shr 1
            if (len == 0L) break
        }
        return c1 xor crc2
    }
}
