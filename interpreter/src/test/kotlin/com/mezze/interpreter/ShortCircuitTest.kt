package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * `&&` and `||` short-circuit: the right side runs only when the left one leaves the
 * answer open.
 *
 * Until 2026-12-19 they did not. The operators are the `and` / `or` methods of the
 * LogicalAnd / LogicalOr abilities, a method call evaluates its argument first, and so
 * `x != 0 && 100 / x > 20` divided by zero at x = 0. For a Bool left side the compiler
 * now emits `if a then b else False` / `if a then True else b`.
 *
 * The skipped side is observed two ways: it would divide by zero, and it would call a
 * function that counts its calls in an accumulator threaded through a fold.
 */
class ShortCircuitTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun run(body: String): Any =
        MezzeTestHelper.run("use std::collections::seq\nuse std::collections::iter\n\n${body.trimIndent()}")

    @Test
    fun `and skips its right side when the left is false`() =
        assertEquals(false, run("let f = { x } -> x != 0 && 100 / x > 20\nf { x = 0 }"))

    @Test
    fun `or skips its right side when the left is true`() =
        assertEquals(true, run("let f = { x } -> x == 0 || 100 / x > 20\nf { x = 0 }"))

    @Test
    fun `and evaluates its right side when the left is true`() {
        assertEquals(true, run("let f = { x } -> x != 0 && 100 / x > 20\nf { x = 4 }"))
        assertEquals(false, run("let f = { x } -> x != 0 && 100 / x > 20\nf { x = 50 }"))
    }

    @Test
    fun `or evaluates its right side when the left is false`() {
        assertEquals(true, run("let f = { x } -> x == 0 || 100 / x > 20\nf { x = 4 }"))
        assertEquals(false, run("let f = { x } -> x == 0 || 100 / x > 20\nf { x = 50 }"))
    }

    @Test
    fun `the truth tables`() {
        // and: TT TF FT FF -> 1000 ; or: -> 1110 ; packed as digits
        assertEquals(
            10001110L,
            run(
                """
                let b = { v } -> if v then 1 else 0
                let main = {} -> do
                  let t = 1 == 1
                  let f = 1 == 2
                  let a = b { v = t && t } * 1000 + b { v = t && f } * 100 + b { v = f && t } * 10 + b { v = f && f }
                  let o = b { v = t || t } * 1000 + b { v = t || f } * 100 + b { v = f || t } * 10 + b { v = f || f }
                  a * 10000 + o
                main {}
                """,
            ),
        )
    }

    @Test
    fun `a chain stops at the first false and at the first true`() {
        // the third term would divide by zero
        assertEquals(false, run("let f = { x } -> x > 0 && x > 100 && 1 / (x - 5) > 0\nf { x = 5 }"))
        assertEquals(true, run("let f = { x } -> x < 0 || x == 5 || 1 / (x - 5) > 0\nf { x = 5 }"))
    }

    @Test
    fun `mixed and-or keeps its precedence`() {
        // a || b && c  is  a || (b && c)
        assertEquals(true, run("let f = { a, b, c } -> a || b && c\nf { a = 1 == 1, b = 1 == 2, c = 1 == 2 }"))
        assertEquals(false, run("let f = { a, b, c } -> a || b && c\nf { a = 1 == 2, b = 1 == 1, c = 1 == 2 }"))
        // a && b || c  is  (a && b) || c
        assertEquals(true, run("let f = { a, b, c } -> a && b || c\nf { a = 1 == 2, b = 1 == 2, c = 1 == 1 }"))
        assertEquals(false, run("let f = { a, b, c } -> a && b || c\nf { a = 1 == 1, b = 1 == 2, c = 1 == 2 }"))
    }

    @Test
    fun `in an if condition, a let, a filter predicate and a fold condition`() {
        assertEquals(7L, run("let f = { x } -> if x != 0 && 100 / x > 20 then 1 else 7\nf { x = 0 }"))
        assertEquals(
            3L,
            run(
                """
                let f = { x } -> do
                  let ok = x == 0 || 100 / x > 20
                  if ok then 3 else 4
                f { x = 0 }
                """,
            ),
        )
        // 0 is skipped without dividing; 100 / x > 20 for x in 1..4
        assertEquals(
            4L,
            run("let main = {} -> seq::size { xs = seq::filter { xs = seq::range { start = 0, end = 10 }, p = { x } -> x != 0 && 100 / x > 20 } }\nmain {}"),
        )
        assertEquals(
            4L,
            run("let main = {} -> seq::fold { xs = seq::range { start = 0, end = 10 }, init = 0, f = { acc, x } -> if x != 0 && 100 / x > 20 then acc + 1 else acc }\nmain {}"),
        )
        assertEquals(
            5L,
            run("let main = {} -> seq::fold { xs = seq::range { start = 0, end = 10 }, init = 0, f = { acc, x } -> if x == 0 || 100 / x > 20 then acc + 1 else acc }\nmain {}"),
        )
    }

    @Test
    fun `the skipped side is not called`() {
        // `tick` returns its argument's successor wrapped with a flag; the count of calls
        // is carried in the result: calls happen only where the left side lets them.
        assertEquals(
            2L,
            run(
                """
                let probe = { n, go } -> if go then { calls = n + 1, yes = n + 1 > 0 } else { calls = n, yes = 1 == 2 }
                let main = {} -> do
                  let a = probe { n = 0, go = (1 == 2) && (1 / 0 > 0) }
                  let b = probe { n = a.calls, go = (1 == 1) || (1 / 0 > 0) }
                  let c = probe { n = b.calls, go = (1 == 1) && (2 > 1) }
                  c.calls
                main {}
                """,
            ),
        )
    }

    /**
     * A callback is where this stayed broken longest: there the call resolves to Bool's
     * `and` impl, the impl is inlined, and what is left is the Bool native — which
     * evaluated both arguments until it was given an inline form.
     */
    @Test
    fun `in a callback passed to filter, count and any`() {
        val p = "{ x } -> x != 0 && 100 / x > 20"
        val xs = "seq::range { start = 0, end = 10 }"
        assertEquals(4L, run("let main = {} -> seq::size { xs = seq::filter { xs = $xs, p = $p } }\nmain {}"))
        assertEquals(4L, run("let main = {} -> seq::count { xs = $xs, p = $p }\nmain {}"))
        assertEquals(true, run("let main = {} -> seq::any { xs = $xs, p = $p }\nmain {}"))
        assertEquals(true, run("let main = {} -> seq::any { xs = $xs, p = { x } -> x == 0 || 100 / x > 1000 }\nmain {}"))
    }

    /** The function form, called directly with its fields in order, is the same thing. */
    @Test
    fun `bool and, bool or called directly`() {
        assertEquals(false, run("use std::bool\nlet main = {} -> bool::and { l = 1 == 2, r = 1 / 0 > 0 }\nmain {}"))
        assertEquals(true, run("use std::bool\nlet main = {} -> bool::or { l = 1 == 1, r = 1 / 0 > 0 }\nmain {}"))
        assertEquals(true, run("use std::bool\nlet main = {} -> bool::and { l = 1 == 1, r = 2 > 1 }\nmain {}"))
        assertEquals(false, run("use std::bool\nlet main = {} -> bool::or { l = 1 == 2, r = 2 < 1 }\nmain {}"))
    }
}
