package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * ChainLetInliner moves a single-use chain-valued `let` to its one read. For a STRICT `seq` stage whose
 * callback performs, that moved the callback's effects past effects the use expression runs first: the
 * counter below read 0 before the map had run (3, not 303). Fixed 2026-12-22 — a strict stage with a callback
 * that may suspend stays where it was written; lazy `iter` stages and pure callbacks still move (and fuse).
 */
class ChainLetInlinerEffectOrderTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun run(src: String): Any = MezzeTestHelper.run(src.trimIndent() + "\n")

    @Test fun `an effectful seq map bound once runs before a later read of its counter`() =
        assertEquals(303L, run("""
            use std::collections::seq
            use std::effects::mutation::{ LocalMut, int_to_mut, read_int, incr }
            let f = {} -> perform LocalMut in do
              let c = int_to_mut { n = 0 }
              let ys = seq::map { xs = [1, 2, 3], f = { x } -> do
                incr { n = c, delta = 1 }
                x }
              read_int { n = c } * 100 + seq::size { xs = ys }
            f {}
        """))

    @Test fun `an effectful seq filter bound once runs before a later read of its counter`() =
        assertEquals(704L, run("""
            use std::collections::seq
            use std::effects::mutation::{ LocalMut, int_to_mut, read_int, incr }
            let f = {} -> perform LocalMut in do
              let c = int_to_mut { n = 0 }
              let ys = seq::filter { xs = [1, 2, 3, 4, 5, 6, 7], p = { x } -> do
                incr { n = c, delta = 1 }
                x > 3 }
              read_int { n = c } * 100 + seq::size { xs = ys }
            f {}
        """))

    @Test fun `a pure named seq stage still gives the pipeline's answer`() =
        assertEquals(30L, run("""
            use std::collections::seq
            let f = { n } -> do
              let tripled = seq::map { xs = seq::range { start = 0, end = n }, f = { x } -> x * 3 }
              let big = seq::filter { xs = tripled, p = { x } -> x > 2 }
              seq::fold { xs = big, init = 0, f = { acc, x } -> acc + x }
            f { n = 5 }
        """))
}
