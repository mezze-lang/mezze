package com.mezze.interpreter.stdlib

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * `set::remove_all` drops exactly the listed elements — with many elements (one difference,
 * since 2026-12-19) and with few (a remove each) — ignoring absent and repeated ones; and
 * `sorted_set::symmetric_difference` (one merge since the same day) keeps exactly the elements
 * in one set but not both, in order. Expectations computed in Kotlin.
 */
class SetRemoveAllTest {
    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun run(body: String): Any = MezzeTestHelper.run("""
        use std::collections::seq
        use std::collections::list
        use std::collections::set
        use std::collections::sorted_set
        let main = {} -> do
          $body
        main {}
    """.trimIndent())

    private fun digest(xs: Collection<Int>) = xs.size * 1_000_000_000L + xs.sumOf { it.toLong() }

    @Test
    fun `remove_all with many elements`() {
        val drop = (0 until 500).map { it * 2 } + listOf(5000, 5001, 2, 4)
        assertEquals(digest((0 until 1000).toSet() - drop.toSet()), run("""
          let s = set::from_seq { xs = seq::range { start = 0, end = 1000 } }
          let r = set::remove_all { s = s, xs = [${drop.joinToString(", ")}] }
          set::size { s = r } * 1000000000 + set::fold { s = r, init = 0, f = { acc, x } -> acc + x }
        """))
    }

    @Test
    fun `remove_all with few elements`() {
        assertEquals(digest((0 until 1000).toSet() - setOf(3, 700)), run("""
          let s = set::from_seq { xs = seq::range { start = 0, end = 1000 } }
          let r = set::remove_all { s = s, xs = [3, 700, 700, 4000] }
          set::size { s = r } * 1000000000 + set::fold { s = r, init = 0, f = { acc, x } -> acc + x }
        """))
    }

    @Test
    fun `sorted_set symmetric_difference`() {
        val a = (0 until 300).map { it * 3 }.toSet(); val b = (0 until 300).map { it * 5 }.toSet()
        val expected = ((a - b) + (b - a)).sorted()
        val order = expected.fold(0L) { acc, x -> (acc * 31 + x) % 1_000_000_007 }
        assertEquals(order * 1000 + expected.size, run("""
          let a = sorted_set::from_seq { xs = seq::map { xs = seq::range { start = 0, end = 300 }, f = { x } -> x * 3 } }
          let b = sorted_set::from_seq { xs = seq::map { xs = seq::range { start = 0, end = 300 }, f = { x } -> x * 5 } }
          let d = sorted_set::symmetric_difference { s1 = a, s2 = b }
          let order = list::fold_left { xs = sorted_set::to_list { s = d }, init = 0, f = { acc, x } -> (acc * 31 + x) % 1000000007 }
          order * 1000 + sorted_set::size { s = d }
        """))
    }
}
