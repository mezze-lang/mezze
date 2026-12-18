package com.mezze.interpreter.bytecode

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A fold callback may name its parameters in either order: `{ acc, x }` or `{ x, acc }`.
 *
 * The fused loop read them BY POSITION — first the accumulator, then the element — so
 * `{ x, acc } -> acc * 10 + x` computed `x * 10 + acc`. FOUND 2026-12-18 while adding a
 * three-parameter map folder: over 1..4 from 0 the answer is 1 234 and every fused form
 * returned 100 (seq, iter with a stage, list, set; the one-operation shape, the tree
 * with an `if`, and the called folder). The bug is as old as the fused fold. The
 * emitter now finds the accumulator by its name, in every classifier and at the call.
 *
 * Every body here is non-commutative in its two arguments, so a swap changes the number.
 */
class FoldCallbackParamOrderTest {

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

    /** The first fix DECLINED such folds; the emitter now finds the accumulator by
     *  name, so they fuse again — and a value test alone cannot tell which ran. */
    private fun assertFused() =
        assertTrue(emitted.any { it.startsWith("Fused") }, "the fold did not fuse; emitted: $emitted")

    private fun run(body: String): Any =
        MezzeTestHelper.run(
            "use std::collections::seq\nuse std::collections::iter\nuse std::collections::list\nuse std::collections::set\nuse std::collections::map\n\n${body.trimIndent()}",
        )

    private val xs = "seq::range { start = 1, end = 5 }"

    @Test
    fun `a formula folder written element first`() {
        assertEquals(1234L, run("let main = {} -> seq::fold { xs = $xs, init = 0, f = { x, acc } -> acc * 10 + x }\nmain {}"))
        assertFused()
    }

    @Test
    fun `a one-operation folder written element first`() {
        assertEquals(90L, run("let main = {} -> seq::fold { xs = $xs, init = 100, f = { x, acc } -> acc - x }\nmain {}"))
        // x - acc: 1, 1, 2, 2
        assertEquals(2L, run("let main = {} -> seq::fold { xs = $xs, init = 0, f = { x, acc } -> x - acc }\nmain {}"))
    }

    @Test
    fun `a conditional folder written element first`() =
        assertEquals(1234L, run("let main = {} -> seq::fold { xs = $xs, init = 0, f = { x, acc } -> if x > 0 then acc * 10 + x else acc }\nmain {}"))

    @Test
    fun `a folder with a let written element first`() {
        assertEquals(
            1234L,
            run("let main = {} -> seq::fold { xs = $xs, init = 0, f = { x, acc } -> do\n  let t = acc * 10\n  t + x }\nmain {}"),
        )
        assertFused()
    }

    @Test
    fun `after a stage`() =
        assertEquals(
            2468L,
            run("let main = {} -> iter::range { start = 1, end = 5 }.map { f = { x } -> x * 2 }.fold { init = 0, f = { x, acc } -> acc * 10 + x }\nmain {}"),
        )

    @Test
    fun `over a list and over a set`() {
        assertEquals(1234L, run("let main = {} -> list::fold_left { xs = list::from_seq { xs = $xs }, init = 0, f = { x, acc } -> acc * 10 + x }\nmain {}"))
        // one element, so the set's order does not matter: 123 * 10 + 4
        assertEquals(
            1234L,
            run("let main = {} -> do\n  let s = set::from_seq { xs = [4] }\n  set::fold { s = s, init = 123, f = { x, acc } -> acc * 10 + x }\nmain {}"),
        )
    }

    @Test
    fun `the usual order still gives the same answers`() {
        assertEquals(1234L, run("let main = {} -> seq::fold { xs = $xs, init = 0, f = { acc, x } -> acc * 10 + x }\nmain {}"))
        assertEquals(90L, run("let main = {} -> seq::fold { xs = $xs, init = 100, f = { acc, x } -> acc - x }\nmain {}"))
    }

    @Test
    fun `a map folder in every order of its three parameters`() {
        // k = 1 -> 100, k = 2 -> 200; acc + k * 1000 + v = 3300 whichever entry comes first
        val m = "let m = map::insert { m = map::insert { m = map::empty {}, k = 1, v = 100 }, k = 2, v = 200 }"
        for (params in listOf("acc, k, v", "acc, v, k", "k, acc, v", "k, v, acc", "v, acc, k", "v, k, acc")) {
            assertEquals(
                3300L,
                run("let main = {} -> do\n  $m\n  map::fold { m = m, init = 0, f = { $params } -> acc + k * 1000 + v }\nmain {}"),
                "map::fold with { $params }",
            )
            assertFused()
            emitted.clear()
        }
    }

    @Test
    fun `reduce and scan written element first`() {
        // reduce over 1..4: ((1*10+2)*10+3)*10+4
        assertEquals(
            1234L,
            run("use std::option\nlet main = {} -> option::get_or { opt = seq::reduce { xs = $xs, f = { x, acc } -> acc * 10 + x }, def = 0 - 1 }\nmain {}"),
        )
    }
}
