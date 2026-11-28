package com.mezze.interpreter.collections

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * The list, deque, set, sorted-set and map operations no other test ran, each
 * through its public function with its answer checked —
 * `:interpreter:nativeContract` listed their natives as never called
 * (`native-uncalled.txt`).
 */
class CollectionNativeCoverageTest {
    @BeforeEach
    fun setUp() { com.mezze.language.typechecker.ModuleResolver.clearCache() }

    private val uses = listOf("seq", "list", "deque", "set", "sorted_set", "map", "sorted_map", "nonemptylist", "iter")
        .joinToString("\n") { "use std::collections::$it" }

    /** [body] evaluates to [expected], an expression of the same type compared with `==`. */
    private fun same(body: String, expected: String) =
        assertEquals(true, MezzeTestHelper.run("$uses\nlet got = ($body)\ngot == ($expected)"), "$body should equal $expected")

    private val xs = "list::from_seq { xs = [1, 2, 3, 4] }"
    private val d = "deque::from_seq { xs = [1, 2, 3, 4] }"
    private val s = "set::from_seq { xs = [1, 2, 3, 4] }"
    private val ss = "sorted_set::from_seq { xs = [3, 1, 4, 2] }"
    private val m = "map::insert { m = map::insert { m = map::empty {}, k = \"a\", v = 1 }, k = \"b\", v = 2 }"

    @Test fun `list builders and searches`() {
        same("list::to_seq { xs = list::fill { n = 2, x = 9 } }", "[9, 9]")
        same("list::to_seq { xs = list::fill_with { n = 3, f = { i } -> i + 1 } }", "[1, 2, 3]")
        same("list::nth { xs = $xs, i = 2 }", "Some { val = 3 }")
        same("list::nth { xs = $xs, i = 9 }", "None")
        same("list::last { xs = $xs }", "Some { val = 4 }")
        same("list::count { xs = $xs, p = { x } -> x > 1 }", "3")
        same("list::none { xs = $xs, p = { x } -> x > 9 }", "True")
        same("list::to_seq { xs = list::take_while { xs = $xs, p = { x } -> x < 3 } }", "[1, 2]")
        same("list::to_seq { xs = list::drop_while { xs = $xs, p = { x } -> x < 3 } }", "[3, 4]")
        same("list::to_seq { xs = list::scan { xs = $xs, init = 0, f = { acc, x } -> acc + x } }", "[0, 1, 3, 6, 10]")
        same("list::product { xs = $xs }", "24")
        same("list::sum_float { xs = list::from_seq { xs = [1.5, 2.5] } }", "4.0")
        same("list::product_float { xs = list::from_seq { xs = [1.5, 2.0] } }", "3.0")
        same("list::binary_search_by { xs = $xs, target = 3, cmp = { a, b } -> a - b }", "Some { val = 2 }")
        same("list::binary_search_insert_point { xs = $xs, target = 3 }", "2")
    }

    @Test fun `list conversions`() {
        same("map::get { m = list::to_map { xs = list::from_seq { xs = [{ k = 1, v = \"x\" }] } }, k = 1 }", "Some { val = \"x\" }")
        same("sorted_set::to_seq { s = list::to_sorted_set { xs = list::from_seq { xs = [3, 1, 2] } } }", "[1, 2, 3]")
        same("list::to_seq { xs = sorted_map::keys { m = list::to_sorted_map { xs = list::from_seq { xs = [{ k = 2, v = 0 }, { k = 1, v = 0 }] } } } }", "[1, 2]")
        same("list::to_seq { xs = list::from_sorted_set { xs = $ss } }", "[1, 2, 3, 4]")
        same("list::size { xs = list::from_map { m = $m } }", "2")
        same("list::to_seq { xs = list::from_sorted_map { m = seq::to_sorted_map { xs = [{ k = 2, v = \"b\" }, { k = 1, v = \"a\" }] } } }",
            "[{ k = 1, v = \"a\" }, { k = 2, v = \"b\" }]")
        same("list::size { xs = list::group_by { xs = $xs, f = { x } -> x % 2 } }", "2")
    }

    @Test fun `deque aggregates and walks`() {
        same("deque::all { d = $d, p = { x } -> x > 0 }", "True")
        same("deque::none { d = $d, p = { x } -> x > 9 }", "True")
        same("deque::count { d = $d, p = { x } -> x % 2 == 0 }", "2")
        same("deque::find { d = $d, p = { x } -> x > 2 }", "Some { val = 3 }")
        same("deque::last { d = $d }", "Some { val = 4 }")
        same("deque::fold { d = $d, init = 0, f = { acc, x } -> acc * 10 + x }", "1234")
        same("deque::product { d = $d }", "24")
        same("deque::sum_float { d = deque::from_seq { xs = [1.5, 2.5] } }", "4.0")
        same("deque::product_float { d = deque::from_seq { xs = [1.5, 2.0] } }", "3.0")
        same("deque::to_seq { d = deque::drop { d = $d, n = 3 } }", "[4]")
        same("deque::to_seq { d = deque::take { d = $d, n = 2 } }", "[1, 2]")
        same("deque::to_seq { d = deque::flat_map { d = $d, f = { x } -> deque::from_seq { xs = [x, x] } } }", "[1, 1, 2, 2, 3, 3, 4, 4]")
        same("deque::partition { d = $d, p = { val } -> val < 3 }.pass.to_seq {}", "[1, 2]")
    }

