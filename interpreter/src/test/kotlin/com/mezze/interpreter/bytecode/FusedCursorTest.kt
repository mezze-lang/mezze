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

    // A MAP's any / all / none: a `{ k, v }` predicate over the PAIR cursor (keys and values in parallel chunks).
    // Built with v = 2k, so a predicate that swapped k and v, or paired a key with another entry's value, fails.
    // Sizes cross every storage: small flat (<= 8), long keys (<= 32), the long trie, and the generic trie
    // (string keys).
    @Test
    fun `map any all none over the pair cursor`() {
        for (n in listOf(1, 7, 8, 9, 31, 32, 33, 100, 513, 1500)) for (strKeys in listOf(false, true)) {
            emitted.clear()
            val key = if (strKeys) "int::to_str { n = x }" else "x"
            val kOf = if (strKeys) "int::from_str { s = k }" else "Some { val = k }"
            val got = MezzeTestHelper.run("""
                use std::collections::seq
                use std::collections::map
                use std::collections::list
                use std::int
                let main = {} -> do
                  let m = map::from_list { xs = list::from_seq { xs = seq::map { xs = seq::range { start = 0, end = $n }, f = { x } -> { k = $key, v = x * 2 } } } }
                  let kv = { k } -> match $kOf is
                    Some { val } -> val
                    None -> 0 - 99
                  let a = if map::all { m = m, p = { k, v } -> v == kv { k = k } * 2 } then 1 else 0
                  let b = if map::any { m = m, p = { k, v } -> kv { k = k } == ${n - 1} && v == ${2 * (n - 1)} } then 2 else 0
                  let c = if map::any { m = m, p = { k, v } -> v == kv { k = k } * 2 + 1 } then 4 else 0
                  let d = if map::none { m = m, p = { k, v } -> v < 0 } then 8 else 0
                  let e = if map::all { m = m, p = { k, v } -> v < ${2 * (n - 1)} } then 16 else 0
                  a + b + c + d + e
                main {}
            """.trimIndent() + "\n")
            assertEquals(1L + 2L + 8L, got, "map n=$n strKeys=$strKeys")
            assertTrue(emitted.any { it.endsWith("(Cursor)") }, "map n=$n did not fuse through the cursor: $emitted")
        }
    }

    // An Int -> Int map whose values are unboxed (long[]) in most trie nodes but GROWN past 64 bits in a few:
    // those nodes keep boxed values, and the pair cursor switches from its long chunks to boxed ones mid-walk.
    @Test
    fun `an Int map with some grown values`() {
        emitted.clear()
        val got = MezzeTestHelper.run("""
            use std::collections::seq
            use std::collections::map
            use std::collections::list
            let main = {} -> do
              let big = 4611686018427387904
              let m = map::from_list { xs = list::from_seq { xs = seq::map { xs = seq::range { start = 0, end = 2000 }, f = { x } -> { k = x, v = if x % 97 == 0 then x * big * 4 else x } } } }
              let a = if map::all { m = m, p = { k, v } -> if k % 97 == 0 then v == k * big * 4 else v == k } then 1 else 0
              let b = if map::any { m = m, p = { k, v } -> k == 1940 && v == 1940 * big * 4 } then 2 else 0
              let c = if map::none { m = m, p = { k, v } -> v < 0 } then 4 else 0
              let d = if map::any { m = m, p = { k, v } -> k == 1999 && v == 1999 } then 8 else 0
              a + b + c + d
            main {}
        """.trimIndent() + "\n")
        assertEquals(15L, got)
        assertTrue(emitted.any { it.endsWith("(Cursor)") }, "did not fuse through the cursor: $emitted")
    }

    // A map's `find` answers the entry `{ k, v }`: unique matches by key and by value, a miss, every storage size.
    @Test
    fun `map find answers the entry`() {
        for (n in listOf(1, 8, 9, 32, 33, 100, 1500)) {
            emitted.clear()
            val got = MezzeTestHelper.run("""
                use std::collections::seq
                use std::collections::map
                use std::collections::list
                let main = {} -> do
                  let m = map::from_list { xs = list::from_seq { xs = seq::map { xs = seq::range { start = 0, end = $n }, f = { x } -> { k = x, v = x * 3 + 1 } } } }
                  let a = match map::find { m = m, p = { k, v } -> k == ${n / 2} } is
                    Some { val } -> val.k * 1000 + val.v
                    None -> 0 - 1
                  let b = match map::find { m = m, p = { k, v } -> v == ${3 * (n - 1) + 1} } is
                    Some { val } -> val.k
                    None -> 0 - 1
                  let c = match map::find { m = m, p = { k, v } -> v == 0 } is
                    Some { val } -> 0 - 2
                    None -> 7
                  a * 100000 + b * 10 + c
                main {}
            """.trimIndent() + "\n")
            val h = n / 2
            assertEquals(((h * 1000L + 3 * h + 1) * 100000L) + (n - 1) * 10L + 7, got, "map find n=$n")
            assertTrue(emitted.any { it.endsWith("(Cursor)") }, "map find n=$n did not fuse through the cursor: $emitted")
        }
    }

    // A FILTER STAGE over a map (`map::any { m = map::filter {...} }`) runs as a `{ k, v }` filter in the same
    // pair-cursor loop; chained filters too. Values against Kotlin at several sizes.
    private fun target(n: Int) = (n / 2) / 5 * 5 + 4

    @Test
    fun `map filter stages then a predicate sink`() {
        for (n in listOf(1, 9, 33, 100, 1500)) {
            emitted.clear()
            val got = MezzeTestHelper.run("""
                use std::collections::seq
                use std::collections::map
                use std::collections::list
                let main = {} -> do
                  let m = map::from_list { xs = list::from_seq { xs = seq::map { xs = seq::range { start = 0, end = $n }, f = { x } -> { k = x, v = x * 2 } } } }
                  let ev = map::filter { m = m, p = { k, v } -> k % 3 == 0 }
                  let a = if map::any { m = map::filter { m = m, p = { k, v } -> k % 3 == 0 }, p = { k, v } -> v == ${2 * ((n - 1) / 3 * 3)} } then 1 else 0
                  let b = if map::all { m = map::filter { m = m, p = { k, v } -> k % 3 == 0 }, p = { k, v } -> k % 3 == 0 && v == k * 2 } then 2 else 0
                  let c = if map::none { m = map::filter { m = map::filter { m = m, p = { k, v } -> k % 3 == 0 }, p = { k, v } -> v % 4 == 0 }, p = { k, v } -> k % 6 != 0 } then 4 else 0
                  let d = match map::find { m = map::filter { m = m, p = { k, v } -> k % 5 == 4 }, p = { k, v } -> k == ${target(n)} } is
                    Some { val } -> val.v
                    None -> 0 - 1
                  a + b + c + d * 8
                main {}
            """.trimIndent() + "\n")
            // A unique match: a map's find answers the first match in its OWN walk order (trie order past 32).
            val t = target(n)
            assertEquals(1L + 2L + 4L + (if (t < n && t % 5 == 4) t * 2L else -1L) * 8, got, "map n=$n")
            assertTrue(emitted.any { it.endsWith("(Cursor)") }, "map n=$n did not fuse through the cursor: $emitted")
        }
    }

    // ONE inline filter under an inline sink is tested branch-free with the sink's predicate (filter & p, or
    // filter & !p for all). Cases where the filter and the predicate disagree, `all` failing, `none` both ways.
    @Test
    fun `a filter and a sink predicate tested together`() {
        for (c in colls) for (n in listOf(0, 1, 17, 100, 1500)) {
            val m = c.mod; val s = c.src; val p = c.p
            fun lit(v: Int) = if (v < 0) "(0 - ${-v})" else "$v"
            val f3 = "$m::filter { $s = xs, p = { $p } -> $p % 3 == 0 }"
            val lim = n / 2
            val got = MezzeTestHelper.run("""
                use std::collections::seq
                use std::collections::$m
                let main = {} -> do
                  let xs = $m::from_seq { xs = seq::range { start = 0, end = $n } }
                  let a = if $m::all { $s = $f3, p = { $p } -> $p < ${lit(lim)} } then 1 else 0
                  let b = if $m::any { $s = $f3, p = { $p } -> $p % 2 == 1 } then 2 else 0
                  let c = if $m::none { $s = $f3, p = { $p } -> $p == ${lit(n - 1)} } then 4 else 0
                  let d = if $m::none { $s = $f3, p = { $p } -> $p == 1 } then 8 else 0
                  let e = match $m::find { $s = $f3, p = { $p } -> $p > ${lit(lim)} } is
                    Some { val } -> if val % 3 == 0 && val > ${lit(lim)} then 16 else 0 - 1000
                    None -> 0
                  a + b + c + d + e
                main {}
            """.trimIndent() + "\n")
            val m3 = (0 until n).filter { it % 3 == 0 }
            val want = (if (m3.all { it < lim }) 1L else 0L) + (if (m3.any { it % 2 == 1 }) 2L else 0L) +
                (if (m3.none { it == n - 1 }) 4L else 0L) + 8L + (if (m3.any { it > lim }) 16L else 0L)
            assertEquals(want, got, "$m n=$n")
        }
    }
}
