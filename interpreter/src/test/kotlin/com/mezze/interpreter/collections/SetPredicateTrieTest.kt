package com.mezze.interpreter.collections

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * `set::any`, `all`, `none`, `find`, `count`, `fold` and `for_each` AT TRIE SIZE.
 *
 * All seven were rewritten off `MezzeSet.iterator()` — which opens with
 * `storage.toArray()`, materialising the whole set before testing one element —
 * onto `MezzeSet.walkElems` / `walkElemsUntil`. `SetWalkProbe` prices that
 * (5.0x on a full walk; an early-exit `any` went from ~2 microseconds and
 * 5.6 MB a call to no measurable time and 28 bytes). This file is about the
 * ANSWERS still being right.
 *
 * WHY TRIE SIZE SPECIFICALLY. `CollectionNativeCoverageTest` already covers all
 * five predicates — on a FOUR-element set, which is a flat storage. Only the two
 * tries override `forEach`/`forEachUntil`; the flat tiers inherit a default that
 * still goes through `toArray()`. So the existing tests exercise the one tier the
 * rewrite does not change, exactly as `MapSumValuesTest` did for the map. The
 * sets here hold 100 elements, which `MezzeSet.fromElements` sends to
 * `LongTrieSetStorage` (its `BULK_FLOOR` is 32).
 *
 * THE ORACLE IS `sorted_set`. Its natives were not touched and its iterator
 * walks an `Object[]` in place with no copy, so for every predicate the two
 * modules must agree on the same elements. That is an independent answer rather
 * than a constant I could have computed wrongly in the same way twice — and
 * where a constant is still worth pinning, it is asserted too.
 *
 * WHAT THIS FILE DOES NOT GUARD, STATED PLAINLY. Every assertion here would
 * also pass against the OLD iterator-based natives, because those were correct
 * and merely slow. So these are regression guards for the rewrite, not proof of
 * it. Nothing at the guest level proves `set::any` SHORT-CIRCUITS: counting the
 * predicate's invocations from Mezze would need a mutable counter (`Mut` is an
 * escape hatch, not for this) or a state-threading handler, and a set's
 * iteration order cannot be arranged, so "it stopped at the first match" is not
 * expressible as an answer. The short-circuit property rests on two things
 * instead: `SetWalkContractTest` counts predicate invocations in Java and proves
 * `walkElemsUntil` stops at every tier — verified armed by making the long
 * trie's walk ignore the stop, which failed exactly those two tests and no
 * others — and each native is a single readable call to it. If someone later
 * rewrites one of these five onto the non-stopping `walkElems`, THESE TESTS WILL
 * NOT NOTICE. `SetWalkProbe` would.
 *
 * `find` USES A UNIQUE MATCH ON PURPOSE. A set iterates in its trie's order, so
 * "the first match" is not something a test can arrange; a predicate that only
 * one element satisfies makes the answer deterministic without assuming an
 * order. Early exit itself is counted deterministically in
 * `SetWalkContractTest`, in Java, where the walk can be instrumented.
 */
class SetPredicateTrieTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    /**
     * THE PROGRAM IS BUILT WITH EXPLICIT NEWLINES AND EXPLICIT INDENTATION, and
     * that is not stylistic. The first version of this file kept the three
     * `let`s in a multi-line `val` and interpolated it into a `trimIndent()`
     * template — Kotlin inserts the interpolated text verbatim, so its second
     * and third lines arrived at column 0, `trimIndent` then computed a common
     * indent of 0, and every test failed with "Do block must end with a result
     * expression, not the 'let base = ...' statement". Mezze's `do` block is
     * indentation-sensitive, so a test that assembles source by interpolation
     * has to control the indentation itself.
     */
    private fun prog(vararg bodyLines: String): String =
        "use std::collections::seq\n" +
            "use std::collections::set\n" +
            "use std::collections::sorted_set\n" +
            "\n" +
            "let main = {} -> do\n" +
            "  let base = seq::range { start = 0, end = 100 }\n" +
            "  let s = set::from_seq { xs = base }\n" +
            "  let ss = sorted_set::from_seq { xs = base }\n" +
            bodyLines.joinToString("") { "  $it\n" } +
            "main {}\n"

    /** Same shape, but with no collection built — for the empty-set case. */
    private fun bareProg(vararg bodyLines: String): String =
        "use std::collections::seq\n" +
            "use std::collections::set\n" +
            "use std::collections::sorted_set\n" +
            "\n" +
            "let main = {} -> do\n" +
            bodyLines.joinToString("") { "  $it\n" } +
            "main {}\n"

    private fun run(src: String): Any = MezzeTestHelper.run(src)

    /** The set's answer minus the sorted set's, for a predicate. Zero, or a bug. */
    private fun assertAgreesInt(op: String, pred: String, label: String) {
        val out = run(prog("set::$op { s = s, p = $pred } - sorted_set::$op { s = ss, p = $pred }"))
        assertEquals(0L, out, "$label: set::$op disagreed with sorted_set::$op on 100 elements")
    }

    private fun assertAgreesBool(op: String, pred: String, label: String) {
        val out = run(prog(
            "let a = set::$op { s = s, p = $pred }",
            "let b = sorted_set::$op { s = ss, p = $pred }",
            "if a == b then 1 else 0",
        ))
        assertEquals(1L, out, "$label: set::$op disagreed with sorted_set::$op on 100 elements")
    }

    @Test
    fun `any agrees with the sorted set, matching and not`() {
        assertAgreesBool("any", "{ val } -> val > 90", "a late match")
        assertAgreesBool("any", "{ val } -> val >= 0", "every element matches")
        assertAgreesBool("any", "{ val } -> val > 1000", "nothing matches")
    }

    @Test
    fun `all agrees with the sorted set, holding and failing`() {
        assertAgreesBool("all", "{ val } -> val >= 0", "all hold")
        assertAgreesBool("all", "{ val } -> val > 50", "most fail")
        assertAgreesBool("all", "{ val } -> val < 1000", "all hold, wide")
    }

    @Test
    fun `none agrees with the sorted set`() {
        assertAgreesBool("none", "{ val } -> val > 1000", "none match")
        assertAgreesBool("none", "{ val } -> val == 7", "one matches")
    }

    @Test
    fun `count agrees with the sorted set`() {
        assertAgreesInt("count", "{ val } -> val % 2 == 0", "evens")
        assertAgreesInt("count", "{ val } -> val >= 0", "all of them")
        assertAgreesInt("count", "{ val } -> val > 1000", "none of them")
    }

    /** And the absolute counts, so a pair of walks wrong the same way both fail. */
    @Test
    fun `count returns the actual number`() {
        assertEquals(50L, run(prog("set::count { s = s, p = { val } -> val % 2 == 0 }")),
            "50 of 0..99 are even")
        assertEquals(100L, run(prog("set::count { s = s, p = { val } -> val >= 0 }")),
            "a count of every element must equal the size — the walk is incomplete")
    }

    /** A UNIQUE match, so the answer does not depend on the trie's order. */
    @Test
    fun `find returns the only matching element`() {
        val out = run(prog(
            "match set::find { s = s, p = { val } -> val == 73 } is",
            "  Some { val } -> val",
            "  None -> 0 - 1",
        ))
        assertEquals(73L, out, "find did not return the single element satisfying the predicate")
    }

    @Test
    fun `find returns None when nothing matches`() {
        val out = run(prog(
            "match set::find { s = s, p = { val } -> val > 1000 } is",
            "  Some { val } -> val",
            "  None -> 0 - 1",
        ))
        assertEquals(-1L, out, "find invented a match")
    }

    /**
     * A REAL FOLD. `init = 1` is refused by `FoldToSumRewriter`, so the guest
     * callback stays in the loop — with `init = 0` and a bare add this lowers to
     * `set::sum` and would not exercise `SetNatives.fold` at all.
     */
    @Test
    fun `a fold the rewriter refuses still folds every element`() {
        val out = run(prog(
            "let viaSet = set::fold { s = s, init = 1, f = { acc, x } -> acc + x }",
            "let viaSorted = sorted_set::fold { s = ss, init = 1, f = { acc, x } -> acc + x }",
            "viaSet - viaSorted",
        ))
        assertEquals(0L, out, "set::fold disagreed with sorted_set::fold over the same 100 elements")
    }

    @Test
    fun `that fold returns the right total`() {
        // 0+1+...+99 = 4950, plus the init of 1.
        assertEquals(4951L,
            run(prog("set::fold { s = s, init = 1, f = { acc, x } -> acc + x }")),
            "a fold over 0..99 from init 1 must be 4951")
    }

    /** A compound body is also refused by the rewriter, and reads every element. */
    @Test
    fun `a compound fold body reads every element`() {
        val out = run(prog(
            "let viaSet = set::fold { s = s, init = 0, f = { acc, x } -> acc + x * x }",
            "let viaSorted = sorted_set::fold { s = ss, init = 0, f = { acc, x } -> acc + x * x }",
            "viaSet - viaSorted",
        ))
        assertEquals(0L, out, "a compound fold disagreed between the two set kinds")
    }

    /**
     * `for_each` returns nothing, so what is checked is that it runs over the
     * trie without disturbing the set — the walk-completeness assertion for the
     * non-stopping route is `count` above, which must equal the size.
     */
    @Test
    fun `for_each still reaches every element`() {
        val out = run(prog(
            "let n = set::count { s = s, p = { val } -> val >= 0 }",
            // The callback must return UNIT: `f: { val: 'a } -> {}`. Written
            // `-> val` it returns Int and the checker rejects the whole call
            // with "Field `s` expects Set 'a but got Set Int", which names the
            // wrong field — the mismatch is the callback's RESULT.
            "set::for_each { s = s, f = { val } -> {} }",
            "n",
        ))
        assertEquals(100L, out, "for_each disturbed the set or the count")
    }

    /** The empty set, where a stopping walk has nothing to stop on. */
    @Test
    fun `an empty set answers each predicate correctly`() {
        val out = run(bareProg(
            "let e = set::empty {}",
            "let anyHit = if set::any { s = e, p = { val } -> val >= 0 } then 1 else 0",
            "let allHold = if set::all { s = e, p = { val } -> val >= 0 } then 10 else 0",
            "let noneHit = if set::none { s = e, p = { val } -> val >= 0 } then 100 else 0",
            "let cnt = set::count { s = e, p = { val } -> val >= 0 }",
            "anyHit + allHold + noneHit + cnt",
        ))
        // any=False(0), all=True(10) vacuously, none=True(100), count=0.
        assertEquals(110L, out, "an empty set's predicates are wrong: expected any=F, all=T, none=T, count=0")
    }
}
