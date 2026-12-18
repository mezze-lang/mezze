package com.mezze.interpreter.bytecode

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A fold over a bare set, sorted set or deque runs as a compiled loop over a copy of
 * its elements instead of through the native fold's per-element indirect call:
 * `bench/cases/collfold`, 200 000 Ints — set 12 680 -> 4 087 ps/elem, sorted set
 * 10 462 -> 4 953, deque 11 263 -> 3 130.
 *
 * What could go wrong is ORDER and ELEMENT TYPE: the loop walks a copy, so the copy
 * must list the elements in the collection's own order, and it must work when they are
 * not Ints. The order tests use `acc * 31 + x`, which gives a different number for any
 * other order.
 */
class BareCollectionFoldTest {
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
        MezzeTestHelper.run(
            "use std::collections::seq\nuse std::collections::set\nuse std::collections::sorted_set\nuse std::collections::deque\n\n${body.trimIndent()}",
        )

    private fun assertFused() =
        assertTrue(emitted.any { it.startsWith("Fused") }, "the fold did not fuse; emitted: $emitted")

    @Test
    fun `a set fold with a non-zero init`() {
        // 1 + (0 + 1 + ... + 9) = 46
        assertEquals(
            46L,
            run(
                """
                let main = {} -> do
                  let s = set::from_seq { xs = seq::range { start = 0, end = 10 } }
                  set::fold { s = s, init = 1, f = { acc, x } -> acc + x }
                main {}
                """,
            ),
        )
        assertFused()
    }

    @Test
    fun `a set max`() {
        assertEquals(
            41L,
            run(
                """
                let main = {} -> do
                  let s = set::from_seq { xs = [7, 41, 3, 41, 12] }
                  set::fold { s = s, init = 0, f = { acc, x } -> if x > acc then x else acc }
                main {}
                """,
            ),
        )
    }

    @Test
    fun `a sorted set folds in sorted order`() {
        // built out of order; 31-polynomial over 1, 2, 5, 9 = ((1*31 + 2)*31 + 5)*31 + 9
        assertEquals(
            ((1L * 31 + 2) * 31 + 5) * 31 + 9,
            run(
                """
                let main = {} -> do
                  let s = sorted_set::from_seq { xs = [9, 2, 5, 1] }
                  sorted_set::fold { s = s, init = 0, f = { acc, x } -> acc * 31 + x }
                main {}
                """,
            ),
        )
    }

    @Test
    fun `a deque folds front to back`() {
        // 4, 8, 15, 16 in insertion order
        assertEquals(
            ((4L * 31 + 8) * 31 + 15) * 31 + 16,
            run(
                """
                let main = {} -> do
                  let d = deque::from_seq { xs = [4, 8, 15, 16] }
                  deque::fold { d = d, init = 0, f = { acc, x } -> acc * 31 + x }
                main {}
                """,
            ),
        )
    }

    @Test
    fun `a set fold agrees with the fold over its own to_seq`() {
        // Whatever order a hash set has, the promoted fold must use the same one.
        assertEquals(
            0L,
            run(
                """
                let main = {} -> do
                  let s = set::from_seq { xs = seq::range { start = 0, end = 200 } }
                  let a = set::fold { s = s, init = 7, f = { acc, x } -> (acc * 31 + x) % 1000003 }
                  let xs = set::to_seq { s = s }
                  let b = seq::fold { xs = xs, init = 7, f = { acc, x } -> (acc * 31 + x) % 1000003 }
                  a - b
                main {}
                """,
            ),
        )
    }

    @Test
    fun `an empty set gives the init`() {
        assertEquals(
            5L,
            run(
                """
                let main = {} -> do
                  let s = set::from_seq { xs = seq::range { start = 0, end = 0 } }
                  set::fold { s = s, init = 5, f = { acc, x } -> acc + x }
                main {}
                """,
            ),
        )
    }

    @Test
    fun `a set of strings folds to a count`() {
        assertEquals(
            3L,
            run(
                """
                let main = {} -> do
                  let s = set::from_seq { xs = ["a", "b", "c", "a"] }
                  set::fold { s = s, init = 0, f = { acc, x } -> acc + 1 }
                main {}
                """,
            ),
        )
    }

    @Test
    fun `a record accumulator over a set`() {
        // 4 elements, total 0 + 1 + 2 + 3 = 6
        assertEquals(
            406L,
            run(
                """
                let main = {} -> do
                  let s = set::from_seq { xs = seq::range { start = 0, end = 4 } }
                  let r = set::fold { s = s, init = { n = 0, t = 0 }, f = { acc, x } -> { n = acc.n + 1, t = acc.t + x } }
                  r.n * 100 + r.t
                main {}
                """,
            ),
        )
    }

    @Test
    fun `count over a set, a sorted set and a deque`() {
        // evens in 0..19 = 10; >= 15 in 0..19 = 5; x * x > 10 in [1, 2, 3, 4, 5, 4] = 3
        assertEquals(
            100503L,
            run(
                """
                let main = {} -> do
                  let s = set::from_seq { xs = seq::range { start = 0, end = 20 } }
                  let ss = sorted_set::from_seq { xs = seq::range { start = 0, end = 20 } }
                  let d = deque::from_seq { xs = [1, 2, 3, 4, 5, 4] }
                  let a = set::count { s = s, p = { val } -> val % 2 == 0 }
                  let b = sorted_set::count { s = ss, p = { val } -> val >= 15 }
                  let c = deque::count { d = d, p = { x } -> x * x > 10 }
                  a * 10000 + b * 100 + c
                main {}
                """,
            ),
        )
    }

    @Test
    fun `count over a set of strings and over an empty set`() {
        assertEquals(
            20L,
            run(
                """
                let main = {} -> do
                  let s = set::from_seq { xs = ["a", "bb", "cc", "a"] }
                  let e = set::from_seq { xs = seq::range { start = 0, end = 0 } }
                  let a = set::count { s = s, p = { val } -> val != "a" }
                  let b = set::count { s = e, p = { val } -> val >= 0 }
                  a * 10 + b
                main {}
                """,
            ),
        )
    }
}
