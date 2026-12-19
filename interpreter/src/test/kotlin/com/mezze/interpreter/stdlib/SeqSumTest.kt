package com.mezze.interpreter.stdlib

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * `seq::sum` agrees with an explicit loop over the same elements — ranges of every shape, and
 * slices, which since 2026-12-19 are summed in place instead of copied first.
 *
 * NOT TESTED HERE, ON PURPOSE: a sum that overflows. `+` traps on Int overflow while
 * `seq::sum` wraps silently, and has since before this change — recorded as B-22 in
 * planned_features/known-bugs.md for a decision, not settled by a test.
 */
class SeqSumTest {
    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun agree(seqExpr: String) {
        val out = MezzeTestHelper.run("""
            use std::collections::seq
            let by_loop = { xs, i, n, acc } -> if i >= n then acc
              else by_loop { xs = xs, i = i + 1, n = n, acc = acc + (match seq::get { xs = xs, i = i } is
                Some { val } -> val
                None -> 0) }
            let main = {} -> do
              let xs = $seqExpr
              let s = seq::sum { xs = xs }
              let l = by_loop { xs = xs, i = 0, n = seq::size { xs = xs }, acc = 0 }
              if s == l then 1 else 0
            main {}
        """.trimIndent())
        assertEquals(1L, out, "seq::sum disagrees with the loop for $seqExpr")
    }

    @Test fun `a range from zero`() = agree("seq::range { start = 0, end = 1001 }")
    @Test fun `a range not from zero`() = agree("seq::range { start = 17, end = 5000 }")
    @Test fun `a negative range`() = agree("seq::range { start = 0 - 300, end = 200 }")
    @Test fun `a stepped range`() = agree("seq::range_step { start = 3, end = 2000, step = 7 }")
    @Test fun `an empty range`() = agree("seq::range { start = 5, end = 5 }")
    @Test fun `a slice of a range`() = agree("seq::drop { xs = seq::range { start = 0, end = 1000 }, n = 333 }")
    @Test fun `a slice of a materialised sequence`() = agree("seq::drop { xs = seq::map { xs = seq::range { start = 0, end = 1000 }, f = { x } -> x * 3 }, n = 101 }")
    @Test fun `a large range near the top of Int`() = agree("seq::range { start = 1000000000000000, end = 1000000000002000 }")
}
