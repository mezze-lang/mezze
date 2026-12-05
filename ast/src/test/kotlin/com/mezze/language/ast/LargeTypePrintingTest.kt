package com.mezze.language.ast

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A type that doubles at every level — `R0 = { a: 'a, b: 'a }`, `Rk = { a: R(k-1), b: R(k-1) }`,
 * each level one object holding the level below twice — prints in FULL, never as a notation,
 * and is never written out in memory to do it: the printer hands back a stand-in, and the text is
 * made as it is written ([LargeTypes]).
 */
class LargeTypePrintingTest {
    private val a = MezzeType.VarType(TypeVar("t", id = 1))

    private fun doubling(levels: Int): MezzeType {
        var r: MezzeType = MezzeType.RecordType(mapOf("a" to a, "b" to a))
        repeat(levels) { r = MezzeType.RecordType(mapOf("a" to r, "b" to r)) }
        return r
    }

    /** The full text, built here the plain way. */
    private fun expected(levels: Int): String {
        var s = "{ a: 'a, b: 'a }"
        repeat(levels) { s = "{ a: $s, b: $s }" }
        return s
    }

    /** Length of the full text: 16 at level 0, 12 + twice the level below after. */
    private fun expectedLength(levels: Int): Long {
        var n = 16L
        repeat(levels) { n = 12 + 2 * n }
        return n
    }

    private fun allocated(body: () -> Unit): Long {
        val bean = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val id = Thread.currentThread().threadId()
        val before = bean.getThreadAllocatedBytes(id)
        body()
        return bean.getThreadAllocatedBytes(id) - before
    }

    /** Counts what is written to it, keeping none of it. */
    private class Counting(private val limit: Long = Long.MAX_VALUE) : Appendable {
        var n = 0L
        override fun append(csq: CharSequence?): Appendable { n += csq?.length ?: 4; check(n <= limit) { "written past $limit" }; return this }
        override fun append(csq: CharSequence?, start: Int, end: Int): Appendable { n += end - start; check(n <= limit) { "written past $limit" }; return this }
        override fun append(c: Char): Appendable { n++; check(n <= limit) { "written past $limit" }; return this }
    }

    @Test
    fun `a small doubling type prints exactly as before, and a large one in full, with no notation`() {
        for (levels in listOf(0, 3, 6)) assertEquals(expected(levels), prettyPrintType(doubling(levels)))
        // Past the size where the printer hands back a stand-in: written out, the same full text.
        for (levels in listOf(11, 12, 13)) {
            val printed = prettyPrintType(doubling(levels))
            assertTrue(LargeTypes.holds(printed), "level $levels is left to the writer")
            val full = LargeTypes.expanded(printed)
            assertEquals(expected(levels), full)
            assertTrue('%' !in full && "where" !in full)
        }
    }

    @Test
    fun `an argument that is a large part is parenthesised as its full text needs`() {
        val big = MezzeType.TypeApplication("Box", listOf(doubling(12)))
        val inner = MezzeType.TypeApplication("Opt", listOf(MezzeType.TypeApplication("Box", listOf(doubling(12)))))
        assertEquals("Box ${expected(12)}", LargeTypes.expanded(prettyPrintType(big)))
        assertEquals("Opt (Box ${expected(12)})", LargeTypes.expanded(prettyPrintType(inner)))
    }

    @Test
    fun `written out, the printed length is the full expansion and the memory per character stays flat`() {
        val levels = listOf(14, 15, 16, 17)
        val perChar = levels.map { l ->
            val t = doubling(l)
            val out = Counting()
            val bytes = allocated { LargeTypes.writeTo(prettyPrintType(t), out) }
            assertEquals(expectedLength(l), out.n, "level $l prints its full expansion")
            bytes.toDouble() / out.n
        }
        // Allocation follows the text written, not more: no level costs more per character than the first.
        for (i in 1 until perChar.size) assertTrue(perChar[i] <= perChar[0] * 1.5, "per character: $perChar")
    }

    @Test
    fun `a type of a trillion parts is printed without running out of memory, and starts being written at once`() {
        val sizes = listOf(12, 24, 48, 96)
        val made = sizes.map { l -> val t = doubling(l); allocated { prettyPrintType(t) } }
        // Making the stand-in is linear in the graph: within three times for any one doubling of the levels.
        for (i in 1 until made.size) assertTrue(made[i] <= made[i - 1] * 3, "printing allocated $made")
        val printed = prettyPrintType(doubling(96))
        val out = Counting(limit = 1_000_000)
        val stopped = runCatching { LargeTypes.writeTo(printed, out) }
        assertTrue(stopped.isFailure && out.n > 999_000, "the first million characters are written as they come")
        assertTrue(expected(3) in StringBuilder().also { sb -> runCatching { LargeTypes.writeTo(printed, LimitedBuilder(sb, 10_000)) } }.toString())
    }

    private class LimitedBuilder(private val sb: StringBuilder, private val limit: Int) : Appendable {
        override fun append(csq: CharSequence?): Appendable { sb.append(csq); check(sb.length <= limit); return this }
        override fun append(csq: CharSequence?, start: Int, end: Int): Appendable { sb.append(csq, start, end); check(sb.length <= limit); return this }
        override fun append(c: Char): Appendable { sb.append(c); check(sb.length <= limit); return this }
    }

    @Test
    fun `a process's output writes the full type in place of its stand-in`() {
        val bytes = java.io.ByteArrayOutputStream()
        val ps = java.io.PrintStream(LargeTypes.ExpandingStream(bytes), true, Charsets.UTF_8)
        ps.println("expected ${prettyPrintType(doubling(12))} — é")
        ps.flush()
        assertEquals("expected ${expected(12)} — é\n", bytes.toString(Charsets.UTF_8))
    }
}
