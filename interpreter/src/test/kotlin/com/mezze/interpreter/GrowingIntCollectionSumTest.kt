package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * THE GROWING Int through every collection's `sum` / `product` (step 4, 2026-12-21). Each of these was its
 * own loop over longs that WRAPPED past 64 bits (B-22: `seq::sum` wrapped while `+` trapped). Each now
 * answers the exact value, and accepts elements that already grew. Expected values computed outside Mezze.
 */
class GrowingIntCollectionSumTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private val big = "9223372036854775807"           // int_max
    private val twice = "18446744073709551614"        // int_max + int_max
    private val sq = "85070591730234615847396907784232501249"   // int_max * int_max

    private fun run(uses: String, body: String): String =
        MezzeTestHelper.run("use std::int\n$uses\n\nint::to_str { n = $body }\n").toString()

    @Test fun `seq sum`() =
        assertEquals(twice, run("use std::collections::seq", "seq::sum { xs = [$big, $big] }"))

    @Test fun `seq product`() =
        assertEquals(sq, run("use std::collections::seq", "seq::product { xs = [$big, $big] }"))

    @Test fun `seq sum of elements that already grew`() =
        assertEquals("27670116110564327422",
            run("use std::collections::seq", "seq::sum { xs = [$big + 1, $big + 1, $big - 1] }"))

    @Test fun `seq fold with plus and with times`() {
        assertEquals(twice, run("use std::collections::seq", "seq::fold { xs = [$big, $big], init = 0, f = { acc, x } -> acc + x }"))
        assertEquals(sq, run("use std::collections::seq", "seq::fold { xs = [$big, $big], init = 1, f = { acc, x } -> acc * x }"))
    }

    @Test fun `list sum and product`() {
        assertEquals(twice, run("use std::collections::seq\nuse std::collections::list", "list::sum { xs = list::from_seq { xs = [$big, $big] } }"))
        assertEquals(sq, run("use std::collections::seq\nuse std::collections::list", "list::product { xs = list::from_seq { xs = [$big, $big] } }"))
    }

    @Test fun `set sum and product`() {
        assertEquals("18446744073709551613", run("use std::collections::set", "set::sum { s = set::from_seq { xs = [$big, $big - 1] } }"))
        assertEquals("85070591730234615838173535747377725442",
            run("use std::collections::set", "set::product { s = set::from_seq { xs = [$big, $big - 1] } }"))
    }

    @Test fun `deque sum and product`() {
        assertEquals(twice, run("use std::collections::deque", "deque::sum { d = deque::from_seq { xs = [$big, $big] } }"))
        assertEquals(sq, run("use std::collections::deque", "deque::product { d = deque::from_seq { xs = [$big, $big] } }"))
    }

    @Test fun `sorted set sum`() =
        assertEquals("18446744073709551613",
            run("use std::collections::sorted_set", "sorted_set::sum { s = sorted_set::from_seq { xs = [$big, $big - 1] } }"))

    @Test fun `map sum of values`() =
        assertEquals(twice, run("use std::collections::map",
            "map::sum_values { m = map::of { of = [{ k = 1, v = $big }, { k = 2, v = $big }] } }"))

    @Test fun `sorted map sum of values`() =
        assertEquals(twice, run("use std::collections::sorted_map",
            "sorted_map::sum_values { m = sorted_map::insert { m = sorted_map::insert { m = sorted_map::empty {}, k = 1, v = $big }, k = 2, v = $big } }"))

    @Test fun `iter sum`() =
        assertEquals(twice, run("use std::collections::iter", "iter::sum { it = iter::from_seq { xs = [$big, $big] } }"))
}
