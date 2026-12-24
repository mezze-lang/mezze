package com.mezze.interpreter.bytecode

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `seq::span { xs, p }` is rewritten at its call site into a fused `take_while` plus a `drop` by count
 * (ChainCanonicalizer.trySpanAsTakeWhile, 2026-12-24). Checked: the split at every position of several sizes
 * against Kotlin, that the take_while fused, and that an effectful predicate still runs once per element
 * (prefix + the first failure), as the native ran it.
 */
class SpanFusionTest {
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

    @Test
    fun `span splits where the predicate first fails`() {
        for (n in listOf(0, 1, 5, 100)) for (cut in listOf(0, 1, n / 2, n, n + 3)) {
            emitted.clear()
            val got = MezzeTestHelper.run("""
                use std::collections::seq
                let main = {} -> do
                  let xs = seq::range { start = 0, end = $n }
                  let r = seq::span { xs = xs, p = { x } -> x < $cut }
                  let lsum = seq::fold { xs = r.l, init = 0, f = { acc, x } -> (acc * 3 + x + 1) % 997 }
                  let rsum = seq::fold { xs = r.r, init = 0, f = { acc, x } -> (acc * 3 + x + 1) % 997 }
                  seq::size { xs = r.l } * 1000000 + seq::size { xs = r.r } * 1000 + (lsum + rsum * 7) % 997
                main {}
            """.trimIndent() + "\n")
            val xs = (0 until n).toList()
            val l = xs.takeWhile { it < cut }; val r = xs.drop(l.size)
            fun f(ys: List<Int>) = ys.fold(0L) { acc, x -> (acc * 3 + x + 1) % 997 }
            assertEquals(l.size * 1000000L + r.size * 1000L + (f(l) + f(r) * 7) % 997, got, "n=$n cut=$cut")
            assertTrue(emitted.isNotEmpty(), "n=$n cut=$cut: nothing fused: $emitted")
        }
    }

    @Test
    fun `an effectful predicate runs once per element`() {
        val got = MezzeTestHelper.run("""
            use std::collections::seq
            use std::effects::mutation::{ LocalMut, int_to_mut, read_int, incr }
            let main = {} -> perform LocalMut in do
              let calls = int_to_mut { n = 0 }
              let xs = seq::range { start = 0, end = 10 }
              let r = seq::span { xs = xs, p = { x } -> do
                incr { n = calls, delta = 1 }
                x < 4 }
              seq::size { xs = r.l } * 1000 + seq::size { xs = r.r } * 10 + read_int { n = calls }
            main {}
        """.trimIndent() + "\n")
        assertEquals(4L * 1000 + 6 * 10 + 5, got)
    }

    // Nothing else in this program can fuse: an emission here is the rewritten take_while.
    @Test
    fun `the prefix is a fused loop`() {
        emitted.clear()
        val got = MezzeTestHelper.run("""
            use std::collections::seq
            let main = {} -> do
              let xs = seq::range { start = 0, end = 50 }
              let r = seq::span { xs = xs, p = { x } -> x < 20 }
              seq::size { xs = r.l } * 100 + seq::size { xs = r.r }
            main {}
        """.trimIndent() + "\n")
        assertEquals(20L * 100 + 30, got)
        assertTrue(emitted.isNotEmpty(), "the span's take_while did not fuse: $emitted")
    }

    // list::span is a one-pass native now (not rewritten: no gain for a list). Its split at every cut point.
    @Test
    fun `list span splits`() {
        for (n in listOf(0, 1, 5, 100)) for (cut in listOf(0, 1, n / 2, n, n + 3)) {
            emitted.clear()
            val got = MezzeTestHelper.run("""
                use std::collections::seq
                use std::collections::list
                let main = {} -> do
                  let xs = list::from_seq { xs = seq::range { start = 0, end = $n } }
                  let r = list::span { xs = xs, p = { x } -> x < $cut }
                  list::size { xs = r.l } * 1000000 + list::size { xs = r.r } * 1000 +
                    list::fold_left { xs = r.r, init = 0, f = { acc, x } -> (acc * 3 + x + 1) % 997 }
                main {}
            """.trimIndent() + "\n")
            val xs = (0 until n).toList()
            val l = xs.takeWhile { it < cut }; val r = xs.drop(l.size)
            assertEquals(l.size * 1000000L + r.size * 1000L + r.fold(0L) { acc, x -> (acc * 3 + x + 1) % 997 }, got, "n=$n cut=$cut")
        }
    }
}
