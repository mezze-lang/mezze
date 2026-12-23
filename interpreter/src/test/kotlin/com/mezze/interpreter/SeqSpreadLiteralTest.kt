package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * A seq literal with spreads (`MakeSeqWithSpread`) is sized in one pass and built straight into its final array,
 * unboxed when every part is an Int (2026-12-22). These pin the shapes on both routes.
 */
class SeqSpreadLiteralTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun run(src: String): Any = MezzeTestHelper.run(src.trimIndent() + "\n")

    @Test fun `ints after a spread`() =
        assertEquals("[1, 2, 3, 9, 0]", run("""
            let f = { base, x } -> [...base, x, 0]
            (f { base = [1, 2, 3], x = 9 }).to_dbg {}
        """))

    @Test fun `two spreads and an empty one`() =
        assertEquals("[1, 2, 3, 4]", run("""
            let f = { a, b, e: [Int] } -> [...a, ...e, ...b]
            (f { a = [1, 2], b = [3, 4], e = [] }).to_dbg {}
        """))

    @Test fun `a spread of a range`() =
        assertEquals("[0, 1, 2, 3, 4, 100]", run("""
            use std::collections::seq
            let f = { n } -> [...seq::range { start = 0, end = n }, 100]
            (f { n = 5 }).to_dbg {}
        """))

    @Test fun `strings`() =
        assertEquals("[\"a\", \"b\", \"c\"]", run("""
            let f = { base, s } -> [...base, s]
            (f { base = ["a", "b"], s = "c" }).to_dbg {}
        """))

    @Test fun `floats`() =
        assertEquals("[1.5, 2.5, 3.5]", run("""
            let f = { base, x } -> [...base, x]
            (f { base = [1.5, 2.5], x = 3.5 }).to_dbg {}
        """))

    @Test fun `only an empty spread`() =
        assertEquals(0L, run("""
            use std::collections::seq
            let f = { e: [Int] } -> seq::size { xs = [...e] }
            f { e = [] }
        """))

    @Test fun `the result is independent of the spread source`() =
        assertEquals("[1, 2, 3] [1, 2, 3, 4]", run("""
            let f = { base } -> do
              let ys = [...base, 4]
              "$(base.to_dbg {}) $(ys.to_dbg {})"
            f { base = [1, 2, 3] }
        """))
}
