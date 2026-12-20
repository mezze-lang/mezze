package com.mezze.interpreter.stdlib

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * The sorted-map operations that since 2026-12-19 build their result in one go
 * (`MezzeSortedMap.ofSorted` when the order is already known, `fromUnsorted` otherwise)
 * instead of a binary-searched insert per entry, and `equals`, which now walks both maps
 * position by position first.
 *
 * Every check is a value computed in Kotlin: the keys in order (read back through
 * `sorted_map::keys`), the sum of the values, the size, and single lookups. Inputs are
 * UNSORTED and repeat keys, `map_keys` maps two keys to one, `invert` meets repeated values.
 */
class SortedMapBulkTest {
    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun run(body: String): Any = MezzeTestHelper.run("""
        use std::collections::seq
        use std::collections::list
        use std::collections::sorted_map
        use std::collections::map
        use std::option
        let digest = { m } -> do
          let ks = sorted_map::keys { m = m }
          let order = list::fold_left { xs = ks, init = 0, f = { acc, x } -> acc * 31 % 1000000007 + x }
          order * 1000 + sorted_map::size { m = m }
        let main = {} -> do
          let raw = seq::map { xs = seq::range { start = 0, end = 300 }, f = { x } -> { k = (x * 37) % 101, v = x } }
          let m = sorted_map::from_list { xs = list::from_seq { xs = raw } }
          $body
        main {}
    """.trimIndent())

    // from_list over raw: key (x*37)%101 for x in 0..299; the LAST x for each key wins.
    private val raw = (0 until 300).map { (it * 37) % 101 to it }
    private val built = sortedMapOf<Int, Int>().apply { raw.forEach { (k, v) -> put(k, v) } }
    private fun digest(keys: List<Int>) = keys.fold(0L) { acc, x -> acc * 31 % 1_000_000_007 + x } * 1000 + keys.size

    @Test
    fun `from_list sorts unsorted input and keeps the last value of a repeated key`() {
        assertEquals(digest(built.keys.toList()), run("digest { m = m }"))
        assertEquals(built.values.sumOf { it.toLong() }, run("sorted_map::sum_values { m = m }"))
    }

    @Test
    fun `filter_values keeps the matching entries in order`() {
        val kept = built.filterValues { it % 3 == 0 }
        assertEquals(digest(kept.keys.toList()), run("digest { m = sorted_map::filter_values { m = m, p = { val } -> val % 3 == 0 } }"))
    }

    @Test
    fun `filter_keys keeps the matching entries in order`() {
        val kept = built.filterKeys { it % 4 == 1 }
        assertEquals(digest(kept.keys.toList()), run("digest { m = sorted_map::filter_keys { m = m, p = { val } -> val % 4 == 1 } }"))
    }

    @Test
    fun `filter keeps the matching entries in order`() {
        val kept = built.filter { (k, v) -> k + v > 200 }
        assertEquals(digest(kept.keys.toList()), run("digest { m = sorted_map::filter { m = m, p = { k, v } -> k + v > 200 } }"))
    }

    @Test
    fun `map_values keeps the keys and maps every value`() {
        assertEquals(built.values.sumOf { it * 2L + 1 }, run("sorted_map::sum_values { m = sorted_map::map_values { m = m, f = { val } -> val * 2 + 1 } }"))
        assertEquals(digest(built.keys.toList()), run("digest { m = sorted_map::map_values { m = m, f = { val } -> val * 2 + 1 } }"))
    }

    @Test
    fun `map_keys sorts the new keys and a collision keeps the later value`() {
        // Keys in ascending order map to k / 3, so 0,1,2 -> 0 etc.: the LATER (larger) source key's value wins.
        val mapped = sortedMapOf<Int, Int>().apply { built.forEach { (k, v) -> put(k / 3, v) } }
        assertEquals(digest(mapped.keys.toList()), run("digest { m = sorted_map::map_keys { m = m, f = { val } -> val / 3 } }"))
        assertEquals(mapped.values.sumOf { it.toLong() }, run("sorted_map::sum_values { m = sorted_map::map_keys { m = m, f = { val } -> val / 3 } }"))
    }

    @Test
    fun `invert keeps one key per value`() {
        val inv = sortedMapOf<Int, Int>().apply { built.forEach { (k, v) -> put(v % 50, k) } }
        assertEquals(digest(inv.keys.toList()), run("digest { m = sorted_map::invert { m = sorted_map::map_values { m = m, f = { val } -> val % 50 } } }"))
        assertEquals(inv.values.sumOf { it.toLong() }, run("sorted_map::sum_values { m = sorted_map::invert { m = sorted_map::map_values { m = m, f = { val } -> val % 50 } } }"))
    }

    @Test
    fun `equals is true for the same contents and false otherwise`() {
        assertEquals(1L, run("if sorted_map::equals { m1 = m, m2 = sorted_map::map_values { m = m, f = { val } -> val } } then 1 else 0"))
        assertEquals(0L, run("if sorted_map::equals { m1 = m, m2 = sorted_map::map_values { m = m, f = { val } -> val + 1 } } then 1 else 0"))
        assertEquals(0L, run("if sorted_map::equals { m1 = m, m2 = sorted_map::insert { m = sorted_map::filter_keys { m = m, p = { val } -> val != 5 }, k = 500, v = 0 } } then 1 else 0"))
    }

    @Test
    fun `to_map keeps every entry`() {
        assertEquals(built.values.sumOf { it.toLong() } + built.size * 1_000_000_000L,
            run("map::sum_values { m = sorted_map::to_map { m = m } } + map::size { m = sorted_map::to_map { m = m } } * 1000000000"))
    }
}
