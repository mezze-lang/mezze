package com.mezze.datastructures.map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/**
 * {@link MapStorage#sumLongValues()} against the walk it replaced, per tier.
 *
 * <p>THE ORACLE IS THE OLD IMPLEMENTATION. `MapNatives.sumValues` used to be a
 * {@code forEach} with a {@code long[1]} accumulator; that is reproduced here as
 * {@link #viaForEach} and every case asserts the new walk agrees with it. A perf
 * rewrite that returns a different number is the only way this change can be
 * wrong, and comparing against the code that was replaced is the most direct
 * statement of that. The expected total is asserted too, so a pair of walks that
 * are wrong in the SAME way cannot both pass.
 *
 * <p>WHY THIS LIVES IN JAVA AND NOT BESIDE THE GUEST TESTS.
 * `MapSumValuesTierTest` covers the tiers a Mezze program can reach, and two of
 * the overridden ones it cannot:
 *
 * <ul>
 *   <li>{@link LongKeyMapStorage} — {@link MezzeMap#fromEntries} sends anything
 *       past the flat tier straight to a trie builder, and
 *       {@code SmallFlatMapStorage.put} promotes to the long-keyed TRIE, so the
 *       only non-trie-internal constructor is {@link MezzeMap#ofLongKeys},
 *       whose only caller in the repository is a test. {@code MapWithValuesTest}
 *       says the same of it for {@code mapValues}.
 *   <li>a {@code Collision} node inside {@link TrieMapStorage} — reached only by
 *       two distinct keys with the SAME {@code hashCode()}, which guest code
 *       cannot arrange on purpose. {@code "Aa"} and {@code "BB"} both hash to
 *       2112.
 * </ul>
 *
 * <p>An untested override is the whole risk of this change: four walks, one
 * answer, and a wrong one returns a plausible number rather than failing.
 */
class MapStorageSumValuesTest {

    /** The implementation `sumLongValues` replaced, kept as the oracle. */
    private static long viaForEach(MapStorage storage) {
        long[] total = {0L};
        storage.forEach((k, v) -> {
            if (v instanceof Long l) total[0] += l;
            else if (v instanceof Integer n) total[0] += n;
        });
        return total[0];
    }

    private static void assertSums(MapStorage storage, long expected, String label) {
        assertEquals(expected, viaForEach(storage),
                label + ": the ORACLE itself disagreed — the fixture is wrong, not the walk");
        assertEquals(expected, storage.sumLongValues(),
                label + ": sumLongValues disagreed with the forEach walk it replaced");
    }

    private static MezzeMap<Object, Object> longKeyed(int n) {
        Object[] keys = new Object[n];
        Object[] values = new Object[n];
        for (int i = 0; i < n; i++) {
            keys[i] = (long) i;
            values[i] = (long) (i * 3 - 1);
        }
        return MezzeMap.fromEntries(keys, values, n);
    }

    /** sum of i*3-1 for i in [0,n). */
    private static long expectedFor(int n) {
        long total = 0;
        for (int i = 0; i < n; i++) total += (long) i * 3 - 1;
        return total;
    }

    @Test
    void theEmptyStorageSumsToZero() {
        assertSums(EmptyMapStorage.INSTANCE, 0L, "EmptyMapStorage");
    }

    @Test
    void theFlatTiersSum() {
        for (int n : new int[] {1, 2, 5, 8}) {
            MezzeMap<Object, Object> m = longKeyed(n);
            assertSums(m.storage(), expectedFor(n), "flat tier n=" + n);
        }
    }

    /**
     * THE TIER NO GUEST PROGRAM REACHES. Keys are kept sorted and unboxed; the
     * values stay parallel to them, which is what the override walks.
     */
    @Test
    void theUnboxedLongKeyStorageSums() {
        MezzeMap<Long, Object> m = MezzeMap.ofLongKeys(
                new long[] {5L, 1L, 3L, 9L}, new Object[] {50L, 10L, 30L, 90L});
        MapStorage s = m.storage();
        assertInstanceOf(LongKeyMapStorage.class, s,
                "ofLongKeys stopped producing LongKeyMapStorage — this test no longer covers that tier");
        assertSums(s, 180L, "LongKeyMapStorage");
    }

