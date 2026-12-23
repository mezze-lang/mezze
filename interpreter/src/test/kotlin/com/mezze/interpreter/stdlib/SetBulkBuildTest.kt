package com.mezze.interpreter.stdlib

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import kotlin.test.assertEquals

/**
 * The set and sorted-set builders that since 2026-12-20 build in one go — `seq::to_set`,
 * `deque::to_set`, `set::insert_all` (bulk), `seq::to_sorted_set`, `deque::to_sorted_set`,
 * `sorted_set::filter_map` (one sort), `sorted_set::filter` / `range` / `head_set` /
 * `tail_set` (in-order survivors, no comparison) — against Kotlin. Inputs repeat elements and
 * arrive out of order; a sorted result is checked in ORDER (an order-sensitive digest), a
 * hashed one by its size and sum.
 */
class SetBulkBuildTest {
    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    companion object {
        // 600 values, each of 0..199 three times, in a scrambled order.
        val input = (0 until 600).map { (it * 37) % 200 }
        val inputLit = "[${input.joinToString(", ")}]"
        fun ordered(xs: List<Int>) = xs.fold(0L) { acc, x -> (acc * 31 + x) % 1_000_000_007 } * 1000 + xs.size
        fun hashed(xs: Collection<Int>) = xs.size * 1_000_000_000L + xs.sumOf { it.toLong() }
        val sorted = input.toSortedSet().toList()

        @JvmStatic
        fun cases() = listOf(
            Arguments.of("seq::to_set", "hashed { s = seq::to_set { xs = $inputLit } }", hashed(input.toSet())),
            Arguments.of("deque::to_set", "hashed { s = deque::to_set { d = deque::from_seq { xs = $inputLit } } }", hashed(input.toSet())),
            Arguments.of("set::insert_all", "hashed { s = set::insert_all { s = set::from_seq { xs = [1000, 1001, 3] }, xs = $inputLit } }", hashed(input.toSet() + setOf(1000, 1001))),
            Arguments.of("seq::to_sorted_set", "ordered { s = seq::to_sorted_set { xs = $inputLit } }", ordered(sorted)),
            Arguments.of("deque::to_sorted_set", "ordered { s = deque::to_sorted_set { d = deque::from_seq { xs = $inputLit } } }", ordered(sorted)),
            Arguments.of("sorted_set::filter", "ordered { s = sorted_set::filter { s = sorted_set::from_seq { xs = $inputLit }, p = { val } -> val % 3 == 1 } }", ordered(sorted.filter { it % 3 == 1 })),
            Arguments.of("sorted_set::range", "ordered { s = sorted_set::range { s = sorted_set::from_seq { xs = $inputLit }, lo = 40, hi = 150 } }", ordered(sorted.filter { it in 40..150 })),
            Arguments.of("sorted_set::head_set", "ordered { s = sorted_set::head_set { s = sorted_set::from_seq { xs = $inputLit }, to = 77 } }", ordered(sorted.filter { it < 77 })),
            Arguments.of("sorted_set::tail_set", "ordered { s = sorted_set::tail_set { s = sorted_set::from_seq { xs = $inputLit }, from = 120 } }", ordered(sorted.filter { it >= 120 })),
            Arguments.of("sorted_set::filter_map", "ordered { s = sorted_set::filter_map { set = sorted_set::from_seq { xs = $inputLit }, f = { val } -> if val % 2 == 0 then Some { val = 500 - val } else None } }", ordered(sorted.filter { it % 2 == 0 }.map { 500 - it }.sorted())),
        )
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `agrees with Kotlin`(name: String, expr: String, expected: Long) {
        val out = MezzeTestHelper.run("""
            use std::collections::seq
            use std::collections::list
            use std::collections::deque
            use std::collections::set
            use std::collections::sorted_set
            let hashed = { s } -> set::size { s = s } * 1000000000 + set::fold { s = s, init = 0, f = { acc, x } -> acc + x }
            let ordered = { s } -> list::fold_left { xs = sorted_set::to_list { s = s }, init = 0, f = { acc, x } -> (acc * 31 + x) % 1000000007 } * 1000 + sorted_set::size { s = s }
            let main = {} -> $expr
            main {}
        """.trimIndent())
        assertEquals(expected, out, name)
    }
}
