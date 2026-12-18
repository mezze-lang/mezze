package com.mezze.interpreter.bytecode

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * A fused chain with a remainder in it computes what a hand-written loop computes —
 * including over NEGATIVE elements and with a divisor that is not a power of two.
 *
 * Two things were wrong on the vector path (`FlpSimdKernels`) until 2026-12-18:
 *
 *  - `x % 2^k` was computed as `x & (2^k - 1)`, which is the remainder only for
 *    x >= 0. The language's `%` takes the sign of the dividend (-3 % 2 is -1), so
 *    `x % 2 == 1` matched negative odd elements that the scalar loop does not;
 *  - any other divisor went through a lane-wise integer divide, which has no vector
 *    instruction and ran as per-lane scalar code allocating an array per vector —
 *    `bench/cases/collfold` kernel 21 measured 10 276 ps/elem for `x % 3 == 0`.
 *    Such chains are now kept off the vector path (`FlpSimd.vectorisable`).
 *
 * Every test runs the chain AND an explicit recursive loop over the same range in one
 * program and compares them, so it does not depend on what `%` is defined to do — only
 * on the two agreeing. The ranges are long enough (80-120 elements) to clear the vector
 * threshold. Whether the vector path is actually present in the test JVM is a separate
 * question, answered by the last test.
 */
class SimdRemainderTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun agree(chain: String, perElement: String, lo: Int, hi: Int) {
        val out = MezzeTestHelper.run(
            """
            use std::collections::seq

            let by_loop = { i, hi, acc } ->
              if i >= hi then acc
              else by_loop { i = i + 1, hi = hi, acc = acc + ($perElement) }

            let main = {} -> do
              let xs = seq::range { start = $lo, end = $hi }
              let fused = $chain
              let looped = by_loop { i = $lo, hi = $hi, acc = 0 }
              fused * 1000000 + looped
            main {}
            """.trimIndent(),
        ) as Long
        // fused * 1e6 + looped: equal parts mean the two agree. Counts here are < 1000
        // and sums small, so the packing is exact; negative sums are avoided by the cases.
        assertEquals(out / 1000000, out % 1000000, "fused chain and explicit loop disagree (fused, looped packed) = $out")
    }

    @Test
    fun `count of x mod 2 == 1 over negative and positive elements`() =
        agree("seq::count { xs = xs, p = { x } -> x % 2 == 1 }", "if i % 2 == 1 then 1 else 0", -40, 40)

    @Test
    fun `count of x mod 2 == 0 over negative and positive elements`() =
        agree("seq::count { xs = xs, p = { x } -> x % 2 == 0 }", "if i % 2 == 0 then 1 else 0", -40, 40)

    @Test
    fun `count of x mod 4 == 3 over negative and positive elements`() =
        agree("seq::count { xs = xs, p = { x } -> x % 4 == 3 }", "if i % 4 == 3 then 1 else 0", -60, 60)

    @Test
    fun `count of x mod 3 == 0, a divisor that is not a power of two`() =
        agree("seq::count { xs = xs, p = { x } -> x % 3 == 0 }", "if i % 3 == 0 then 1 else 0", -60, 60)

    @Test
    fun `filter by x mod 3 == 0 then sum, over non-negative elements`() =
        agree("seq::sum { xs = seq::filter { xs = xs, p = { x } -> x % 3 == 0 } }", "if i % 3 == 0 then i else 0", 0, 120)

    @Test
    fun `map by x mod 8 then sum, over non-negative elements`() =
        agree("seq::sum { xs = seq::map { xs = xs, f = { x } -> x % 8 } }", "i % 8", 0, 100)

    @Test
    fun `count of x mod 8 == 7 over negative elements only`() =
        // Entirely negative: every element is on the side the mask got wrong.
        agree("seq::count { xs = xs, p = { x } -> x % 8 == 7 }", "if i % 8 == 7 then 1 else 0", -100, 0)

    /** Says whether the tests above exercised the vector path at all in this JVM. */
    @Test
    fun `the vector path is available in the test JVM`() {
        assumeTrue(FlpSimd.AVAILABLE, "jdk.incubator.vector is not available here: the tests above ran the scalar path only")
    }
}
