package com.mezze.interpreter.bytecode

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A fold fuses whatever its callback's body is.
 *
 * The fusion pass used to accept a folder only if its body was one of the shapes the
 * emitter writes inline (or, since earlier the same day, had locals). Everything else
 * declined the chain. `bench/cases/collfold` kernel 29, 200 000 Ints,
 * `if x >= 3 && x <= 150000 then acc + 1 else acc`: 7 682 ps/elem, because `&&` is not
 * an inline AND. Now any two-parameter folder is accepted and the emitter calls it from
 * the fused loop when it cannot write it inline.
 *
 * Accepting more folders is where a wrong answer would come from, so each test pins the
 * value. `&&` and `||` short-circuit (since 2026-12-19; `ShortCircuitTest` holds the
 * language rule), and two tests here hold it inside a fused fold.
 */
class AnyFolderFusesTest {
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
        assertTrue("FusedLoop" in emitted, "the fold did not fuse; emitted: $emitted")

    @Test
    fun `a condition joined with and fuses`() {
        // 3 <= x <= 7 in 0..19: 5
        assertEquals(
            5L,
            run("let main = {} -> seq::fold { xs = seq::range { start = 0, end = 20 }, init = 0, f = { acc, x } -> if x >= 3 && x <= 7 then acc + 1 else acc }\nmain {}"),
        )
        assertFused()
    }

    @Test
    fun `a condition joined with or fuses`() {
        // x < 2 or x > 17 in 0..19: 0, 1, 18, 19 -> 4
        assertEquals(
            4L,
            run("let main = {} -> seq::fold { xs = seq::range { start = 0, end = 20 }, init = 0, f = { acc, x } -> if x < 2 || x > 17 then acc + 1 else acc }\nmain {}"),
        )
        assertFused()
    }

    @Test
    fun `and does not evaluate its right side inside a fused fold`() {
        // x = 0 would divide by zero. 100 / x > 20 for x in 1..4 -> 4
        assertEquals(
            4L,
            run("let main = {} -> seq::fold { xs = seq::range { start = 0, end = 10 }, init = 0, f = { acc, x } -> if x != 0 && 100 / x > 20 then acc + 1 else acc }\nmain {}"),
        )
        assertFused()
    }

    @Test
    fun `or does not evaluate its right side inside a fused fold`() {
        assertEquals(
            5L,
            run("let main = {} -> seq::fold { xs = seq::range { start = 0, end = 10 }, init = 0, f = { acc, x } -> if x == 0 || 100 / x > 20 then acc + 1 else acc }\nmain {}"),
        )
        assertFused()
    }

    @Test
    fun `and inside a fused fold agrees with the same condition in an explicit loop`() {
        // Both written in one program; the fold must count what the loop counts.
        assertEquals(
            0L,
            run(
                """
                let by_loop = { i, acc } -> if i >= 30 then acc else by_loop { i = i + 1, acc = if i % 3 == 0 && i > 10 then acc + 1 else acc }
                let main = {} -> seq::fold { xs = seq::range { start = 0, end = 30 }, init = 0, f = { acc, x } -> if x % 3 == 0 && x > 10 then acc + 1 else acc } - by_loop { i = 0, acc = 0 }
                main {}
                """,
            ),
        )
    }

    /**
     * A CALLED folder does not fuse over stages. `xs.map { spawn }` then a fold that
     * awaits means "spawn all, then await each"; merged into one loop it would spawn
     * one, await it, spawn the next. `ForeignThreadParkTest` caught exactly that (three
     * 60 ms sleeps: 187 ms instead of ~60) when such folders were first let through.
     * The emit log cannot tell a merged loop from two, so only the value is pinned
     * here; the ordering itself is held by `ForeignThreadParkTest`.
     */
    @Test
    fun `a called folder over a map stage gives the right answer`() {
        assertEquals(
            12L,
            run(
                """
                let main = {} -> seq::fold { xs = seq::map { xs = seq::range { start = 0, end = 4 }, f = { x } -> x * 2 }, init = 0, f = { acc, x } -> if x >= 0 && x <= 100 then acc + x else acc }
                main {}
                """,
            ),
        )
    }

    @Test
    fun `a condition that reads a capture`() {
        assertEquals(
            3L,
            run(
                """
                let count_between = { lo, hi } -> seq::fold { xs = seq::range { start = 0, end = 20 }, init = 0, f = { acc, x } -> if x >= lo && x <= hi then acc + 1 else acc }
                count_between { lo = 4, hi = 6 }
                """,
            ),
        )
    }

    @Test
    fun `a record accumulator with no let`() {
        // 5 elements, total 10
        assertEquals(
            510L,
            run(
                """
                let main = {} -> do
                  let r = seq::fold { xs = seq::range { start = 0, end = 5 }, init = { n = 0, t = 0 }, f = { acc, x } -> { n = acc.n + 1, t = acc.t + x } }
                  r.n * 100 + r.t
                main {}
                """,
            ),
        )
    }

    @Test
    fun `after a filter stage, with and in the folder`() {
        // even x in 0..19 with 4 <= x && x <= 10: 4, 6, 8, 10 -> sum 28
        assertEquals(
            28L,
            run(
                """
                let main = {} -> iter::range { start = 0, end = 20 }
                  .filter { p = { x } -> x % 2 == 0 }
                  .fold { init = 0, f = { acc, x } -> if x >= 4 && x <= 10 then acc + x else acc }
                main {}
                """,
            ),
        )
    }
}
