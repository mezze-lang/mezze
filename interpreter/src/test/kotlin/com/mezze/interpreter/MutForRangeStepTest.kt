package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * `mutation::for_range` with a NEGATIVE step ran zero iterations (found 2026-12-22 by calling every unmeasured
 * Mut helper): `for_range { start = 10, end = 0, step = 0 - 2, … }` summed 0, not 10+8+6+4+2 = 30, while the same
 * body copied into user code — and a hand-written `while` — gave 30. The stdlib's own `for_range` is compiled to a
 * counted loop (CompiledForRange) whose condition was `i < end` whatever the step's sign.
 */
class MutForRangeStepTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun run(src: String): Any = MezzeTestHelper.run(src.trimIndent() + "\n")

    private fun sum(start: Int, end: Int, step: String) = run("""
        use std::effects::mutation::{ LocalMut, int_to_mut, read_int, incr, for_range }
        let f = {} -> perform LocalMut in do
          let acc = int_to_mut { n = 0 }
          for_range { start = $start, end = $end, step = $step, body = { i } -> incr { n = acc, delta = i } }
          read_int { n = acc }
        f {}
    """)

    @Test fun `a positive step sums up`() = assertEquals(20L, sum(0, 10, "2"))

    @Test fun `a negative step sums down`() = assertEquals(30L, sum(10, 0, "0 - 2"))

    @Test fun `a step of minus one sums down`() = assertEquals(6L, sum(3, 0, "0 - 1"))

    private fun count(start: Int, end: Int, step: String) = run("""
        use std::effects::mutation::{ LocalMut, int_to_mut, read_int, incr, for_range }
        let f = {} -> perform LocalMut in do
          let n = int_to_mut { n = 0 }
          for_range { start = $start, end = $end, step = $step, body = { i } -> incr { n = n, delta = 1 } }
          read_int { n = n }
        f {}
    """)

    // Below its end with a negative step: no iteration (it used to count down forever).
    @Test fun `a negative step starting below the end runs no iteration`() = assertEquals(0L, count(0, 10, "0 - 2"))

    // A zero step from below the end: the stdlib's condition takes the `i > end` branch, so no iteration.
    @Test fun `a zero step starting below the end runs no iteration`() = assertEquals(0L, count(0, 10, "0"))
}
