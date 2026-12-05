package com.mezze.language.ast

import java.io.OutputStream

/**
 * Types too large to write out in memory, printed as they are written.
 *
 * The printer ([prettyPrintType] and its kin) hands back, for a type that written
 * out would be huge — a doubling type is a graph of n parts that prints as 2^n —
 * a short stand-in: two private-use characters around a number. It names a
 * [Printed] kept here, which holds the type's graph and how to print each part
 * of it. Whoever writes the text out ([writeTo], or [ExpandingStream] around a
 * process's output) writes the full type in its place, a part at a time, holding
 * no more than the parts on the way down to the one being written.
 *
 * The stand-in is never shown: every place text leaves the process writes it
 * through here. Where an API takes a whole String ([expanded]), the full text is
 * made — as large as the type is.
 */
object LargeTypes {
    private const val OPEN = ''
    private const val CLOSE = ''
    private const val SLOT = ''
    private const val PAREN_SLOT = ''
    private const val SLOT_END = ''

    /** What a stand-in names: a printed text whose slots are large parts, and how to print a part. */
    class Printed internal constructor(
        val text: String,
        val slots: List<MezzeType>,
        val print: (MezzeType) -> Pair<String, List<MezzeType>>,
    )

    private val printed = java.util.concurrent.ConcurrentHashMap<Int, Printed>()
    private val ids = java.util.concurrent.atomic.AtomicInteger()

    internal fun register(text: String, slots: List<MezzeType>, print: (MezzeType) -> Pair<String, List<MezzeType>>): String {
        val id = ids.incrementAndGet()
        printed[id] = Printed(text, slots, print)
        return "$OPEN$id$CLOSE"
    }

    internal fun slot(n: Int): String = "$SLOT$n$SLOT_END"

    /** [rendered] as a type argument, where it is a slot: one the writer parenthesises if its text needs it. */
    internal fun parenthesizedSlot(rendered: String): String? =
        if (rendered.length > 2 && rendered[0] == SLOT && rendered.last() == SLOT_END && rendered.indexOf(SLOT_END) == rendered.length - 1)
            PAREN_SLOT + rendered.substring(1) else null

    /** Whether [text] holds a type left to be written out. */
    fun holds(text: CharSequence): Boolean {
        for (i in text.indices) if (text[i] == OPEN) return true
        return false
    }

    /** [text] in full. Only where a whole String is unavoidable: it is as large as the types it holds. */
    fun expanded(text: String): String = if (!holds(text)) text else StringBuilder(text.length).also { writeTo(text, it) }.toString()

    /** [text] written to [out], every type in it written out in full. */
    fun writeTo(text: CharSequence, out: Appendable) {
        writeTemplate(text, emptyList(), null, out)
    }

    private fun writeTemplate(text: CharSequence, slots: List<MezzeType>, print: ((MezzeType) -> Pair<String, List<MezzeType>>)?, out: Appendable) {
        var i = 0
        val n = text.length
        var from = 0
        while (i < n) {
            val c = text[i]
            if (c != OPEN && c != SLOT && c != PAREN_SLOT) { i++; continue }
            val end = text.indexOfAny(if (c == OPEN) CLOSE else SLOT_END, i + 1)
            val num = if (end < 0) null else text.subSequence(i + 1, end).toString().toIntOrNull()
            if (num == null) { i++; continue }
            if (from < i) out.append(text, from, i)
            if (c == OPEN) {
                printed[num]?.let { writeTemplate(it.text, it.slots, it.print, out) }
            } else if (print != null && num < slots.size) {
                val (shell, inner) = print(slots[num])
                val paren = c == PAREN_SLOT && spaceAtTop(shell)
                if (paren) out.append('(')
                writeTemplate(shell, inner, print, out)
                if (paren) out.append(')')
            }
            i = end + 1
            from = i
        }
        if (from < n) out.append(text, from, n)
    }

    private fun CharSequence.indexOfAny(ch: Char, start: Int): Int {
        for (k in start until length) if (this[k] == ch) return k
        return -1
    }

    /** Whether a part's shell has a separator outside brackets — what [parenthesizeTypeArg] asks of a written-out part. */
    private fun spaceAtTop(shell: String): Boolean {
        var depth = 0
        for (c in shell) when (c) {
            '{', '[', '(' -> depth++
            '}', ']', ')' -> depth--
            ' ' -> if (depth == 0) return true
        }
        return false
    }

    /**
     * An output stream that writes every type left to be written out in full, in place of its stand-in:
     * what a process's standard output is wrapped in, so whatever prints a diagnostic writes the type.
     * Text passes through as it comes; only a stand-in is held, until it is complete.
     */
    class ExpandingStream(private val out: OutputStream) : OutputStream() {
        // UTF-8 of U+E000 is EE 80 80, of U+E001 EE 80 81.
        private val pending = java.io.ByteArrayOutputStream()
        private var state = 0   // 0: text; 1..2: lead bytes of OPEN seen; 3: inside a stand-in

        override fun write(b: Int) {
            val x = b and 0xFF
            when (state) {
                0 -> if (x == 0xEE) { pending.write(x); state = 1 } else out.write(x)
                1 -> if (x == 0x80) { pending.write(x); state = 2 } else { flushPending(); state = 0; write(b) }
                2 -> if (x == 0x80) { pending.reset(); state = 3 } else { flushPending(); state = 0; write(b) }
                else -> {
                    pending.write(x)
                    val bytes = pending.toByteArray()
                    var k = 0
                    while (k < bytes.size && bytes[k] in '0'.code.toByte()..'9'.code.toByte()) k++
                    val tail = bytes.size - k
                    val close = byteArrayOf(0xEE.toByte(), 0x80.toByte(), 0x81.toByte())
                    val prefix = k > 0 && tail <= 3 && (0 until tail).all { bytes[k + it] == close[it] }
                    if (prefix && tail == 3) {
                        val id = String(bytes, 0, k, Charsets.US_ASCII)
                        pending.reset(); state = 0
                        val w = out.bufferedWriter(Charsets.UTF_8)
                        writeTo("$OPEN$id$CLOSE", w)
                        w.flush()
                    } else if (!prefix && !(k == bytes.size)) {
                        // Not a stand-in after all: what was held is written as it came.
                        out.write(byteArrayOf(0xEE.toByte(), 0x80.toByte(), 0x80.toByte()))
                        pending.writeTo(out); pending.reset(); state = 0
                    }
                }
            }
        }

        private fun flushPending() { pending.writeTo(out); pending.reset() }

        override fun flush() = out.flush()
        override fun close() { flush(); out.close() }
    }
}
