package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * A block-local lambda whose every use is a direct call is not BUILT (2026-12-21): the call is devirtualized to
 * the lambda's function with its captures passed in front, so the closure was a MezzeFunction per iteration that
 * nothing read (`bench/cases/mechsurface` k2 4 933 -> 638 ps). The skip is conservative (LambdaUses); these pin
 * the answers on both sides of it — the shapes that skip, and the ones that must keep the closure.
 */
class LocalLambdaNotBuiltTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun run(src: String): Any = MezzeTestHelper.run(src.trimIndent() + "\n")

    @Test fun `a local lambda called directly sees its captures`() =
        assertEquals(5050L, run("""
            let go = { i, acc } -> if i <= 0 then acc else do
              let add_i = { x } -> x + i
              go { i = i - 1, acc = add_i { x = acc } }
            go { i = 100, acc = 0 }
        """))

    @Test fun `a local lambda called twice`() =
        assertEquals(16L, run("""
            let f = { k } -> do
              let twice = { x } -> x * 2 + k
              twice { x = 3 } + twice { x = 2 }
            f { k = 3 }
        """))

    @Test fun `a recursive local lambda still recurses`() =
        assertEquals(120L, run("""
            let f = {} -> do
              let fact = { n } -> if n <= 1 then 1 else n * fact { n = n - 1 }
              fact { n = 5 }
            f {}
        """))

    @Test fun `a local lambda called directly AND passed as a value still works`() =
        assertEquals(26L, run("""
            use std::collections::seq
            let f = {} -> do
              let inc = { x } -> x + 1
              inc { x = 10 } + seq::fold { xs = [1, 2, 3], init = 0, f = { acc, x } -> acc + inc { x = x } } + 6
            f {}
        """))

    @Test fun `a local lambda stored in a record is still built`() =
        assertEquals(9L, run("""
            let f = { k } -> do
              let g = { x } -> x + k
              let r = { h = g }
              r.h { x = 4 }
            f { k = 5 }
        """))

    @Test fun `a local lambda never used is fine`() =
        assertEquals(3L, run("""
            let f = { k } -> do
              let unused = { x } -> x + k
              k
            f { k = 3 }
        """))

    @Test fun `a local lambda captured by another local lambda is still built`() =
        assertEquals(12L, run("""
            let f = { k } -> do
              let a = { x } -> x + k
              let b = { y } -> a { x = y } * 2
              b { y = 1 }
            f { k = 5 }
        """))
}
