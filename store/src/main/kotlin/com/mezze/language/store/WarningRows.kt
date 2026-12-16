package com.mezze.language.store

/**
 * A module's warnings as one compact value: what [MezzeStore.putCheckedWarnings] keeps in one row per
 * module, and what printing them walks without making a [WarningRow] (see [Cursor]).
 *
 * The value starts with [MARK] and a format byte (1). Each warning, in order: its code (length + 1, 0 for
 * none, then UTF-8), its file (the same), its start line and column and end line and column, its message
 * (length, then UTF-8) and its extra (as its code) — every number an unsigned LEB128 varint.
 *
 * A value without the mark is of the first format, whose warnings have no extra: its first byte is a
 * code's length, which is never [MARK]. No warnings is no bytes.
 */
object WarningRows {
    /** What a value of the format with extras starts with: no varint of a code's length is ever this byte. */
    const val MARK: Byte = 0xFF.toByte()

    fun encode(rows: List<WarningRow>): ByteArray {
        if (rows.isEmpty()) return ByteArray(0)
        val out = Out(64 * rows.size + 16)
        out.bytes(byteArrayOf(MARK, 1))
        for (r in rows) {
            out.text(r.code)
            out.text(r.file)
            out.varint(r.startLine); out.varint(r.startCol); out.varint(r.endLine); out.varint(r.endCol)
            val m = r.message.toByteArray(Charsets.UTF_8)
            out.varint(m.size); out.bytes(m)
            out.text(r.extra)
        }
        return out.done()
    }

    fun decode(data: ByteArray): List<WarningRow> {
        val rows = ArrayList<WarningRow>()
        val c = Cursor(data)
        while (c.next()) rows += WarningRow(c.code(), c.file(), c.startLine, c.startCol, c.endLine, c.endCol, c.message(), c.extra())
        return rows
    }

    /**
     * The warnings of one encoded value, one at a time: after [next], the numbers are fields, and each text
     * is its offset and length in [data] — read as a string only when asked for.
     */
    class Cursor(val data: ByteArray) {
        /** Whether each warning has an extra: a value of the format with them. */
        private val extras = data.size >= 2 && data[0] == MARK
        private var at = if (extras) 2 else 0
        var codeAt = 0; private set
        /** -1 for none. */
        var codeLength = -1; private set
        var fileAt = 0; private set
        /** -1 for none. */
        var fileLength = -1; private set
        var startLine = 0; private set
        var startCol = 0; private set
        var endLine = 0; private set
        var endCol = 0; private set
        var messageAt = 0; private set
        var messageLength = 0; private set
        var extraAt = 0; private set
        /** -1 for none. */
        var extraLength = -1; private set

        /** Moves to the next warning; false when there is none. */
        fun next(): Boolean {
            if (at >= data.size) return false
            codeLength = varint() - 1; codeAt = at; if (codeLength > 0) at += codeLength
            fileLength = varint() - 1; fileAt = at; if (fileLength > 0) at += fileLength
            startLine = varint(); startCol = varint(); endLine = varint(); endCol = varint()
            messageLength = varint(); messageAt = at; at += messageLength
            if (extras) { extraLength = varint() - 1; extraAt = at; if (extraLength > 0) at += extraLength } else extraLength = -1
            check(at <= data.size) { "a kept warning runs past its row" }
            return true
        }

        fun code(): String? = if (codeLength < 0) null else String(data, codeAt, codeLength, Charsets.UTF_8)
        fun file(): String? = if (fileLength < 0) null else String(data, fileAt, fileLength, Charsets.UTF_8)
        fun message(): String = String(data, messageAt, messageLength, Charsets.UTF_8)
        fun extra(): String? = if (extraLength < 0) null else String(data, extraAt, extraLength, Charsets.UTF_8)

        private fun varint(): Int {
            var v = 0
            var shift = 0
            while (true) {
                check(at < data.size) { "a kept warning ends inside a number" }
                val b = data[at++].toInt()
                v = v or ((b and 0x7f) shl shift)
                if (b and 0x80 == 0) return v
                shift += 7
            }
        }
    }

    private class Out(size: Int) {
        var buf = ByteArray(size)
        var n = 0

        fun room(k: Int) { if (n + k > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, n + k)) }

        fun varint(v: Int) {
            room(5)
            var x = v
            while (x and 0x7f.inv() != 0) { buf[n++] = ((x and 0x7f) or 0x80).toByte(); x = x ushr 7 }
            buf[n++] = x.toByte()
        }

        fun bytes(b: ByteArray) { room(b.size); System.arraycopy(b, 0, buf, n, b.size); n += b.size }

        fun text(s: String?) {
            if (s == null) { varint(0); return }
            val b = s.toByteArray(Charsets.UTF_8)
            varint(b.size + 1); bytes(b)
        }

        fun done(): ByteArray = buf.copyOf(n)
    }
}

/** A module's kept warnings as they are kept: the [key] they were put under, how many ([count]), and [data] ([WarningRows]). */
class WarningsBlob(val key: String, val count: Int, val data: ByteArray)
