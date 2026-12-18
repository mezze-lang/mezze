package com.mezze.interpreter.bytecode

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * VALUES for map / filter stages and predicate sinks whose lambda binds a `let`.
 *
 * Such a lambda used to be refused by the emitter's classifiers before any shape was
 * tried, and the chain ran natively: `bench/cases/collfold`, 200 000 Ints —
 * `seq::any` 233 ps/elem plain against 5 131 with a `let`; map then sum 161 against
 * 12 082. They now take the classifiers' existing "call the lambda from the fused loop"
 * shape. The speed is in the ledger; what these hold is that calling the lambda from
 * the loop computes the same thing — the right element, a fresh local each time, the
 * right short-circuit.
 */
class StageLambdaWithLocalsFusionTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun run(body: String): Any =
        MezzeTestHelper.run("use std::collections::seq\nuse std::collections::iter\n\n${body.trimIndent()}")

    @Test
    fun `map with a let, then sum`() {
        // (x + 1) * 2 over 0..4 = 2 + 4 + 6 + 8 + 10 = 30
        assertEquals(
            30L,
            run(
                """
                let main = {} -> seq::sum { xs = seq::map { xs = seq::range { start = 0, end = 5 }, f = { x } -> do
                  let y = x + 1
                  y * 2 } }
                main {}
                """,
            ),
        )
    }

    @Test
    fun `filter with a let, then sum`() {
        // multiples of 3 in 0..9: 0 + 3 + 6 + 9 = 18
        assertEquals(
            18L,
            run(
                """
                let main = {} -> seq::sum { xs = seq::filter { xs = seq::range { start = 0, end = 10 }, p = { x } -> do
                  let y = x % 3
                  y == 0 } }
                main {}
                """,
            ),
        )
    }

    @Test
    fun `any with a let finds a match and reports none`() {
        assertEquals(
            true,
            run(
                """
                let main = {} -> seq::any { xs = seq::range { start = 0, end = 10 }, p = { x } -> do
                  let y = x * 2
                  y == 14 }
                main {}
                """,
            ),
        )
        assertEquals(
            false,
            run(
                """
                let main = {} -> seq::any { xs = seq::range { start = 0, end = 10 }, p = { x } -> do
                  let y = x * 2
                  y < 0 }
                main {}
                """,
            ),
        )
    }

    @Test
    fun `count with a let`() {
        // x where x * x > 20 in 0..9: 5, 6, 7, 8, 9 -> 5
        assertEquals(
            5L,
            run(
                """
                let main = {} -> seq::count { xs = seq::range { start = 0, end = 10 }, p = { x } -> do
                  let sq = x * x
                  sq > 20 }
                main {}
                """,
            ),
        )
    }

    @Test
    fun `a pipeline of map and filter, both with lets, into a fold`() {
        // 0..9 -> +1 -> keep even (2,4,6,8,10) -> sum = 30
        assertEquals(
            30L,
            run(
                """
                let main = {} -> iter::range { start = 0, end = 10 }
                  .map { f = { x } -> do
                    let y = x + 1
                    y }
                  .filter { p = { x } -> do
                    let r = x % 2
                    r == 0 }
                  .fold { init = 0, f = { acc, x } -> acc + x }
                main {}
                """,
            ),
        )
    }

    @Test
    fun `the local is fresh for every element`() {
        // y is x for even x and 0 for odd: a stale y would add the previous even.
        assertEquals(
            20L,
            run(
                """
                let main = {} -> seq::sum { xs = seq::map { xs = seq::range { start = 0, end = 10 }, f = { x } -> do
                  let y = if x % 2 == 0 then x else 0
                  y } }
                main {}
                """,
            ),
        )
    }
}
