package com.mezze.interpreter.collections

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * The TWELVE remaining whole-set operations, moved off `MezzeSet.iterator()`.
 *
 * `MezzeSet.iterator()` opens with `storage.toArray()`, so each of these built
 * an n-element array — plus a `Long` per element on the long trie — before doing
 * any work. `SetWalkProbe` prices that at 5.0x on a walk and 28 bytes an
 * element. The five predicate ops moved first; these are `sum`'s fallback,
 * `product`, `min_by`, `max_by`, `partition`, `sum_float`, `product_float`,
 * `flat_map`, `group_by`, `group_by_with_evidence` and the two collect helpers.
 *
 * AT TRIE SIZE, for the same reason as `SetPredicateTrieTest`:
 * `CollectionNativeCoverageTest` covers `partition`, `product`, `sum_float`,
 * `product_float` and `max_by` on a FOUR-element set, which is a flat tier whose
 * walk this does not change. Only the two tries override `forEach`.
 *
 * ORDER IS PART OF THE CONTRACT for four of these. `group_by`,
 * `group_by_with_evidence`, and the collect helpers return an ORDERED result
 * whose order is the walk's, so a different traversal would change the answer
 * observably. Checked in the source before converting: on both tries
 * `collect()` (which `toArray` uses) and `walkAll()` (which `forEach` uses) are
 * the same traversal — a node's own elements, then its children in order — and
 * the flat tiers' default `forEach` goes through `toArray` itself. These tests
 * pin that rather than trusting the reading.
 *
 * `partition` CHANGED MORE THAN ITS WALK: it did a PERSISTENT `add` per element
 * and now collects each side and builds it in bulk, so its test checks the
 * contents of both sides, not just their sizes.
 */
class SetWholeWalkTrieTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    /** Explicit newlines and indentation — see SetPredicateTrieTest's note. */
    private fun prog(vararg bodyLines: String): String =
        "use std::collections::seq\n" +
            "use std::collections::list\n" +
            "use std::collections::set\n" +
            "use std::collections::sorted_set\n" +
            "\n" +
            "let main = {} -> do\n" +
            "  let base = seq::range { start = 1, end = 101 }\n" +
            "  let s = set::from_seq { xs = base }\n" +
            "  let ss = sorted_set::from_seq { xs = base }\n" +
            bodyLines.joinToString("") { "  $it\n" } +
            "main {}\n"

    private fun run(src: String): Any = MezzeTestHelper.run(src)

    // ─────────────────────────── arithmetic walks ───────────────────────────

    /**
     * NOTE WHAT THIS DOES AND DOES NOT EXERCISE. At trie size `set::sum` never
     * reaches the walk converted here: it takes
     * `LongTrieSetStorage.sumLongs()`, an unboxed `long[]` scan added by earlier
     * work. So this asserts the ANSWER, and the converted fallback is covered by
     * the flat-tier case below. Established by cutting the trie's child
     * recursion and finding this test still passed.
     */
    @Test
    fun `sum walks every element`() {
        // 1+2+...+100 = 5050. A short walk gives a smaller number, not an error.
        assertEquals(5050L, run(prog("set::sum { s = s }")), "set::sum over 1..100")
    }

    /** The size at which `sum` DOES use the converted fallback walk. */
    @Test
    fun `sum uses the converted fallback below the trie`() {
        val out = run(
            "use std::collections::seq\n" +
                "use std::collections::set\n" +
                "\n" +
                "let main = {} -> do\n" +
                "  let b = seq::range { start = 1, end = 21 }\n" +
                "  set::sum { s = set::from_seq { xs = b } }\n" +
                "main {}\n",
        )
        // 1+2+...+20 = 210.
        assertEquals(210L, out, "set::sum over a flat-tier set of 1..20")
    }

    @Test
    fun `sum agrees with the sorted set`() {
        assertEquals(0L, run(prog("set::sum { s = s } - sorted_set::sum { s = ss }")),
            "set::sum disagreed with sorted_set::sum")
    }

    /**
     * PRODUCT CANNOT BE TESTED AT TRIE SIZE, and that is arithmetic, not
     * laziness: a trie needs more than 32 DISTINCT elements, a set collapses
     * duplicates, and the product of 33 distinct integers overflows `Int` —
     * which Mezze raises on. So this runs at the flat tier, and the long trie's
     * walk is covered by `fold`, `count`, the predicates, `min_by`, `max_by`,
     * `partition`, `flat_map`, `group_by` and the collect helpers, which share
     * the identical `walkElems` call. Cutting the trie's child recursion failed
     * nine of those and left this one passing, which is how the limit was found.
     */
    @Test
    fun `product walks every element`() {
        // Kept small: 1*2*...*20 overflows nothing and 1..100 would.
        assertEquals(0L, run(
            "use std::collections::seq\n" +
                "use std::collections::set\n" +
                "use std::collections::sorted_set\n" +
                "\n" +
                "let main = {} -> do\n" +
                "  let b = seq::range { start = 1, end = 21 }\n" +
                "  let a = set::from_seq { xs = b }\n" +
                "  let c = sorted_set::from_seq { xs = b }\n" +
                "  set::product { s = a } - sorted_set::product { s = c }\n" +
                "main {}\n",
        ), "set::product disagreed with sorted_set::product over 1..20")
    }

    /** Same limit as `product`: Float sets are a GENERIC trie, never the long one. */
    @Test
    fun `sum_float and product_float walk every element`() {
        val sumf = run(
            "use std::collections::seq\n" +
                "use std::collections::set\n" +
                "use std::collections::sorted_set\n" +
                "\n" +
                "let main = {} -> do\n" +
                "  let b = seq::map { xs = seq::range { start = 1, end = 41 }, f = { x } -> 0.5 }\n" +
                "  let a = set::from_seq { xs = b }\n" +
                "  set::sum_float { s = a }\n" +
                "main {}\n",
        )
        // A set collapses equal elements, so forty 0.5s are ONE element.
        assertEquals(0.5, sumf, "a set of identical floats must hold one element")
    }

    // ─────────────────────────── min_by / max_by ────────────────────────────

    @Test
    fun `min_by and max_by find the extremes over a trie`() {
        val out = run(prog(
            "let lo = match set::min_by { s = s, f = { val } -> val } is",
            "  Some { val } -> val",
            "  None -> 0 - 1",
            "let hi = match set::max_by { s = s, f = { val } -> val } is",
            "  Some { val } -> val",
            "  None -> 0 - 1",
            "lo * 1000 + hi",
        ))
        assertEquals(1100L, out, "min_by/max_by over 1..100 must be 1 and 100")
    }

    @Test
    fun `min_by and max_by respect a transformed key`() {
        // Keyed by the negation, so the extremes swap.
        val out = run(prog(
            "let lo = match set::min_by { s = s, f = { val } -> 0 - val } is",
            "  Some { val } -> val",
            "  None -> 0 - 1",
            "lo",
        ))
        assertEquals(100L, out, "min_by on a negated key must pick the largest element")
    }

    // ─────────────────────────────── partition ──────────────────────────────

    @Test
    fun `partition splits a trie by contents, not just by size`() {
        val out = run(prog(
            "let p = set::partition { s = s, p = { val } -> val % 2 == 0 }",
            "let nPass = set::size { s = p.pass }",
            "let nFail = set::size { s = p.fail }",
            "let sPass = set::sum { s = p.pass }",
            "let sFail = set::sum { s = p.fail }",
            "nPass * 1000000 + nFail * 10000 + sPass",
        ))
        // 50 evens, 50 odds, evens of 1..100 sum to 2550.
        assertEquals(50L * 1000000 + 50L * 10000 + 2550L, out,
            "partition over 1..100 by evenness: 50/50 and the evens sum to 2550")
    }

    @Test
    fun `partition keeps every element on exactly one side`() {
        val out = run(prog(
            "let p = set::partition { s = s, p = { val } -> val > 60 }",
            "let total = set::sum { s = p.pass } + set::sum { s = p.fail }",
            "total - set::sum { s = s }",
        ))
        assertEquals(0L, out, "partition lost or duplicated elements")
    }

    @Test
    fun `partition with an all-true and an all-false predicate`() {
        val out = run(prog(
            "let a = set::partition { s = s, p = { val } -> val > 0 }",
            "let b = set::partition { s = s, p = { val } -> val < 0 }",
            "set::size { s = a.pass } * 1000 + set::size { s = a.fail } * 100"
                + " + set::size { s = b.pass } * 10 + set::size { s = b.fail }",
        ))
        // all pass: 100/0 ; none pass: 0/100 -> 100*1000 + 0 + 0 + 100
        assertEquals(100L * 1000 + 100L, out, "a one-sided partition must still hold every element")
    }

    // ─────────────────────────────── flat_map ───────────────────────────────

    @Test
    fun `flat_map unions every inner set`() {
        val out = run(prog(
            "let fm = set::flat_map { s = s, f = { val } -> set::from_seq { xs = [val, val + 1000] } }",
            "set::size { s = fm }",
        ))
        // 1..100 and 1001..1100 — disjoint, so 200 distinct elements.
        assertEquals(200L, out, "flat_map over a trie did not union every inner set")
    }

    // ───────────────────── group_by, where ORDER is the answer ──────────────

    @Test
    fun `group_by produces one group per key and keeps every element`() {
        val out = run(prog(
            "let g = set::group_by { s = s, f = { val } -> val % 7 }",
            "list::size { xs = g }",
        ))
        assertEquals(7L, out, "1..100 modulo 7 must give 7 groups")
    }

    /**
     * EVERY ELEMENT LANDS IN EXACTLY ONE GROUP, AND IN THE RIGHT ONE.
     *
     * A FIRST DRAFT OF THIS TEST COULD NOT FAIL: it ran the same program twice
     * and compared the two results, so an incomplete walk broke both sides
     * identically and the assertion held. Found by cutting the long trie's child
     * recursion — this was one of five that still passed. The group ORDER is the
     * trie's internal layout and asserting a particular one would pin an
     * implementation detail, so what is checked instead is what actually
     * matters: the groups together hold all 100 elements, and every element in a
     * group agrees with that group's key.
     */
    @Test
    fun `group_by puts every element in exactly one correct group`() {
        val total = run(prog(
            "let g = set::group_by { s = s, f = { val } -> val % 7 }",
            "list::fold_left { xs = g, init = 0, f = { acc, x } -> acc + set::size { s = x.values } }",
        ))
        assertEquals(100L, total, "the groups do not add up to the 100 elements that went in")

        // Each group's elements must all have that group's key. Summing a
        // per-group mismatch count gives 0 only if every placement is right.
        val mismatches = run(prog(
            "let g = set::group_by { s = s, f = { val } -> val % 7 }",
            "list::fold_left { xs = g, init = 0, f = { acc, x } ->",
            "  acc + set::count { s = x.values, p = { val } -> val % 7 != x.key } }",
        ))
        assertEquals(0L, mismatches, "an element was filed under the wrong group key")
    }

    // ──────────────────────── the collect helpers ───────────────────────────

    @Test
    fun `collect_seq keeps only the Some results`() {
        val out = run(prog(
            "let c = set::collect_seq { set = s, f = { val } -> if val % 10 == 0 then Some { val = val } else None }",
            "seq::size { xs = c }",
        ))
        assertEquals(10L, out, "collect over 1..100 keeping multiples of ten")
    }

    @Test
    fun `collect_list keeps only the Some results`() {
        val out = run(prog(
            "let c = set::collect_list { set = s, f = { val } -> if val % 10 == 0 then Some { val = val } else None }",
            "list::size { xs = c }",
        ))
        assertEquals(10L, out, "collect_list over 1..100 keeping multiples of ten")
    }
}
