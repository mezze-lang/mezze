package com.mezze.interpreter.bytecode

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * A `take` inside a fused chain passes the first n elements that REACH it, whatever stages
 * come after it.
 *
 * Until 2026-12-19 the general fused loop (BytecodeCompiler, `ClassifiedStage.TakeStep`)
 * incremented the take's counter at the END of the loop body, so it counted only elements
 * that also survived every later stage. `drop(take(xs, 250), 101)` compiles to "take 250,
 * then drop 101" and summed elements 101..300; a filter after a take counted only its
 * matches. Found by SliceWalkTest. Each expectation here is computed in Kotlin.
 */
class FusedTakeDropOrderTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private val elems = (0L until 300L).map { it * 3 + 1 }

    private fun sumOf(chain: String): Any = MezzeTestHelper.run(
        """
        use std::collections::seq
        let main = {} -> do
          let xs = seq::map { xs = seq::range { start = 0, end = 300 }, f = { x } -> x * 3 + 1 }
          seq::fold { xs = $chain, init = 0, f = { acc, x } -> acc + x }
        main {}
        """.trimIndent()
    )

    @Test
    fun `take then drop`() =
        assertEquals(elems.take(250).drop(101).sum(), sumOf("seq::drop { xs = seq::take { xs = xs, n = 250 }, n = 101 }"))

    @Test
    fun `drop then take`() =
        assertEquals(elems.drop(50).take(100).sum(), sumOf("seq::take { xs = seq::drop { xs = xs, n = 50 }, n = 100 }"))

    @Test
    fun `take then filter`() =
        assertEquals(elems.take(100).filter { it % 2 == 0L }.sum(),
            sumOf("seq::filter { xs = seq::take { xs = xs, n = 100 }, p = { x } -> x % 2 == 0 }"))

    @Test
    fun `filter then take`() =
        assertEquals(elems.filter { it % 2 == 0L }.take(40).sum(),
            sumOf("seq::take { xs = seq::filter { xs = xs, p = { x } -> x % 2 == 0 }, n = 40 }"))

    @Test
    fun `take, drop, take`() =
        assertEquals(elems.take(260).drop(30).take(120).sum(),
            sumOf("seq::take { xs = seq::drop { xs = seq::take { xs = xs, n = 260 }, n = 30 }, n = 120 }"))

    @Test
    fun `take then map then filter`() =
        assertEquals(elems.take(150).map { it * 2 }.filter { it % 3 == 0L }.sum(),
            sumOf("seq::filter { xs = seq::map { xs = seq::take { xs = xs, n = 150 }, f = { x } -> x * 2 }, p = { x } -> x % 3 == 0 }"))
}
