package com.mezze.interpreter.collections

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * The `std::collections::seq` operations no other test ran, each through its
 * public function with its answer checked — `:interpreter:nativeContract`
 * listed their natives as never called (`native-uncalled.txt`).
 */
class SeqNativeCoverageTest {
    @BeforeEach
    fun setUp() { com.mezze.language.typechecker.ModuleResolver.clearCache() }

    private fun eval(body: String): Any? = MezzeTestHelper.run("use std::collections::seq\nuse std::collections::deque\nuse std::collections::set\nuse std::collections::sorted_set\nuse std::collections::map\n" + body.trimIndent())

    /** [body] evaluates to [expected], an expression of the same type compared with `==`. */
    private fun same(body: String, expected: String) =
        assertEquals(true, eval("let got = ($body)\ngot == ($expected)"), "$body should equal $expected")

    @Test fun `empty, singleton and fill build what they say`() {
        same("seq::size { xs = seq::empty {} } + 0", "0")
        same("seq::singleton { x = 7 }", "[7]")
        same("seq::fill { n = 3, x = \"a\" }", "[\"a\", \"a\", \"a\"]")
        same("seq::fill { n = 0, x = 1 }", "[]")
        same("seq::fill_with { n = 4, f = { i } -> i * i }", "[0, 1, 4, 9]")
    }

    @Test fun `range_step counts by its step, either way`() {
        same("seq::range_step { start = 0, end = 10, step = 3 }", "[0, 3, 6, 9]")
        same("seq::range_step { start = 5, end = 0, step = 0 - 2 }", "[5, 3, 1]")
    }

    @Test fun `chunks, windows and sliding cut where they should`() {
        same("seq::chunk { xs = [1, 2, 3, 4, 5], size = 2 }", "[[1, 2], [3, 4], [5]]")
        same("seq::chunks_exact { xs = [1, 2, 3, 4, 5], size = 2 }", "[[1, 2], [3, 4]]")
        same("seq::windows { xs = [1, 2, 3, 4], size = 3 }", "[[1, 2, 3], [2, 3, 4]]")
        same("seq::sliding { xs = [1, 2, 3], size = 2 }", "[[1, 2], [2, 3]]")
    }

    @Test fun `rotations and intersperse move elements`() {
        same("seq::rotate_left { xs = [1, 2, 3, 4], n = 1 }", "[2, 3, 4, 1]")
        same("seq::rotate_right { xs = [1, 2, 3, 4], n = 1 }", "[4, 1, 2, 3]")
        same("seq::intersperse { xs = [1, 2, 3], sep = 0 }", "[1, 0, 2, 0, 3]")
    }

    @Test fun `split_at and span split into l and r`() {
        same("seq::split_at { xs = [1, 2, 3, 4], i = 1 }", "{ l = [1], r = [2, 3, 4] }")
        same("seq::span { xs = [1, 2, 5, 1], p = { x } -> x < 3 }", "{ l = [1, 2], r = [5, 1] }")
    }

    @Test fun `zip_with_index and enumerate pair each element with its index`() {
        same("seq::zip_with_index { xs = [\"a\", \"b\"] }", "[{ value = \"a\", index = 0 }, { value = \"b\", index = 1 }]")
        same("seq::enumerate { xs = [\"a\", \"b\"] }", "[{ value = \"a\", index = 0 }, { value = \"b\", index = 1 }]")
    }

    @Test fun `predicates over every element`() {
        same("seq::all { xs = [2, 4], p = { x } -> x % 2 == 0 }", "True")
        same("seq::all { xs = [2, 3], p = { x } -> x % 2 == 0 }", "False")
        same("seq::none { xs = [1, 3], p = { x } -> x % 2 == 0 }", "True")
        same("seq::none { xs = [1, 2], p = { x } -> x % 2 == 0 }", "False")
        same("seq::is_sorted_descending { xs = [3, 2, 2, 1] }", "True")
        same("seq::is_sorted_descending { xs = [3, 4] }", "False")
    }

    @Test fun `float aggregates`() {
        same("seq::sum_float { xs = [1.5, 2.5] }", "4.0")
        same("seq::product_float { xs = [1.5, 2.0] }", "3.0")
        same("seq::max_float { xs = [1.5, 3.0, 2.0] }", "Some { val = 3.0 }")
        same("seq::min_float { xs = [1.5, 3.0, 0.5] }", "Some { val = 0.5 }")
        same("seq::max_float { xs = [] }", "None")
    }

    @Test fun `ends of a seq`() {
        same("seq::first { xs = [4, 5] }", "Some { val = 4 }")
        same("seq::last { xs = [4, 5] }", "Some { val = 5 }")
    }

    @Test fun `product, a non-summing fold and conversions from other collections`() {
        same("seq::product { xs = [2, 3, 4] }", "24")
        same("seq::fold { xs = [1, 2, 3], init = { n = 0, last = 0 }, f = { acc, x } -> { n = acc.n + 1, last = x } }", "{ n = 3, last = 3 }")
        same("seq::from_deque { d = deque::from_seq { xs = [1, 2] } }", "[1, 2]")
        same("seq::sort { xs = seq::from_set { s = set::from_seq { xs = [2, 1, 2] } } }", "[1, 2]")
        same("seq::from_sorted_set { s = sorted_set::from_seq { xs = [3, 1, 2] } }", "[1, 2, 3]")
        same("seq::from_map { m = map::insert { m = map::empty {}, k = 1, v = \"a\" } }", "[{ k = 1, v = \"a\" }]")
        same("seq::from_sorted_map { m = seq::to_sorted_map { xs = [{ k = 2, v = 0 }, { k = 1, v = 9 }] } }", "[{ k = 1, v = 9 }, { k = 2, v = 0 }]")
        same("map::get { m = seq::to_map { xs = [{ k = \"a\", v = 1 }, { k = \"a\", v = 2 }] }, k = \"a\" }", "Some { val = 2 }")
    }
}
