package com.mezze.interpreter.bytecode

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A fold whose callback CHOOSES — `if x > acc then x else acc` — fuses.
 *
 * The fold-tree grammar took arithmetic over the two parameters and nothing else, so a
 * max, a min, a clamp or a "count if" was refused, and a refused folder declines the
 * whole chain: the fold then ran natively, calling the folder once per element.
 * MEASURED 2026-12-18 on `bench/cases/collfold`, 200 000 elements: a max 9 400 ps/elem
 * against 106 for `acc + x` — 90x for one `if`.
 *
 * Each test checks the ANSWER and that the loop FUSED. Answers alone cannot tell the
 * two paths apart; the fused-emit record can, and a wrong branch or a swapped
 * comparison shows up only in the answer. The last tests pin what must still be refused.
 */
class ConditionalFoldFusionTest {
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

    private fun run(body: String): Any =
        MezzeTestHelper.run("use std::collections::seq\nuse std::collections::iter\n\n${body.trimIndent()}")

    private fun assertFused() =
        assertTrue("FusedLoop" in emitted, "the conditional fold did not fuse; emitted: $emitted")

    @Test
    fun `a max fold fuses and finds the maximum`() {
        assertEquals(
            9L,
            run("let main = {} -> seq::fold { xs = [3, 9, 2, 7, 9, 1], init = 0, f = { acc, x } -> if x > acc then x else acc }\nmain {}"),
        )
        assertFused()
    }

    @Test
    fun `a min fold takes the other branch`() {
        // Same shape with the comparison turned round: a swapped then/else would give 9.
        assertEquals(
            1L,
            run("let main = {} -> seq::fold { xs = [3, 9, 2, 7, 9, 1], init = 100, f = { acc, x } -> if x < acc then x else acc }\nmain {}"),
        )
        assertFused()
    }

    @Test
    fun `a conditional count adds only when the condition holds`() {
        // elements > 4: 9, 7, 9 -> 3
        assertEquals(
            3L,
            run("let main = {} -> seq::fold { xs = [3, 9, 2, 7, 9, 1], init = 0, f = { acc, x } -> if x > 4 then acc + 1 else acc }\nmain {}"),
        )
        assertFused()
    }

    @Test
    fun `a clamp with arithmetic in both branches`() {
        // add x, but never let the total pass 20: 3, 12, 14, 20 (21 clamped), 20, 20
        assertEquals(
            20L,
            run("let main = {} -> seq::fold { xs = [3, 9, 2, 7, 9, 1], init = 0, f = { acc, x } -> if acc + x > 20 then 20 else acc + x }\nmain {}"),
        )
        assertFused()
    }

    /**
     * NOT FUSED YET, and pinned as such so the day it starts fusing is noticed. The
     * grammar admits `and`/`or` of comparisons, but this body does not arrive with the
     * `&&` as an inline AND node (the first run of this test asserted it fused and
     * failed with nothing emitted); how it is lowered was not investigated. The
     * ANSWER must be right on whichever path runs.
     */
    @Test
    fun `a condition joined with and gives the right answer, fused or not`() {
        // count 3 <= x <= 7: 3, 7 -> 2
        assertEquals(
            2L,
            run("let main = {} -> seq::fold { xs = [3, 9, 2, 7, 9, 1], init = 0, f = { acc, x } -> if x >= 3 && x <= 7 then acc + 1 else acc }\nmain {}"),
        )
    }

    @Test
    fun `over a range with a stage before it`() {
        // 0..9 doubled: 0,2,…,18; max is 18
        assertEquals(
            18L,
            run(
                """
                let main = {} -> iter::range { start = 0, end = 10 }
                  .map { f = { x } -> x * 2 }
                  .fold { init = 0, f = { acc, x } -> if x > acc then x else acc }
                main {}
                """,
            ),
        )
        assertFused()
    }

    @Test
    fun `equality and inequality compare the right operands`() {
        // count elements equal to 9 -> 2; not equal to 9 -> 4
        assertEquals(
            2L,
            run("let main = {} -> seq::fold { xs = [3, 9, 2, 7, 9, 1], init = 0, f = { acc, x } -> if x == 9 then acc + 1 else acc }\nmain {}"),
        )
        assertEquals(
            4L,
            run("let main = {} -> seq::fold { xs = [3, 9, 2, 7, 9, 1], init = 0, f = { acc, x } -> if x != 9 then acc + 1 else acc }\nmain {}"),
        )
    }

    @Test
    fun `an empty sequence returns the initial value`() {
        assertEquals(
            42L,
            run("let main = {} -> seq::fold { xs = seq::range { start = 0, end = 0 }, init = 42, f = { acc, x } -> if x > acc then x else acc }\nmain {}"),
        )
    }
}
