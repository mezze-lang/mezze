package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * Natives that walked a cons `List` by index — `get(i)` or `slice(i, end)` in a loop, each a walk from the head —
 * were quadratic (2026-12-23, found by the 40 s timeouts in bench/cases/listops, setops, nonemptylistops): at 20 000
 * elements `list::to_set` / `set::from_list` / the nonemptylist conversions cost 11 us an element (1.3 at 2 000),
 * `chunk` 17, `windows` 72. They now walk once. Each answer below is checked against the same function computed in
 * Kotlin, order included, and the last test is a size the quadratic versions cannot finish in its time limit.
 */
class ListSinglePassTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun run(src: String): Any = MezzeTestHelper.run(src.trimIndent() + "\n")

    private val M = 1_000_000_007L

    // Order-sensitive encodings, the same in Mezze and in Kotlin.
    private fun inner(ys: List<Int>) = ys.fold(0L) { acc, x -> (acc * 101 + x + 1) % M }
    private fun enc(xss: List<List<Int>>) = xss.fold(0L) { acc, x -> (acc * 1009 + inner(x) + 7) % M }

    private fun nested(call: String) = run("""
        use std::collections::list
        use std::collections::seq
        let inner = { ys } -> list::fold_left { xs = ys, init = 0, f = { acc, x } -> (acc * 101 + x + 1) % $M }
        let enc = { xss } -> list::fold_left { xs = xss, init = 0, f = { acc, x } -> (acc * 1009 + inner { ys = x } + 7) % $M }
        let xs = list::from_seq { xs = seq::range { start = 0, end = 10 } }
        enc { xss = $call }
    """)

    private val ten = (0 until 10).toList()

    @Test fun `chunk keeps a short last chunk`() =
        assertEquals(enc(ten.chunked(3)), nested("list::chunk { xs = xs, size = 3 }"))

    @Test fun `chunk larger than the list`() =
        assertEquals(enc(listOf(ten)), nested("list::chunk { xs = xs, size = 25 }"))

    @Test fun `chunks_exact drops the short last chunk`() =
        assertEquals(enc(ten.chunked(3).filter { it.size == 3 }), nested("list::chunks_exact { xs = xs, size = 3 }"))

    @Test fun `windows of four`() =
        assertEquals(enc(ten.windowed(4)), nested("list::windows { xs = xs, size = 4 }"))

    @Test fun `windows as long as the list`() =
        assertEquals(enc(listOf(ten)), nested("list::windows { xs = xs, size = 10 }"))

    @Test fun `sliding with a step smaller than the window`() =
        assertEquals(enc(ten.windowed(4, 2)), nested("list::sliding { xs = xs, size = 4, step = 2 }"))

    @Test fun `sliding with a step larger than the window`() =
        assertEquals(enc(ten.windowed(2, 3)), nested("list::sliding { xs = xs, size = 2, step = 3 }"))

    private fun flat(body: String) = run("""
        use std::collections::list
        use std::collections::seq
        use std::collections::set
        use std::collections::map
        use std::collections::nonemptylist
        use std::option
        let enc = { ys } -> list::fold_left { xs = ys, init = 0, f = { acc, x } -> (acc * 101 + x + 1) % $M }
        let xs = list::from_seq { xs = seq::map { xs = seq::range { start = 0, end = 12 }, f = { x } -> x % 7 } }
        $body
    """)

    private val twelve = (0 until 12).map { it % 7 }

    @Test fun `list to_set dedups`() =
        assertEquals(7L, flat("set::size { s = list::to_set { xs = xs } }"))

    @Test fun `set from_list contains every element`() =
        assertEquals(7L, flat("""
            let s = set::from_list { xs = xs }
            list::fold_left { xs = xs, init = 0, f = { acc, x } -> if set::contains { s = s, x = x } then acc + 1 else acc } - 5
        """))

    @Test fun `nonemptylist from_list keeps order`() =
        assertEquals(inner(twelve), flat("""
            match nonemptylist::from_list { xs = xs } is
              Some { val } -> enc { ys = nonemptylist::to_list { xs = val } }
              None -> 0
        """))

    @Test fun `nonemptylist from_head_tail keeps order`() =
        assertEquals(inner(listOf(9) + twelve), flat("enc { ys = nonemptylist::to_list { xs = nonemptylist::from_head_tail { head = 9, tail = xs } } }"))

    @Test fun `nonemptylist prepend_list puts the element last`() =
        assertEquals(inner(twelve + listOf(9)), flat("enc { ys = nonemptylist::to_list { xs = nonemptylist::prepend_list { xs = xs, y = 9 } } }"))

    @Test fun `nonemptylist append_list puts the list after`() =
        assertEquals(inner(listOf(9) + twelve), flat("""
            enc { ys = nonemptylist::to_list { xs = nonemptylist::append_list { xs = nonemptylist::singleton { x = 9 }, ys = xs } } }
        """))

    @Test fun `map from_list of records`() =
        assertEquals(7L, flat("map::size { m = map::from_list { xs = list::map { xs = xs, f = { x } -> { k = x, v = x * 2 } } } }"))

    // 200 000 elements, calling the natives themselves: a Mezze program reaches `to_set` through the
    // `_with_evidence` native when it carries the Eq/Hash dictionary, which was always linear, so a program-level
    // size test passed on the quadratic code too (checked). Each quadratic walk here is ~2e10 node steps; one pass
    // is milliseconds.
    @Test
    fun `200 000 elements convert in one pass`() {
        val n = 200_000
        val xs = com.mezze.datastructures.list.MezzeList.ofLongs(*LongArray(n) { it.toLong() })
        fun timed(what: String, expect: Int, f: () -> Int) {
            val t0 = System.nanoTime()
            val got = f()
            val ms = (System.nanoTime() - t0) / 1_000_000
            System.err.println("ListSinglePassTest 200k $what: $ms ms")
            assertEquals(expect, got, what)
            // One pass is single-digit milliseconds; each quadratic walk took seconds (to_set ~10 s).
            kotlin.test.assertTrue(ms < 2_000, "$what took $ms ms on 200 000 elements: a walk by index is back")
        }
        timed("set::from_list", n) { com.mezze.interpreter.nodes.builtin.collections.SetNatives.fromList(xs).size() }
        timed("chunk", n / 4) { com.mezze.interpreter.nodes.builtin.collections.ListNatives.chunk(xs, 4).size() }
        timed("chunks_exact", n / 4) { com.mezze.interpreter.nodes.builtin.collections.ListNatives.chunksExact(xs, 4).size() }
        timed("windows", n - 1) { com.mezze.interpreter.nodes.builtin.collections.ListNatives.windows(xs, 2).size() }
        timed("sliding", n / 2) { com.mezze.interpreter.nodes.builtin.collections.ListNatives.sliding(xs, 2, 2).size() }
        timed("nel from_head_tail", n + 1) {
            com.mezze.interpreter.nodes.builtin.collections.NonEmptyListNatives.fromHeadTail(-1L, xs).size() }
        timed("nel prepend_list", n + 1) {
            com.mezze.interpreter.nodes.builtin.collections.NonEmptyListNatives.prependList(xs, -1L).size() }
        timed("nel append_list", n + 1) {
            com.mezze.interpreter.nodes.builtin.collections.NonEmptyListNatives.appendList(
                com.mezze.interpreter.nodes.builtin.collections.NonEmptyListNatives.fromHeadTail(
                    -1L, com.mezze.datastructures.list.MezzeList.empty<Any>()), xs).size() }
    }
}
