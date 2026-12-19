package com.mezze.interpreter.bytecode

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * `seq::reduce` on the vector path adds every element exactly once.
 *
 * Until 2026-12-19 `FlpSimdKernels` seeded the accumulator from the first passing lane and
 * then added "the rest" with `indexInRange(firstLane + 1, VL)` — which is the lanes `i` with
 * `firstLane + 1 + i < VL`, NOT the lanes after `firstLane`. The seed was counted twice and
 * the last lane of that vector dropped: `seq::reduce` over `0..100` answered 4 943, losing
 * exactly the 7. Found by `bench/cases/parallelops` kernel 14, whose checksum disagreed with
 * its parallel twin's.
 *
 * Each test compares the fused reduce against an explicit recursive loop in one program.
 * The seed lane is moved through every position by the filter's threshold, so a mask that is
 * wrong for any `firstLane` shows up. Ranges are 100+ elements to clear the vector threshold.
 */
class ReduceSimdLaneTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun agree(chain: String, keep: String, lo: Int, hi: Int) {
        val out = MezzeTestHelper.run(
            """
            use std::collections::seq
            use std::option

            let by_loop = { i, hi, acc } ->
              if i >= hi then acc
              else by_loop { i = i + 1, hi = hi, acc = if $keep then acc + i else acc }

            let main = {} -> do
              let xs = seq::range { start = $lo, end = $hi }
              let fused = option::get_or { opt = $chain, def = 0 }
              let looped = by_loop { i = $lo, hi = $hi, acc = 0 }
              fused * 1000000000 + looped
            main {}
            """.trimIndent()
        )
        val n = (out as Number).toLong()
        assertEquals(n % 1_000_000_000, n / 1_000_000_000, "fused reduce disagrees with the loop for: $chain")
    }

    @Test
    fun `reduce over a range adds every element once`() =
        agree("seq::reduce { xs = xs, f = { acc, x } -> acc + x }", "True", 0, 100)

    @Test
    fun `reduce over a range not starting at zero`() =
        agree("seq::reduce { xs = xs, f = { acc, x } -> acc + x }", "True", 13, 140)

    @Test
    fun `reduce over a materialised sequence`() =
        agree("seq::reduce { xs = seq::map { xs = xs, f = { x } -> x }, f = { acc, x } -> acc + x }", "True", 5, 130)

    @Test
    fun `the seed lane at every position, after a filter`() {
        for (t in 0..8) agree(
            "seq::reduce { xs = seq::filter { xs = xs, p = { x } -> x >= $t }, f = { acc, x } -> acc + x }",
            "i >= $t", 0, 120)
    }

    @Test
    fun `the vector path is available in the test JVM`() {
        assumeTrue(FlpSimd.AVAILABLE, "jdk.incubator.vector is not available here: the tests above ran the scalar path only")
    }
}
