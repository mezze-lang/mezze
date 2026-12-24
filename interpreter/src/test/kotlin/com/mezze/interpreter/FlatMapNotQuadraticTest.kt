package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `set::flat_map` / `map::flat_map` merged each small inner collection into the accumulated result with
 * `union` / `putAll`, whose cost is the RESULT's size: quadratic — 153 µs an element for a 1e5 set, and a 1e5
 * map ran past four minutes (miscops k2/k3, 2026-12-24). 40 000 elements took seconds; linear, a fraction.
 */
class FlatMapNotQuadraticTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun timed(src: String): Pair<Any, Double> {
        MezzeTestHelper.run(src.replace("40000", "200"))            // warm the harness and the stdlib
        val t0 = System.nanoTime()
        val r = MezzeTestHelper.run(src)
        return r to (System.nanoTime() - t0) / 1e9
    }

    @Test
    fun `set flat_map is linear`() {
        val (r, s) = timed("""
            use std::collections::seq
            use std::collections::set
            set::size { s = set::flat_map { s = set::from_seq { xs = seq::range { start = 0, end = 40000 } }, f = { val } -> set::from_seq { xs = [val, val + 40000] } } }
        """.trimIndent())
        assertEquals(80000L, r)
        assertTrue(s < 2.0, "set flat_map of 40 000 took ${s}s")
    }

    @Test
    fun `map flat_map is linear`() {
        val (r, s) = timed("""
            use std::collections::seq
            use std::collections::map
            let m = seq::fold { xs = seq::range { start = 0, end = 40000 }, init = map::empty {}, f = { acc, x } -> map::insert { m = acc, k = x, v = x } }
            map::size { m = map::flat_map { m = m, f = { k, v } -> map::insert { m = map::singleton { k = k, v = v }, k = k + 40000, v = v } } }
        """.trimIndent())
        assertEquals(80000L, r)
        assertTrue(s < 2.0, "map flat_map of 40 000 took ${s}s")
    }
}
