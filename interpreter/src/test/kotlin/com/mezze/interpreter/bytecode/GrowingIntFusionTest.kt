package com.mezze.interpreter.bytecode

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * THE GROWING Int through the FUSED paths (step 4, 2026-12-21). A chain the compiler fuses runs as one long
 * loop — scalar (FusedLongPipeline / FusedLongRangePipeline), vectorised past FlpSimd.SIMD_THRESHOLD
 * (FlpSimdKernels), or a tail-recursive loop (FusedLongTailLoop). Each WRAPPED on overflow before: a silent
 * wrong answer where the same arithmetic written as `+` grew. Now each detects the overflow and redoes the
 * work exactly (FlpBig). Every case asserts the exact decimal value, computed outside Mezze.
 */
class GrowingIntFusionTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun run(body: String): Any = MezzeTestHelper.run(
        "use std::collections::seq\nuse std::int\n\nlet main = {} -> do\n" +
            body.trimIndent().prependIndent("  ") + "\nmain {}\n",
    )

    @Test
    fun `a map stage that leaves 64 bits, then sum - small, the scalar loop`() =
        assertEquals(
            "499500000000000000000000",
            run("""
                let xs = seq::range { start = 0, end = 1000 }
                int::to_str { n = seq::sum { xs = seq::map { xs = xs, f = { x } -> x * 1000000000000000000 } } }
            """),
        )

    @Test
    fun `a sum that leaves 64 bits while every element fits - large, the vector loop`() =
        assertEquals(
            "49999500000000000000000",
            run("""
                let xs = seq::range { start = 0, end = 100000 }
                int::to_str { n = seq::sum { xs = seq::map { xs = xs, f = { x } -> x * 10000000000000 } } }
            """),
        )

    @Test
    fun `filter then map then sum past 64 bits`() =
        assertEquals(
            "16666833330000000000000",
            run("""
                let xs = seq::range { start = 0, end = 100000 }
                let ys = seq::filter { xs = xs, p = { x } -> x % 3 == 0 }
                int::to_str { n = seq::sum { xs = seq::map { xs = ys, f = { x } -> x * 10000000000000 } } }
            """),
        )

    /** A wrapped lane would turn x * 10^16 negative for x >= 923 and MISS the match. */
    @Test
    fun `any over a map stage that leaves 64 bits`() =
        assertEquals(
            true,
            run("""
                let xs = seq::range { start = 0, end = 100000 }
                seq::any { xs = seq::map { xs = xs, f = { x } -> x * 10000000000000000 }, p = { x } -> x > 9000000000000000000 }
            """),
        )

    @Test
    fun `fold over a range past 64 bits`() =
        assertEquals(
            "49999500000000000000000",
            run("""
                let xs = seq::range { start = 0, end = 100000 }
                int::to_str { n = seq::fold { xs = xs, init = 0, f = { acc, x } -> acc + x * 10000000000000 } }
            """),
        )

    /** B-22, superseded: `seq::sum` wrapped while `+` trapped. Now both grow. */
    @Test
    fun `seq sum of elements whose total leaves 64 bits`() =
        assertEquals(
            "9223372036854775808",
            run("""
                let xs = [9223372036854775807, 1]
                int::to_str { n = seq::sum { xs = xs } }
            """),
        )
}