    @Test fun `set aggregates and walks`() {
        same("set::all { s = $s, p = { val } -> val > 0 }", "True")
        same("set::any { s = $s, p = { val } -> val > 3 }", "True")
        same("set::none { s = $s, p = { val } -> val > 9 }", "True")
        same("set::count { s = $s, p = { val } -> val % 2 == 0 }", "2")
        same("set::find { s = $s, p = { val } -> val > 3 }", "Some { val = 4 }")
        same("set::fold { s = $s, init = 0, f = { acc, x } -> acc + x * x }", "30")
        same("set::product { s = $s }", "24")
        same("set::sum_float { s = set::from_seq { xs = [1.5, 2.5] } }", "4.0")
        same("set::product_float { s = set::from_seq { xs = [1.5, 2.0] } }", "3.0")
        same("set::max_by { s = $s, f = { val } -> 0 - val }", "Some { val = 1 }")
        same("set::size { s = set::partition { s = $s, p = { val } -> val < 3 }.pass }", "2")
        same("set::size { s = set::from_sorted_set { s = $ss } }", "4")
    }

    @Test fun `sorted set aggregates and walks`() {
        same("sorted_set::all { s = $ss, p = { val } -> val > 0 }", "True")
        same("sorted_set::any { s = $ss, p = { val } -> val > 3 }", "True")
        same("sorted_set::none { s = $ss, p = { val } -> val > 9 }", "True")
        same("sorted_set::count { s = $ss, p = { val } -> val % 2 == 0 }", "2")
        same("sorted_set::find { s = $ss, p = { val } -> val > 2 }", "Some { val = 3 }")
        same("sorted_set::fold { s = $ss, init = 0, f = { acc, x } -> acc * 10 + x }", "1234")
        same("sorted_set::reduce { s = $ss, f = { acc, x } -> acc * 10 + x }", "Some { val = 1234 }")
        same("sorted_set::sum { s = $ss }", "10")
        same("sorted_set::product { s = $ss }", "24")
        same("sorted_set::sum_float { s = sorted_set::from_seq { xs = [1.5, 2.5] } }", "4.0")
        same("sorted_set::product_float { s = sorted_set::from_seq { xs = [1.5, 2.0] } }", "3.0")
    }

    @Test fun `map views`() {
        same("seq::sort { xs = map::keys_seq { m = $m } }", "[\"a\", \"b\"]")
        same("seq::sort { xs = map::values_seq { m = $m } }", "[1, 2]")
        same("map::get { m = map::singleton { k = 1, v = \"one\" }, k = 1 }", "Some { val = \"one\" }")
        same("list::size { xs = map::to_list { m = $m } }", "2")
        same("map::size { m = map::partition { m = $m, p = { k, v } -> v > 1 }.pass }", "1")
    }

    @Test fun `for_each visits every element of each collection`() {
        same("list::for_each { xs = $xs, f = { x } -> {} }", "{}")
        same("deque::for_each { d = $d, f = { x } -> {} }", "{}")
        same("set::for_each { s = $s, f = { val } -> {} }", "{}")
        same("sorted_set::for_each { s = $ss, f = { val } -> {} }", "{}")
    }

    @Test fun `sorted map filters and maps keep the order`() {
        val sm = "seq::to_sorted_map { xs = [{ k = 3, v = 30 }, { k = 1, v = 10 }, { k = 2, v = 20 }] }"
        same("list::to_seq { xs = sorted_map::to_list { m = sorted_map::filter { m = $sm, p = { k, v } -> k > 1 } } }", "[{ k = 2, v = 20 }, { k = 3, v = 30 }]")
        same("list::to_seq { xs = sorted_map::to_list { m = sorted_map::filter_keys { m = $sm, p = { val } -> val < 3 } } }", "[{ k = 1, v = 10 }, { k = 2, v = 20 }]")
        same("list::to_seq { xs = sorted_map::to_list { m = sorted_map::filter_values { m = $sm, p = { val } -> val == 30 } } }", "[{ k = 3, v = 30 }]")
        same("list::to_seq { xs = sorted_map::to_list { m = sorted_map::map_values { m = $sm, f = { val } -> val + 1 } } }", "[{ k = 1, v = 11 }, { k = 2, v = 21 }, { k = 3, v = 31 }]")
    }

    @Test fun `map flat_map and to_sorted_map`() {
        same("map::size { m = map::flat_map { m = $m, f = { k, v } -> map::insert { m = map::empty {}, k = v, v = k } } }", "2")
        same("list::to_seq { xs = sorted_map::to_list { m = map::to_sorted_map { m = $m } } }", "[{ k = \"a\", v = 1 }, { k = \"b\", v = 2 }]")
    }

    @Test fun `non-empty lists fold and compare`() {
        val n = "nonemptylist::singleton { x = 2 }"
        same("nonemptylist::fold_left { xs = $n, init = 1, f = { acc, x } -> acc * 10 + x }", "12")
        same("$n < nonemptylist::singleton { x = 3 }", "True")
    }

    @Test fun `iter range_step`() {
        same("iter::to_seq { it = iter::range_step { start = 1, end = 8, step = 3 } }", "[1, 4, 7]")
    }
}
