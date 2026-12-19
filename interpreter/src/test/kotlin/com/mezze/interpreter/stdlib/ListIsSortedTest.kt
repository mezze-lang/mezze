package com.mezze.interpreter.stdlib

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import kotlin.test.assertEquals

/**
 * `list::is_sorted`, `is_sorted_descending` and `is_sorted_by` (a native walk since
 * 2026-12-19; it was a recursive guest walk at ~260 ns an element). Each case is a list
 * literal and the answer Kotlin gives for the same order.
 */
class ListIsSortedTest {
    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    companion object {
        private val lists = listOf(
            listOf(), listOf(5), listOf(1, 2, 3), listOf(1, 1, 2, 2), listOf(3, 2, 1),
            listOf(1, 2, 0), listOf(0, 2, 1, 3), (0 until 500).toList(), (0 until 500).toList() + listOf(-1),
        )
        @JvmStatic
        fun cases() = lists.flatMap { xs ->
            listOf(
                Arguments.of("is_sorted", xs, xs.zipWithNext().all { (a, b) -> a <= b }),
                Arguments.of("is_sorted_descending", xs, xs.zipWithNext().all { (a, b) -> a >= b }),
                // An empty literal gives a custom comparator nothing to fix the element type
                // by (`Ord` would be ambiguous), so the custom order skips it.
                Arguments.of("by_parity_then_value", xs, xs.zipWithNext().all { (a, b) -> (a % 2) < (b % 2) || ((a % 2) == (b % 2) && a <= b) }),
            ).filter { !(it.get()[0] == "by_parity_then_value" && xs.isEmpty()) }
        }
    }

    @ParameterizedTest(name = "{0} of {1}")
    @MethodSource("cases")
    fun `agrees with Kotlin`(op: String, xs: List<Int>, expected: Boolean) {
        val lit = "list::from_seq { xs = [${xs.joinToString(", ")}] }"
        val call = when (op) {
            "by_parity_then_value" -> "list::is_sorted_by { xs = $lit, cmp = { a, b } -> a % 2 < b % 2 || (a % 2 == b % 2 && a <= b) }"
            else -> "list::$op { xs = $lit }"
        }
        val out = MezzeTestHelper.run("use std::collections::list\nlet main = {} -> if $call then 1 else 0\nmain {}")
        assertEquals(if (expected) 1L else 0L, out)
    }
}
