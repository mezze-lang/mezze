package com.mezze.interpreter.bytecode

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A bare `any` / `all` / `none` / `find` over a deque, set or sorted set fuses into a loop fed by a CHUNKED
 * CURSOR (SourceIR.RawCursor, 2026-12-23) instead of running the native, which called the predicate through an
 * indirect call per element. The cursor pulls 16, 32, … 512 elements a refill, so every size below straddles
 * a refill boundary (and the set sizes straddle the 32-element switch to a trie, whose iterator is now lazy).
 * Each answer is checked against Kotlin; `find` with a many-match predicate is checked against the
 * collection's own `to_seq` order, which is the native's walk order.
 */
class FusedCursorTest {
    private val emitted = mutableListOf<String>()

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
        BytecodeCompiler.FUSED_EMITS.set(emitted)
    }

    @AfterEach
    fun tearDown() {
        BytecodeCompiler.FUSED_EMITS.remove()
    }

    private val sizes = listOf(0, 1, 15, 16, 17, 33, 48, 49, 100, 511, 512, 513, 1500)

    private data class Coll(val mod: String, val src: String, val p: String)

    private val colls = listOf(
        Coll("deque", "d", "x"),
        Coll("set", "s", "val"),
        Coll("sorted_set", "s", "val"),
    )

    /** One program per collection and size: a sum of encoded answers, so one run checks them all. */
    private fun program(c: Coll, n: Int): String {
        val m = c.mod; val s = c.src; val p = c.p
        val mk = "let xs = $m::from_seq { xs = seq::range { start = 0, end = $n } }"
        fun b(e: String) = "(if $e then 1 else 0)"
        fun lit(v: Int) = if (v < 0) "(0 - ${-v})" else "$v"
        fun opt(e: String) = "(match $e is\n      Some { val } -> val + 1\n      None -> 0)"
        val terms = listOf(
            b("$m::any { $s = xs, p = { $p } -> $p == ${lit(n - 1)} }"),            // last element
            b("$m::any { $s = xs, p = { $p } -> $p == ${n / 2} }") + " * 2",   // middle
            b("$m::any { $s = xs, p = { $p } -> $p < 0 }") + " * 4",           // none match: walks all
            b("$m::all { $s = xs, p = { $p } -> $p >= 0 }") + " * 8",          // all match: walks all
            b("$m::all { $s = xs, p = { $p } -> $p < ${lit(n - 1)} }") + " * 16",   // fails only at the max
            b("$m::none { $s = xs, p = { $p } -> $p == ${n / 3} }") + " * 32",
            opt("$m::find { $s = xs, p = { $p } -> $p == ${n / 2} }") + " * 64",
            opt("$m::find { $s = xs, p = { $p } -> $p > ${n * 2} }") + " * 1000000",
        )
        return """
            use std::collections::seq
            use std::collections::$m
            let main = {} -> do
              $mk
              ${terms.joinToString(" +\n              ")}
            main {}
        """.trimIndent() + "\n"
    }

    private fun expected(n: Int): Long {
        fun b(x: Boolean) = if (x) 1L else 0L
        val xs = (0 until n)
        return b(n - 1 in xs) + b(n / 2 in xs) * 2 + b(false) * 4 + b(true) * 8 +
            b(xs.all { it < n - 1 }) * 16 + b(n / 3 !in xs) * 32 +
            (if (n / 2 in xs) n / 2 + 1L else 0L) * 64 + 0L
    }

    @Test
    fun `every predicate sink on every collection and size, fused`() {
        for (c in colls) for (n in sizes) {
            emitted.clear()
            val got = MezzeTestHelper.run(program(c, n))
            assertEquals(expected(n), got, "${c.mod} n=$n")
            assertTrue("FusedLoop(Cursor)" in emitted, "${c.mod} n=$n did not fuse through the cursor: $emitted")
        }
    }

    @Test
    fun `find with many matches returns the first in the collection's own order`() {
        for (c in colls) for (n in listOf(17, 100, 513, 1500)) {
            val m = c.mod; val s = c.src; val p = c.p
            val got = MezzeTestHelper.run("""
                use std::collections::seq
                use std::collections::$m
                let main = {} -> do
                  let xs = $m::from_seq { xs = seq::map { xs = seq::range { start = 0, end = $n }, f = { x } -> x * 7919 % 10007 } }
                  let fused = match $m::find { $s = xs, p = { $p } -> $p % 5 == 3 } is
                    Some { val } -> val
                    None -> 0 - 1
                  let walked = match seq::find { xs = $m::to_seq { $s = xs }, p = { x } -> x % 5 == 3 } is
                    Some { val } -> val
                    None -> 0 - 1
                  if fused == walked then 1 else 0
                main {}
            """.trimIndent() + "\n")
            assertEquals(1L, got, "${c.mod} n=$n: find disagrees with the collection's walk order")
        }
    }

    @Test
    fun `a set of strings, through the generic trie`() {
        val got = MezzeTestHelper.run("""
            use std::collections::seq
            use std::collections::set
            use std::int
            let main = {} -> do
              let xs = set::from_seq { xs = seq::map { xs = seq::range { start = 0, end = 300 }, f = { x } -> int::to_str { n = x } } }
              (if set::any { s = xs, p = { val } -> val == "299" } then 1 else 0) +
              (if set::all { s = xs, p = { val } -> val != "x" } then 2 else 0) +
              (if set::none { s = xs, p = { val } -> val == "300" } then 4 else 0)
            main {}
        """.trimIndent() + "\n")
        assertEquals(7L, got)
        assertTrue("FusedLoop(Cursor)" in emitted, "did not fuse through the cursor: $emitted")
    }

    // A deque built from the FRONT has its head away from slot 0, so a chunk crosses the end of the ring
    // buffer: the cursor's bulk fill copies two segments. Order is checked through find_index.
    @Test
    fun `a deque whose ring wraps`() {
        for (n in listOf(5, 16, 17, 100, 600)) {
            val got = MezzeTestHelper.run("""
                use std::collections::seq
                use std::collections::deque
                let main = {} -> do
                  let back = seq::fold { xs = seq::range { start = 0, end = $n }, init = deque::empty {}, f = { acc, x } -> deque::push_back { d = acc, x = x } }
                  let d = seq::fold { xs = seq::range { start = 0, end = $n }, init = back, f = { acc, x } -> deque::push_front { d = acc, x = 0 - 1 - x } }
                  let idx = match deque::find_index { d = d, p = { val } -> val == ${n / 2} } is
                    Some { val } -> val
                    None -> 0 - 1
                  let all = if deque::all { d = d, p = { x } -> x > 0 - ${n + 1} } then 1 else 0
                  let lo = match deque::find { d = d, p = { x } -> x < 0 } is
                    Some { val } -> val
                    None -> 0
                  idx * 100 + all * 10 + (if lo == 0 - $n then 1 else 0)
                main {}
            """.trimIndent() + "\n")
            assertEquals((n + n / 2) * 100L + 10L + 1L, got, "deque n=$n")
        }
        assertTrue("FusedLoop(Cursor)" in emitted, "did not fuse through the cursor: $emitted")
    }

    // A STAGED chain (filter, then the sink) over these collections takes the cursor too, instead of the
    // `to_seq` copy: filter evens, then any / all / find, at sizes around the chunk and trie boundaries.
    @Test
    fun `a filter stage then a predicate sink`() {
        for (c in colls) for (n in listOf(0, 1, 17, 33, 100, 513, 1500)) {
            emitted.clear()
            val m = c.mod; val s = c.src; val p = c.p
            fun lit(v: Int) = if (v < 0) "(0 - ${-v})" else "$v"
            val ev = "$m::filter { $s = xs, p = { $p } -> $p % 2 == 0 }"
            val got = MezzeTestHelper.run("""
                use std::collections::seq
                use std::collections::$m
                let main = {} -> do
                  let xs = $m::from_seq { xs = seq::range { start = 0, end = $n } }
                  (if $m::any { $s = $ev, p = { $p } -> $p == ${lit(n - 1)} } then 1 else 0) +
                  (if $m::all { $s = $ev, p = { $p } -> $p % 2 == 0 } then 2 else 0) +
                  (if $m::any { $s = $ev, p = { $p } -> $p % 2 == 1 } then 4 else 0) +
                  (match $m::find { $s = $ev, p = { $p } -> $p == ${lit(n / 2)} } is
                    Some { val } -> (val + 1) * 8
                    None -> 0)
                main {}
            """.trimIndent() + "\n")
            val evens = (0 until n).filter { it % 2 == 0 }
            val want = (if (n - 1 in evens) 1L else 0L) + 2L + 0L + (if (n / 2 in evens) (n / 2 + 1L) * 8 else 0L)
            assertEquals(want, got, "$m n=$n")
            assertTrue("FusedLoop(Cursor)" in emitted, "$m n=$n staged chain did not fuse through the cursor: $emitted")
        }
    }

    // NonEmptyList's predicate sinks (`any`, `all`) take the cursor too, across chunk boundaries.
    @Test
    fun `nonemptylist any and all`() {
        for (n in listOf(1, 15, 16, 17, 100, 513, 1500)) {
            emitted.clear()
            val got = MezzeTestHelper.run("""
                use std::collections::seq
                use std::collections::nonemptylist
                let main = {} -> do
                  match nonemptylist::from_seq { xs = seq::range { start = 0, end = $n } } is
                    Some { val } ->
                      (if nonemptylist::any { xs = val, p = { x } -> x == ${n - 1} } then 1 else 0) +
                      (if nonemptylist::any { xs = val, p = { x } -> x < 0 } then 2 else 0) +
                      (if nonemptylist::all { xs = val, p = { x } -> x >= 0 } then 4 else 0) +
                      (if nonemptylist::all { xs = val, p = { x } -> x < ${n - 1} } then 8 else 0)
                    None -> 0 - 1
                main {}
            """.trimIndent() + "\n")
            assertEquals(1L + 4L, got, "nonemptylist n=$n")
            assertTrue(emitted.any { it.endsWith("(Cursor)") }, "nonemptylist n=$n did not fuse through the cursor: $emitted")
        }
    }
}