    /** The long-keyed trie, at sizes that force several node levels. */
    @Test
    void theLongTrieSums() {
        for (int n : new int[] {9, 33, 100, 1000, 5000}) {
            MezzeMap<Object, Object> m = longKeyed(n);
            MapStorage s = m.storage();
            assertInstanceOf(LongTrieMapStorage.class, s, "n=" + n + " is not the long trie");
            assertSums(s, expectedFor(n), "LongTrieMapStorage n=" + n);
        }
    }

    /** The generic trie: non-Long keys, so the keys are already boxed. */
    @Test
    void theGenericTrieSums() {
        int n = 40;
        Object[] keys = new Object[n];
        Object[] values = new Object[n];
        long expected = 0;
        for (int i = 0; i < n; i++) {
            keys[i] = "key" + i;
            values[i] = (long) (i * 3 - 1);
            expected += (long) i * 3 - 1;
        }
        MezzeMap<Object, Object> m = MezzeMap.fromEntries(keys, values, n);
        MapStorage s = m.storage();
        assertInstanceOf(TrieMapStorage.class, s, "string keys did not reach the generic trie");
        assertSums(s, expected, "TrieMapStorage");
    }

    /**
     * A COLLISION NODE, which is a separate branch of the generic trie's walk
     * and the one a recursive value sum is most likely to drop or double-count.
     * {@code "Aa"} and {@code "BB"} share a {@code hashCode} of 2112, and the
     * storage hashes by {@code hashCode()}.
     */
    @Test
    void theGenericTrieSumsACollisionBucket() {
        assertEquals("Aa".hashCode(), "BB".hashCode(),
                "the colliding-key fixture no longer collides");

        int pad = 20;
        Object[] keys = new Object[pad + 2];
        Object[] values = new Object[pad + 2];
        long expected = 0;
        for (int i = 0; i < pad; i++) {
            keys[i] = "pad" + i;
            values[i] = (long) (i + 1);
            expected += i + 1;
        }
        keys[pad] = "Aa";
        values[pad] = 1000L;
        keys[pad + 1] = "BB";
        values[pad + 1] = 2000L;
        expected += 3000L;

        MezzeMap<Object, Object> m = MezzeMap.fromEntries(keys, values, pad + 2);
        MapStorage s = m.storage();
        assertEquals(pad + 2, s.size(), "the colliding keys were treated as one entry");
        assertSums(s, expected, "TrieMapStorage with a collision bucket");
    }

    /**
     * Integer values as well as Long. The natives read both, and a tier that
     * handled only one would under-count rather than fail.
     */
    @Test
    void integerValuesCountToo() {
        int n = 50;
        Object[] keys = new Object[n];
        Object[] values = new Object[n];
        long expected = 0;
        for (int i = 0; i < n; i++) {
            keys[i] = (long) i;
            values[i] = (i % 2 == 0) ? (Object) Integer.valueOf(i) : (Object) Long.valueOf(i);
            expected += i;
        }
        MezzeMap<Object, Object> m = MezzeMap.fromEntries(keys, values, n);
        assertSums(m.storage(), expected, "mixed Integer/Long values");
    }

    /**
     * A NON-NUMERIC VALUE IS SKIPPED, not raised on — the behaviour the old
     * `forEach` sum had, preserved deliberately. `SortedMapNatives.sumValues`
     * THROWS on the same input, which is an inconsistency between two ops that
     * should agree; it is pinned here as it stands rather than changed, because
     * the declared type `{ m: Map 'k Int } -> Int` keeps non-numerics out and a
     * perf change is the wrong place to move a failure mode.
     */
    @Test
    void nonNumericValuesAreSkippedExactlyAsBefore() {
        Object[] keys = new Object[] {1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L};
        Object[] values = new Object[] {1L, "not a number", 3L, null, 5L, 6L, 7L, 8L, 9L, 10L};
        MezzeMap<Object, Object> m = MezzeMap.fromEntries(keys, values, 10);
        // 1+3+5+6+7+8+9+10 = 49; the String and the null contribute nothing.
        assertSums(m.storage(), 49L, "non-numeric values");
    }
}
