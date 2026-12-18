package com.mezze.interpreter.bytecode

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A fold whose callback binds a `let` fuses: the loop stays compiled and the folder is
 * called from it.
 *
 * Such a folder is not a formula, so the fusion pass refused it and the fold ran
 * natively — a non-inlined call and two boxings per element. MEASURED 2026-12-18,
 * `bench/cases/collfold` kernel 14: 8 727 ps/elem refused, 971 accepted.
 *
 * The answers matter more than usual here, because accepting MORE folders is where a
 * wrong one would come from: a capture read from the wrong frame, a local that leaks
 * between iterations, an effect performed a different number of times. Each test pins
 * the value; the pure ones also pin that the loop fused.
 */
class FolderWithLocalsFusionTest {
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
    fun `a let in the folder`() {
        // acc + (2x) - x = acc + x over 0..9 = 45
        assertEquals(
            45L,
            run(
                """
                let main = {} -> seq::fold { xs = seq::range { start = 0, end = 10 }, init = 0, f = { acc, x } -> do
                  let y = x * 2
                  acc + y - x }
                main {}
                """,
            ),
        )
        assertFused()
    }

    @Test
    fun `two lets, the second using the first`() {
        // y = x + 1, z = y * y; sum of (x+1)^2 for x in 0..4 = 1+4+9+16+25 = 55
        assertEquals(
            55L,
            run(
                """
                let main = {} -> seq::fold { xs = seq::range { start = 0, end = 5 }, init = 0, f = { acc, x } -> do
                  let y = x + 1
                  let z = y * y
                  acc + z }
                main {}
                """,
            ),
        )
        assertFused()
    }

    @Test
    fun `a local does not leak from one iteration to the next`() {
        // y is x when x is even, else 0 — if y kept its previous value the odd steps
        // would add the previous even number: 0+2+4+6+8 = 20, not 40.
        assertEquals(
            20L,
            run(
                """
                let main = {} -> seq::fold { xs = seq::range { start = 0, end = 10 }, init = 0, f = { acc, x } -> do
                  let y = if x % 2 == 0 then x else 0
                  acc + y }
                main {}
                """,
            ),
        )
    }

    @Test
    fun `a folder with a let and a capture reads the capture`() {
        // scale is captured: sum of x * 3 for x in 0..4 = 30
        assertEquals(
            30L,
            run(
                """
                let main = { scale } -> seq::fold { xs = seq::range { start = 0, end = 5 }, init = 0, f = { acc, x } -> do
                  let y = x * scale
                  acc + y }
                main { scale = 3 }
                """,
            ),
        )
    }

    @Test
    fun `after a stage`() {
        // 0..4 doubled = 0,2,4,6,8; each contributes v + 1 -> 20 + 5 = 25
        assertEquals(
            25L,
            run(
                """
                let main = {} -> iter::range { start = 0, end = 5 }
                  .map { f = { x } -> x * 2 }
                  .fold { init = 0, f = { acc, x } -> do
                    let y = x + 1
                    acc + y }
                main {}
                """,
            ),
        )
    }

    @Test
    fun `a record accumulator built through a let`() {
        // count and total together: 5 elements, total 10
        assertEquals(
            510L,
            run(
                """
                let main = {} -> do
                  let r = seq::fold { xs = seq::range { start = 0, end = 5 }, init = { n = 0, t = 0 }, f = { acc, x } -> do
                    let n2 = acc.n + 1
                    { n = n2, t = acc.t + x } }
                  r.n * 100 + r.t
                main {}
                """,
            ),
        )
    }

    @Test
    fun `an effectful folder gets each element's answer from its handler, in order`() {
        // The folder asks a handler about every element and the accumulator is
        // order-sensitive: acc * 2 + by(x) over 1..4 with by(n) = n * 10 is
        // 10, 40, 110, 260. A skipped perform, a wrong element or a wrong order
        // changes the number.
        assertEquals(
            260L,
            run(
                """
                effect Scale where {
                  by: { n: Int } -> Int <Scale>
                }
                impl Scale for Tens {} where {
                  by = { n } -> n * 10
                }
                let main = {} -> perform Tens {} in
                  seq::fold { xs = seq::range { start = 1, end = 5 }, init = 0, f = { acc, x } -> do
                    let u = Scale.by { n = x }
                    acc * 2 + u }
                main {}
                """,
            ),
        )
    }
}
