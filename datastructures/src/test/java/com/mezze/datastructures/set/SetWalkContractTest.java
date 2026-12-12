package com.mezze.datastructures.set;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The walk contract `SetNatives` now depends on, asserted per storage tier.
 *
 * <p>WHY THIS EXISTS. `set::any`, `all`, `none`, `find`, `count`, `fold` and
 * `for_each` used to walk `MezzeSet.iterator()`, which opens with
 * `storage.toArray()` — materialising the whole set, array plus a `Long` per
 * element, before testing anything. They walk {@link MezzeSet#walkElems} and
 * {@link MezzeSet#walkElemsUntil} now. `SetWalkProbe` measures what that is
 * worth; this asserts that the walks actually behave as those rewrites assume.
 *
 * <p>EARLY EXIT IS TESTED BY COUNTING, WHICH IS THE ONLY DETERMINISTIC WAY.
 * From guest code a set's iteration order is the trie's, not insertion order, so
 * "it stopped at the first match" cannot be arranged by choosing elements — and
 * a timing assertion in a test suite is worthless. Here the predicate counts its
 * own invocations, so "visited exactly one element" is a hard fact. Without this
 * an `any` written as a full walk would pass every semantic test there is.
 *
 * <p>The tiers matter because only the two TRIES override `forEach` and
 * `forEachUntil`; the flat tiers inherit a default that goes through
 * `toArray()`. Both must obey the same contract, or a set changes behaviour with
 * its size. `MezzeSet.fromElements` sends 32 or fewer through incremental adds
 * (flat), and more to the long trie or the generic one by element type.
 */
class SetWalkContractTest {

    private static MezzeSet<Object> longs(int n) {
        Object[] e = new Object[n];
        for (int i = 0; i < n; i++) e[i] = (long) i;
        return MezzeSet.fromElements(e, n);
    }

    private static MezzeSet<Object> strings(int n) {
        Object[] e = new Object[n];
        for (int i = 0; i < n; i++) e[i] = "e" + i;
        return MezzeSet.fromElements(e, n);
    }

    // ───────────────────────── walkElems visits everything once ─────────────

    private static void assertVisitsEachExactlyOnce(MezzeSet<Object> s, String label) {
        List<Object> seen = new ArrayList<>();
        s.walkElems(seen::add);
        assertEquals(s.size(), seen.size(),
                label + ": walkElems visited " + seen.size() + " of " + s.size());
        assertEquals(new HashSet<>(seen).size(), seen.size(),
                label + ": walkElems visited an element twice");
        for (Object e : seen) {
            assertTrue(s.contains(e), label + ": walkElems produced an element not in the set");
        }
    }

    @Test
    void walkElemsVisitsEachElementOnceAtEveryTier() {
        assertVisitsEachExactlyOnce(longs(0), "empty");
        assertVisitsEachExactlyOnce(longs(1), "single");
        assertVisitsEachExactlyOnce(longs(5), "flat");
        assertVisitsEachExactlyOnce(longs(32), "flat at the bulk floor");
        assertVisitsEachExactlyOnce(longs(33), "long trie, just over");
        assertVisitsEachExactlyOnce(longs(1000), "long trie, deep");
        assertVisitsEachExactlyOnce(strings(40), "generic trie");
    }

    /** The tier assumptions above are assumptions until something checks them. */
    @Test
    void theSizesReachTheTiersThisTestClaims() {
        assertInstanceOf(LongTrieSetStorage.class, longs(33).storage(),
                "33 longs is no longer the long trie — the tier coverage here is stale");
        assertInstanceOf(TrieSetStorage.class, strings(40).storage(),
                "40 strings is no longer the generic trie");
    }

    // ───────────────────────── walkElemsUntil stops ──────────────────────────

    /**
     * STOPPING IS THE WHOLE POINT, so it is counted. A predicate that refuses
     * the very first element it sees must leave the walk having called it once.
     */
    private static void assertStopsImmediately(MezzeSet<Object> s, String label) {
        int[] calls = {0};
        boolean ranToEnd = s.walkElemsUntil(e -> {
            calls[0]++;
            return false;   // refuse the first element
        });
        assertFalse(ranToEnd, label + ": walkElemsUntil claimed it ran to the end after stopping");
        assertEquals(1, calls[0],
                label + ": the predicate was called " + calls[0]
                        + " times after refusing the first element — the walk did not stop");
    }

    @Test
    void walkElemsUntilStopsAtTheFirstRefusalAtEveryTier() {
        assertStopsImmediately(longs(1), "single");
        assertStopsImmediately(longs(5), "flat");
        assertStopsImmediately(longs(33), "long trie, just over");
        assertStopsImmediately(longs(1000), "long trie, deep");
        assertStopsImmediately(strings(40), "generic trie");
    }

    /** Stopping PART WAY, not only on the first element — the `find` case. */
    @Test
    void walkElemsUntilStopsPartWayThrough() {
        MezzeSet<Object> s = longs(1000);
        int[] calls = {0};
        boolean ranToEnd = s.walkElemsUntil(e -> {
            calls[0]++;
            return calls[0] < 10;   // refuse the tenth
        });
        assertFalse(ranToEnd, "walkElemsUntil claimed it ran to the end");
        assertEquals(10, calls[0],
                "the predicate was called " + calls[0] + " times, not 10 — it did not stop on refusal");
    }

    /** And it must report TRUE, having visited everything, when never refused. */
    @Test
    void walkElemsUntilRunsToTheEndWhenNeverRefused() {
        for (MezzeSet<Object> s : List.of(longs(5), longs(33), longs(1000), strings(40))) {
            Set<Object> seen = new HashSet<>();
            boolean ranToEnd = s.walkElemsUntil(e -> { seen.add(e); return true; });
            assertTrue(ranToEnd, "walkElemsUntil reported a stop it was never asked for");
            assertEquals(s.size(), seen.size(),
                    "walkElemsUntil visited " + seen.size() + " of " + s.size());
        }
    }

    /** An empty set: nothing is visited and the walk ran to its (immediate) end. */
    @Test
    void anEmptySetVisitsNothingAndRunsToTheEnd() {
        MezzeSet<Object> s = longs(0);
        int[] calls = {0};
        assertTrue(s.walkElemsUntil(e -> { calls[0]++; return true; }),
                "an empty set reported a stop");
        assertEquals(0, calls[0], "an empty set called the predicate");
    }
}
