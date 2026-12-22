package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * An iter pipeline whose source is `iter::from_seq` of a seq the compiler cannot see into (a parameter) is a
 * fused chain over that seq (2026-12-22): it used to classify Opaque, which every ITER sink rejects, so
 * `iter::to_seq(iter::filter(iter::from_seq xs))` ran three record-ABI natives (`bench/cases/filtercap` k6
 * 11 462 -> 800 ps/elem). Only with a stage: a bare `from_seq` stays on the native. These pin the answers.
 */
class IterFromSeqParamFusionTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun run(src: String): Any = MezzeTestHelper.run(src.trimIndent() + "\n")

    @Test fun `to_seq of a filter keeps order`() =
        assertEquals("[1, 4, 2, 3]", run("""
            use std::collections::iter
            let f = { xs, pivot } -> (iter::to_seq { it = iter::filter { it = iter::from_seq { xs = xs }, p = { x } -> x < pivot } }).to_dbg {}
            f { xs = [7, 1, 9, 4, 2, 5, 3], pivot = 5 }
        """))

    @Test fun `fold of a map`() =
        assertEquals(42L, run("""
            use std::collections::iter
            let f = { xs } -> iter::fold { it = iter::map { it = iter::from_seq { xs = xs }, f = { x } -> x * 2 }, init = 0, f = { acc, x } -> acc + x }
            f { xs = [1, 2, 3, 4, 5, 6] }
        """))

    @Test fun `count of a filter over an empty seq`() =
        assertEquals(0L, run("""
            use std::collections::iter
            let f = { xs: [Int] } -> iter::count { it = iter::filter { it = iter::from_seq { xs = xs }, p = { x } -> x > 0 } }
            f { xs = [] }
        """))

    @Test fun `take then drop`() =
        assertEquals("[3, 4, 5]", run("""
            use std::collections::iter
            let f = { xs } -> (iter::to_seq { it = iter::drop { it = iter::take { it = iter::from_seq { xs = xs }, n = 5 }, n = 2 } }).to_dbg {}
            f { xs = [1, 2, 3, 4, 5, 6, 7] }
        """))

    @Test fun `a bare count of from_seq`() =
        assertEquals(4L, run("""
            use std::collections::iter
            let f = { xs } -> iter::count { it = iter::from_seq { xs = xs } }
            f { xs = ["a", "b", "c", "d"] }
        """))
}
