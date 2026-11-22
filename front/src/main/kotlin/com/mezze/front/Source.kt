package com.mezze.front

import com.mezze.language.typedast.Hash
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * One source text — a file, or what a macro expansion produced — as UTF-8 bytes.
 * Everything that points into it does so by byte offset; a line and column are
 * worked out only when a person is shown one.
 */
class SourceFile(val id: Int, val path: String, val text: ByteArray) {

    /** SHA-512 of the bytes: what a module's cache key starts from. */
    val hash: Hash by lazy {
        Hash(java.security.MessageDigest.getInstance("SHA-512").digest(text).joinToString("") { "%02x".format(it) })
    }

    /** The byte offset each line starts at; line 1 starts at 0. */
    val lineStarts: IntArray = run {
        var n = 1
        for (b in text) if (b == NEWLINE) n++
        val starts = IntArray(n)
        var line = 1
        for (i in text.indices) if (text[i] == NEWLINE) starts[line++] = i + 1
        starts
    }

    /** The 1-based line [offset] is on. */
    fun line(offset: Int): Int {
        checkOffset(offset)
        val i = java.util.Arrays.binarySearch(lineStarts, offset)
        return if (i >= 0) i + 1 else -i - 1
    }

    /**
     * The 1-based column of [offset], in UTF-16 units — what an editor and the
     * old `Loc` count, so a non-ASCII character before it moves it by what the
     * editor shows, not by its UTF-8 length.
     */
    fun column(offset: Int): Int {
        val start = lineStarts[line(offset) - 1]
        var units = 0
        var i = start
        while (i < offset) {
            val b = text[i].toInt() and 0xff
            val len = when {
                b < 0x80 -> 1
                b < 0xe0 -> 2
                b < 0xf0 -> 3
                else -> 4
            }
            units += if (len == 4) 2 else 1
            i += len
        }
        return units + 1
    }

    private fun checkOffset(offset: Int) {
        if (offset < 0 || offset > text.size) throw IndexOutOfBoundsException("Offset $offset outside $path (${text.size} bytes)")
    }

    private companion object {
        const val NEWLINE = '\n'.code.toByte()
    }
}

/**
 * A range of a source as one `Long`: start in the high half, end (exclusive) in
 * the low. A node carries one of these instead of a location object.
 */
object Span {
    fun of(start: Int, end: Int): Long {
        require(start in 0..end) { "A span starts at or before it ends: $start..$end" }
        return (start.toLong() shl 32) or end.toLong()
    }

    fun start(span: Long): Int = (span ushr 32).toInt()
    fun end(span: Long): Int = span.toInt()
    fun length(span: Long): Int = end(span) - start(span)

    /** From the start of [a] to the end of [b]. */
    fun cover(a: Long, b: Long): Long = of(start(a), end(b))
}

/** Every source this process has read, by [SourceFile.id]. Add-only; reads take no lock. */
class Sources {
    @Volatile private var files = AtomicReferenceArray<SourceFile?>(64)
    @Volatile var size = 0
        private set
    private val lock = Any()

    fun add(path: String, text: ByteArray): SourceFile = synchronized(lock) {
        val id = size
        if (id == files.length()) {
            val bigger = AtomicReferenceArray<SourceFile?>(id * 2)
            for (i in 0 until id) bigger.set(i, files.get(i))
            files = bigger
        }
        val file = SourceFile(id, path, text)
        files.set(id, file)
        size = id + 1
        file
    }

    operator fun get(id: Int): SourceFile {
        if (id < 0 || id >= size) throw IndexOutOfBoundsException("No source $id ($size read)")
        return files.get(id)!!
    }
}
