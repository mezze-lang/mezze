package com.mezze.front

import java.util.concurrent.atomic.AtomicIntegerArray

/**
 * Every name the front end meets — a field, a constructor, a declaration, a
 * module path segment — as an `Int` symbol. Equal names are one symbol, so a
 * name is compared, hashed and stored as an int from the lexer on.
 *
 * Shared by every thread, add-only. A lookup takes no lock: names repeat far
 * more than they appear for the first time, so only adding a new one locks.
 * The lexer interns straight from the source bytes ([intern] with a slice);
 * nothing is allocated for a name already known.
 *
 * Publication: an id's bytes and hash are written, then its table slot, with a
 * volatile write; a reader that sees the slot (volatile read) sees the bytes.
 * Pages are never moved, only added, so a page a reader holds stays valid.
 */
class Interner(initialCapacity: Int = 1024) {

    private class Table(val slots: AtomicIntegerArray) {
        val mask = slots.length() - 1
    }

    @Volatile private var table = Table(AtomicIntegerArray(tableSizeFor(initialCapacity)))
    @Volatile private var bytePages: Array<Array<ByteArray?>> = arrayOf(arrayOfNulls(PAGE))
    @Volatile private var hashPages: Array<IntArray> = arrayOf(IntArray(PAGE))
    @Volatile private var stringPages: Array<Array<String?>> = arrayOf(arrayOfNulls(PAGE))

    /** How many distinct names there are; ids are `0 until size`. */
    @Volatile var size = 0
        private set

    private val lock = Any()

    fun intern(name: String): Int {
        val bytes = name.encodeToByteArray()
        return intern(bytes, 0, bytes.size, name)
    }

    /** The name in `src[start until start + len]`, UTF-8. */
    fun intern(src: ByteArray, start: Int, len: Int): Int = intern(src, start, len, null)

    /** The symbol for [name] if it has one, or -1 — never adds. */
    fun find(name: String): Int {
        val bytes = name.encodeToByteArray()
        return find(table, hash(bytes, 0, bytes.size), bytes, 0, bytes.size)
    }

    fun name(symbol: Int): String {
        checkId(symbol)
        val page = stringPages[symbol ushr SHIFT]
        page[symbol and MASK]?.let { return it }
        // Benign race: two threads may decode it, both get equal strings.
        return String(bytesOf(symbol), Charsets.UTF_8).also { page[symbol and MASK] = it }
    }

    /** The name's UTF-8 bytes. Not a copy: never write to it. */
    fun bytes(symbol: Int): ByteArray {
        checkId(symbol)
        return bytesOf(symbol)
    }

    private fun intern(src: ByteArray, start: Int, len: Int, asString: String?): Int {
        val h = hash(src, start, len)
        val found = find(table, h, src, start, len)
        if (found >= 0) return found
        synchronized(lock) {
            val again = find(table, h, src, start, len)
            if (again >= 0) return again
            val id = size
            if (id ushr SHIFT == bytePages.size) addPage()
            bytePages[id ushr SHIFT][id and MASK] = src.copyOfRange(start, start + len)
            hashPages[id ushr SHIFT][id and MASK] = h
            if (asString != null) stringPages[id ushr SHIFT][id and MASK] = asString
            size = id + 1
            var t = table
            if ((id + 1) * 2 > t.slots.length()) t = grow(t, id + 1)
            put(t, id, h)
            table = t
            return id
        }
    }

    private fun find(t: Table, h: Int, src: ByteArray, start: Int, len: Int): Int {
        var i = h and t.mask
        while (true) {
            val v = t.slots.get(i)
            if (v == 0) return -1
            val id = v - 1
            if (hashPages[id ushr SHIFT][id and MASK] == h) {
                val b = bytesOf(id)
                if (b.size == len && java.util.Arrays.equals(b, 0, len, src, start, start + len)) return id
            }
            i = (i + 1) and t.mask
        }
    }

    private fun put(t: Table, id: Int, h: Int) {
        var i = h and t.mask
        while (t.slots.get(i) != 0) i = (i + 1) and t.mask
        t.slots.set(i, id + 1)
    }

    /** A table twice the size holding every id so far; published by the caller. */
    private fun grow(old: Table, count: Int): Table {
        val t = Table(AtomicIntegerArray(old.slots.length() * 2))
        for (id in 0 until count - 1) put(t, id, hashPages[id ushr SHIFT][id and MASK])
        return t
    }

    private fun addPage() {
        bytePages = bytePages.copyOf(bytePages.size + 1).also { it[it.size - 1] = arrayOfNulls(PAGE) }.requireNoNulls()
        hashPages = hashPages.copyOf(hashPages.size + 1).also { it[it.size - 1] = IntArray(PAGE) }.requireNoNulls()
        stringPages = stringPages.copyOf(stringPages.size + 1).also { it[it.size - 1] = arrayOfNulls(PAGE) }.requireNoNulls()
    }

    private fun bytesOf(id: Int): ByteArray = bytePages[id ushr SHIFT][id and MASK]!!

    private fun checkId(symbol: Int) {
        if (symbol < 0 || symbol >= size) throw IndexOutOfBoundsException("No symbol $symbol (${size} interned)")
    }

    companion object {
        private const val SHIFT = 12
        private const val PAGE = 1 shl SHIFT
        private const val MASK = PAGE - 1

        private fun tableSizeFor(capacity: Int): Int = Integer.highestOneBit(maxOf(16, capacity * 2) - 1) shl 1

        /** FNV-1a over the bytes, then mixed so nearby names spread over the table. */
        internal fun hash(src: ByteArray, start: Int, len: Int): Int {
            var h = -0x7ee3623b
            for (i in start until start + len) h = (h xor (src[i].toInt() and 0xff)) * 0x01000193
            h = h xor (h ushr 16)
            return h * -0x7a143595
        }
    }
}
