package com.mezze.interpreter.collections

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * `map::sum_values` AT EVERY STORAGE TIER.
 *
 * `MapStorage.sumLongValues` is implemented once as a default and overridden in
 * `LongKeyMapStorage`, `LongTrieMapStorage` and `TrieMapStorage`, each walking
 * its own layout. Four implementations of one answer is four chances to drop a
 * node, double-count a collision bucket, or stop at the root — and a wrong one
 * returns a plausible NUMBER rather than failing, so only the answer catches it.
 *
 * `MapSumValuesTest` existed already and every map in it holds three or four
 * entries, which is `SmallFlatMapStorage` — the one tier that is NOT overridden.
 * So the tries, which is where every real map lives and where the whole point of
 * the change is, had no test at all.
 *
 * WHAT THE CHECK IS, AND WHY IT IS NOT A FOLD. The obvious independent answer is
 * `map::fold { init = 0, f = { acc, k, v } -> acc + v }`, and that is exactly the
 * shape `FoldToSumRewriter` rewrites INTO `map::sum_values` — so a test written
 * that way compares the function with itself and cannot fail. (`MapSumValuesTest`
 * has one, noted there.) The independent answer here is a `seq::fold` over the
 * SOURCE sequence the map was built from: a different container, a different
 * native, no rewrite that reaches it. A map fold with a non-zero `init` is used
 * as a second check, because the rewriter refuses those and it therefore stays a
 * real per-entry fold through the guest callback.
 *
 * WHICH TIER EACH SIZE ACTUALLY REACHES, established by deliberately breaking
 * the trie's child recursion and seeing which of these tests noticed — not by
 * reading `MAX_SIZE`, which is what I did first and got wrong.
 *
 * `SmallFlatMapStorage.MAX_SIZE` is 8 and `LongKeyMapStorage.MAX_SIZE` is 32, so
 * sizes 1 / 5 / 20 / 100 look like they should reach single, small-flat,
 * long-key and long-trie. They do not: **nothing reaches `LongKeyMapStorage`.**
 * `MezzeMap.fromEntries` goes straight from the flat tier to a trie builder, and
 * `SmallFlatMapStorage.put` promotes to `transitionToBestHash`, which is the
 * long-keyed TRIE. The only constructor of `LongKeyMapStorage` that is not a
 * trie-internal copy is `MezzeMap.ofLongKeys`, whose only caller in the
 * repository is a test. So n=20 here is a `LongTrieMapStorage`, confirmed by its
 * failing when the trie recursion was cut, and that tier's `sumLongValues`
 * override has no reachable guest path to test it — `MapStorageSumValuesTest` in
 * `datastructures` covers it directly in Java, which is the only way to.
 *
 * A non-Long key past the flat tier reaches the generic `TrieMapStorage`, whose
 * keys are already boxed and whose override therefore saves the consumer call
 * and the heap accumulator rather than a box. It passed the break above, which
 * is the evidence that it is a genuinely separate walk.
 */
class MapSumValuesTierTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun run(body: String): Any = MezzeTestHelper.run(
        """
        use std::collections::map
        use std::collections::seq
        use std::collections::iter
        use std::int

        ${body.trimIndent()}
        """.trimIndent(),
    )

    /**
     * Long keys at size [n]: the map's value sum minus a `seq::fold` over the
     * source. Zero, or the tier that [n] selects is summing wrongly.
     *
     * Values are deliberately NOT equal to the keys — `v = x * 3 - 1` — so a
     * walk that read the key column would land on a different number instead of
     * accidentally agreeing.
     */
    private fun assertTierAgrees(n: Int, label: String) {
        val out = run(
            """
            let main = {} -> do
              let base = seq::range { start = 0, end = $n }
              let pairs = seq::map { xs = base, f = { x } -> { k = x, v = x * 3 - 1 } }
              let m = map::from_iter { it = iter::from_seq { xs = pairs } }
              let expected = seq::fold { xs = pairs, init = 0, f = { acc, x } -> acc + x.v }
              map::sum_values { m = m } - expected
            main {}
            """,
        )
        assertEquals(0L, out, "$label (n=$n): map::sum_values disagreed with a seq::fold over the source")
    }

    @Test
    fun `a single entry sums`() = assertTierAgrees(1, "SingleEntryMapStorage")

    @Test
    fun `the small flat tier sums`() = assertTierAgrees(5, "SmallFlatMapStorage")

    @Test
    fun `a map just past the flat tier sums`() = assertTierAgrees(20, "LongTrieMapStorage (NOT LongKeyMapStorage)")

    /** Well past the flat tier — the tier a real Int-keyed map is in, and what the change is for. */
    @Test
    fun `the long trie tier sums`() = assertTierAgrees(100, "LongTrieMapStorage")

    /** Deep enough that the walk must descend several node levels, not just the root. */
    @Test
    fun `the long trie tier sums when it is deep`() = assertTierAgrees(1000, "LongTrieMapStorage deep")

    /**
     * NON-LONG KEYS reach `TrieMapStorage`, which has its own override. String
     * keys at a size past the flat tier.
     */
    @Test
    fun `the generic trie tier sums with string keys`() {
        val out = run(
            """
            let main = {} -> do
              let base = seq::range { start = 0, end = 40 }
              let pairs = seq::map {
                xs = base,
                f = { x } -> { k = "key$(int::to_str { n = x })", v = x * 3 - 1 },
              }
              let m = map::from_iter { it = iter::from_seq { xs = pairs } }
              let expected = seq::fold { xs = pairs, init = 0, f = { acc, x } -> acc + x.v }
              map::sum_values { m = m } - expected
            main {}
            """,
        )
        assertEquals(0L, out, "TrieMapStorage: string-keyed map::sum_values disagreed with the source fold")
    }

    /**
     * NEGATIVE AND ZERO VALUES across a trie, where an accumulator that was
     * reset per node, or started from the wrong place, shows up as a wrong
     * total rather than as a crash.
     */
    @Test
    fun `a trie of mixed-sign values sums`() {
        val out = run(
            """
            let main = {} -> do
              let base = seq::range { start = 0, end = 200 }
              let pairs = seq::map { xs = base, f = { x } -> { k = x, v = 100 - x } }
              let m = map::from_iter { it = iter::from_seq { xs = pairs } }
              let expected = seq::fold { xs = pairs, init = 0, f = { acc, x } -> acc + x.v }
              map::sum_values { m = m } - expected
            main {}
            """,
        )
        assertEquals(0L, out, "a trie holding negatives, zero and positives summed wrongly")
    }

    /**
     * AND AGAINST A REAL FOLD, not a rewritten one. `init = 1` is refused by
     * `FoldToSumRewriter`, so this one keeps its per-entry guest callback and is
     * an independent walk of the same map — the subtraction removes the 1.
     */
    @Test
    fun `the trie agrees with a fold the rewriter refuses`() {
        val out = run(
            """
            let main = {} -> do
              let base = seq::range { start = 0, end = 300 }
              let pairs = seq::map { xs = base, f = { x } -> { k = x, v = x * 3 - 1 } }
              let m = map::from_iter { it = iter::from_seq { xs = pairs } }
              let viaFold = map::fold { m = m, init = 1, f = { acc, k, v } -> acc + v }
              map::sum_values { m = m } - (viaFold - 1)
            main {}
            """,
        )
        assertEquals(0L, out, "map::sum_values disagreed with a genuine per-entry fold over the same trie")
    }

    /**
     * An empty map at the tier boundary behaviour: `sum_values` of a map every
     * entry was removed from. The storage may or may not demote, and either way
     * the answer is zero.
     */
    @Test
    fun `a trie emptied by removals sums to zero`() {
        val out = run(
            """
            let main = {} -> do
              let base = seq::range { start = 0, end = 50 }
              let pairs = seq::map { xs = base, f = { x } -> { k = x, v = x + 1 } }
              let m = map::from_iter { it = iter::from_seq { xs = pairs } }
              let emptied = seq::fold { xs = base, init = m, f = { acc, x } -> map::remove { m = acc, k = x } }
              map::sum_values { m = emptied }
            main {}
            """,
        )
        assertEquals(0L, out, "a map with every entry removed did not sum to zero")
    }
}
