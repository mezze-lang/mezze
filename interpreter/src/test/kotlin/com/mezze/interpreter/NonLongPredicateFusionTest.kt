package com.mezze.interpreter

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * A filter predicate comparing the element against a NON-Int operand must not
 * reach FusedLongPipeline. `http::segments` is `seq::filter` over `str::split`
 * with `{ x } -> x != ""`: the predicate classifier's Shape A′ accepts any
 * parameter-free right-hand side, so `""` rode into the pipeline's long
 * `filterCmpRhs` child and every call died with
 * `UnsupportedSpecializationException: FusedLongPipeline … [String …]`
 * (found by the generated `bench/cases/httpops`, 2026-12-21).
 */
class NonLongPredicateFusionTest {

    private fun eval(source: String): Any = MezzeTestHelper.run(source)

    @Test
    fun `size of a Str filter with a Str literal operand`() {
        val src = """
            use std::collections::seq
            use std::str

            let main = {} ->
              seq::size { xs = seq::filter { xs = str::split { s = "/users/7/posts", delimiter = "/" }, p = { x } -> x != "" } }
            main {}
        """.trimIndent()
        assertEquals(3L, eval(src))
    }

    @Test
    fun `fold over a Str filter with a captured Str operand`() {
        val src = """
            use std::collections::seq
            use std::str

            let main = {} -> do
              let skip = "users"
              let parts = seq::filter { xs = str::split { s = "/users/7/posts", delimiter = "/" }, p = { x } -> x != skip }
              seq::fold { xs = parts, init = 0, f = { acc, x } -> acc + 1 }
            main {}
        """.trimIndent()
        // "", "7", "posts"
        assertEquals(3L, eval(src))
    }

    @Test
    fun `a generic helper filtering Str by a captured operand`() {
        val src = """
            use std::collections::seq
            use std::str

            let drop_eq = { xs, v } -> seq::filter { xs = xs, p = { x } -> x != v }
            let main = {} ->
              seq::size { xs = drop_eq { xs = str::split { s = "/users/7/posts", delimiter = "/" }, v = "" } }
            main {}
        """.trimIndent()
        assertEquals(3L, eval(src))
    }

    @Test
    fun `a generic helper filtering Str by a literal`() {
        val src = """
            use std::collections::seq
            use std::str

            let nonempty = { xs } -> seq::filter { xs = xs, p = { x } -> x != "" }
            let main = {} ->
              seq::size { xs = nonempty { xs = str::split { s = "/users/7/posts", delimiter = "/" } } }
            main {}
        """.trimIndent()
        assertEquals(3L, eval(src))
    }

    @Test
    fun `http segments`() {
        val src = """
            use std::collections::seq
            use std::effects::http

            let main = {} -> seq::size { xs = http::segments { path = "/users/7/posts" } }
            main {}
        """.trimIndent()
        assertEquals(3L, eval(src))
    }

    @Test
    fun `an Int filter still fuses and is right`() {
        val src = """
            use std::collections::seq

            let main = {} -> do
              let lim = 3
              seq::size { xs = seq::filter { xs = seq::range { start = 0, end = 10 }, p = { x } -> x != lim } }
            main {}
        """.trimIndent()
        assertEquals(9L, eval(src))
    }
}
