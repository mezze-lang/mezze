package com.mezze.interpreter.bytecode

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * A fused walk over a SLICE reads the slice, in place.
 *
 * Until 2026-12-19 `FusedLongPipeline` took `LongSeqStorage.getArray()`, which materialises a
 * lazy range and copies a view — so every fused walk over a `take`/`drop` result copied its
 * whole input first (`parallel::any`, whose leaves are slices, ran 5x slower forked than not).
 * Now a unit-step lazy range goes to the range pipeline and an array view is read from its
 * offset, on the vector path and the scalar one. Getting the offset wrong reads the parent's
 * elements, so every test here compares the fused chain against an explicit loop over the
 * indices the slice is supposed to hold, on a source whose elements differ from their indices.
 */
class SliceWalkTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    /** [source] is bound to `xs`; [slice] must hold elements `lo until hi` of it, element i being `i*3 + 1`. */
    private fun agree(source: String, slice: String, chain: String, keep: String, lo: Int, hi: Int) {
        val out = MezzeTestHelper.run(
            """
            use std::collections::seq

            let by_loop = { i, hi, acc } ->
              if i >= hi then acc
              else by_loop { i = i + 1, hi = hi, acc = if $keep then acc + (i * 3 + 1) else acc }

            let main = {} -> do
              let xs = $source
              let ys = $slice
              let fused = $chain
              let looped = by_loop { i = $lo, hi = $hi, acc = 0 }
              fused * 1000000000 + looped
            main {}
            """.trimIndent()
        )
        val n = (out as Number).toLong()
        assertEquals(n % 1_000_000_000, n / 1_000_000_000, "fused walk over `$slice` disagrees with the loop for: $chain")
    }

    private val array = "seq::map { xs = seq::range { start = 0, end = 300 }, f = { x } -> x * 3 + 1 }"
    private val sumAll = "seq::fold { xs = ys, init = 0, f = { acc, x } -> acc + x }"

    @Test
    fun `sum over an array view dropped from the front`() =
        agree(array, "seq::drop { xs = xs, n = 37 }", sumAll, "True", 37, 300)

    @Test
    fun `sum over an array view taken then dropped`() =
        agree(array, "seq::drop { xs = seq::take { xs = xs, n = 250 }, n = 101 }", sumAll, "True", 101, 250)

    @Test
    fun `count with a filter over an array view`() =
        agree(array, "seq::drop { xs = xs, n = 13 }",
            "seq::fold { xs = seq::filter { xs = ys, p = { x } -> x % 2 == 0 }, init = 0, f = { acc, x } -> acc + x }",
            "(i * 3 + 1) % 2 == 0", 13, 300)

    @Test
    fun `any over an array view sees only the view`() {
        // Element 5 of the parent (16) is NOT in the view: a walk from offset 0 would find it.
        val out = MezzeTestHelper.run(
            """
            use std::collections::seq
            let main = {} -> do
              let xs = $array
              let ys = seq::drop { xs = xs, n = 100 }
              let a = if seq::any { xs = ys, p = { x } -> x == 16 } then 1 else 0
              let b = if seq::any { xs = ys, p = { x } -> x == 301 } then 10 else 0
              a + b
            main {}
            """.trimIndent()
        )
        assertEquals(10L, out)
    }

    @Test
    fun `sum over a slice of a lazy range`() {
        val out = MezzeTestHelper.run(
            """
            use std::collections::seq
            let main = {} -> do
              let ys = seq::drop { xs = seq::range { start = 0, end = 300 }, n = 37 }
              seq::fold { xs = seq::take { xs = ys, n = 200 }, init = 0, f = { acc, x } -> acc + x }
            main {}
            """.trimIndent()
        )
        assertEquals((37L until 237L).sum(), out)
    }
}
