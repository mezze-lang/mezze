package com.mezze.datastructures.map;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link LongTrieMapStorage} keeps Int values unboxed, node by node.
 *
 * <p>A node whose values are all {@code java.lang.Long} holds them in a
 * {@code long[]}; any other node holds {@code Object[]}. Nothing outside the class
 * may be able to tell which: every observable — get, keys, values, forEach order,
 * size, sum — must be what an all-boxed trie gives. The risky places are the
 * TRANSITIONS (a node gaining its first non-Int value, losing its last one, being
 * split or collapsed), so most of this file drives values across that line, and the
 * differential tests mix value types on purpose.
 */
public class LongValuedTrieMapTest {

    private static MapStorage put(MapStorage s, long k, Object v) {
        return ((LongTrieMapStorage) s).putLong(k, v);
    }

    private static LongTrieMapStorage trie(MapStorage s) {
        return (LongTrieMapStorage) s;
    }

    @Test
    void anAllIntMapIsPrimitiveAndReadsBack() {
        MapStorage s = new LongTrieMapStorage();
        for (long i = 0; i < 5000; i++) s = put(s, i, i * 3);
        assertEquals(5000, s.size());
        for (long i = 0; i < 5000; i++) assertEquals(i * 3, s.get(i));
        assertNull(s.get(5000L));
        long[] vs = trie(s).valuesLongOrNull();
        assertNotNull(vs, "every value is an Int, so the primitive copy must exist");
        long[] ks = trie(s).keysLong();
        for (int i = 0; i < ks.length; i++) assertEquals(ks[i] * 3, vs[i], "keysLong and valuesLongOrNull must pair up");
        assertEquals(3L * (4999L * 5000L / 2), s.sumLongValues());
    }

    @Test
    void aNonIntValueMakesOnlyItsOwnAnswerBoxedAndComesBack() {
        MapStorage s = new LongTrieMapStorage();
        for (long i = 0; i < 2000; i++) s = put(s, i, i);
        MapStorage mixed = put(s, 777, "seven");
        assertEquals("seven", mixed.get(777L));
        assertEquals(776L, mixed.get(776L));
        assertEquals(2000, mixed.size());
        assertNull(trie(mixed).valuesLongOrNull(), "one String value: no primitive copy");
        // the map it was derived from is untouched
        assertEquals(777L, s.get(777L));
        assertNotNull(trie(s).valuesLongOrNull());
        // and writing an Int back restores the primitive form
        MapStorage back = put(mixed, 777, 777L);
        assertEquals(777L, back.get(777L));
        assertNotNull(trie(back).valuesLongOrNull());
        assertEquals(1999L * 2000L / 2, back.sumLongValues());
    }

    @Test
    void sumSkipsNonNumericValuesAsBefore() {
        MapStorage s = new LongTrieMapStorage();
        for (long i = 1; i <= 100; i++) s = put(s, i, i);
        s = put(s, 50, "x");
        assertEquals(5050L - 50L, s.sumLongValues());
    }

    @Test
    void removingDownToNothing() {
        MapStorage s = new LongTrieMapStorage();
        for (long i = 0; i < 300; i++) s = put(s, i, i + 1);
        for (long i = 0; i < 299; i++) {
            s = ((LongTrieMapStorage) s).removeLong(i);
            assertNull(s.get(i));
            assertEquals(300L, s.get(299L));
            assertEquals(299 - i, s.size());
        }
        s = s.remove(299L);
        assertEquals(0, s.size());
    }

    @Test
    void replacingAValueWithAnEqualIntKeepsTheStorage() {
        MapStorage s = new LongTrieMapStorage();
        for (long i = 0; i < 100; i++) s = put(s, i, i);
        // A DIFFERENT box holding the same number: the old identity test would not
        // have recognised it; the primitive comparison does.
        assertSame(s, put(s, 42, Long.valueOf(new String("42"))));
        assertNotSame(s, put(s, 42, 43L));
    }

    @Test
    void orderOfKeysValuesAndWalkAgree() {
        MapStorage s = new LongTrieMapStorage();
        Random r = new Random(7);
        for (int i = 0; i < 3000; i++) {
            long k = r.nextInt(100000);
            s = put(s, k, (i % 5 == 0) ? (Object) ("s" + k) : (Object) (k * 2));
        }
        Object[] ks = s.keys();
        Object[] vs = s.values();
        assertEquals(ks.length, vs.length);
        int[] at = {0};
        final Object[] fks = ks, fvs = vs;
        s.forEach((k, v) -> {
            assertEquals(fks[at[0]], k);
            assertEquals(fvs[at[0]], v);
            at[0]++;
        });
        assertEquals(ks.length, at[0]);
        long[] kl = trie(s).keysLong();
        for (int i = 0; i < kl.length; i++) assertEquals(ks[i], kl[i]);
        for (int i = 0; i < ks.length; i++) assertEquals(vs[i], s.get(ks[i]));
    }

    @Test
    void theBuilderGivesTheSameMapAsPuts() {
        var b = new LongTrieMapStorage.Builder();
        MapStorage s = new LongTrieMapStorage();
        Random r = new Random(11);
        for (int i = 0; i < 4000; i++) {
            long k = r.nextInt(50000);
            Object v = (i % 7 == 0) ? (Object) Double.valueOf(k) : (Object) Long.valueOf(k + 1);
            b.put(k, v);
            s = put(s, k, v);
        }
        MapStorage built = b.build();
        assertEquals(s.size(), built.size());
        assertArrayEquals(s.keys(), built.keys());
        assertArrayEquals(s.values(), built.values());
        assertEquals(s.sumLongValues(), built.sumLongValues());
    }

    @Test
    void anAllIntBuilderIsPrimitive() {
        var b = new LongTrieMapStorage.Builder();
        for (long i = 0; i < 1000; i++) b.put(i, i);
        assertNotNull(trie(b.build()).valuesLongOrNull());
    }

    @Test
    void withValuesReplacesInOrder() {
        MapStorage s = new LongTrieMapStorage();
        for (long i = 0; i < 500; i++) s = put(s, i, i);
        Object[] vs = s.values();
        Object[] strs = new Object[vs.length];
        for (int i = 0; i < vs.length; i++) strs[i] = "v" + vs[i];
        MapStorage asStrings = s.withValues(strs);
        for (long i = 0; i < 500; i++) assertEquals("v" + i, asStrings.get(i));
        Object[] doubled = new Object[vs.length];
        for (int i = 0; i < vs.length; i++) doubled[i] = ((Long) vs[i]) * 2;
        MapStorage ints = asStrings.withValues(doubled);
        for (long i = 0; i < 500; i++) assertEquals(i * 2, ints.get(i));
        assertNotNull(trie(ints).valuesLongOrNull());
        // the original is untouched
        assertEquals(7L, s.get(7L));
    }

    @Test
    void mergeOfAPrimitiveMapWithABoxedOne() {
        MapStorage a = new LongTrieMapStorage();
        MapStorage b = new LongTrieMapStorage();
        Map<Long, Object> want = new HashMap<>();
        for (long i = 0; i < 1500; i++) { a = put(a, i, i); want.put(i, i); }
        for (long i = 1000; i < 2500; i++) {
            Object v = (i % 3 == 0) ? (Object) ("b" + i) : (Object) Long.valueOf(-i);
            b = put(b, i, v); want.put(i, v);          // b wins on the overlap
        }
        MapStorage m = LongTrieMapStorage.mergeWith(trie(a), trie(b));
        assertEquals(want.size(), m.size());
        for (var e : want.entrySet()) assertEquals(e.getValue(), m.get(e.getKey()));
        // and the other way round, a wins
        MapStorage m2 = LongTrieMapStorage.mergeWith(trie(b), trie(a));
        assertEquals(want.size(), m2.size());
        for (long i = 1000; i < 1500; i++) assertEquals(i, m2.get(i));
        assertEquals(0L, a.get(0L));
    }

    /** The load-bearing one: 20 000 mixed operations against java.util.HashMap. */
    @Test
    void randomOperationsWithMixedValueTypesMatchHashMap() {
        for (long seed = 1; seed <= 4; seed++) {
            Random r = new Random(seed);
            MapStorage s = new LongTrieMapStorage();
            Map<Long, Object> want = new HashMap<>();
            MapStorage snapshot = null;
            Map<Long, Object> snapshotWant = null;
            for (int op = 0; op < 20000; op++) {
                long k = r.nextInt(seed % 2 == 0 ? 400 : 20000);
                int what = r.nextInt(10);
                if (what < 5) {
                    Object v = Long.valueOf(r.nextInt(1000) - 500);
                    s = s.put(k, v); want.put(k, v);
                } else if (what < 7) {
                    Object v = switch (r.nextInt(3)) {
                        case 0 -> "s" + r.nextInt(50);
                        case 1 -> Double.valueOf(r.nextInt(50));
                        default -> Boolean.TRUE;
                    };
                    s = s.put(k, v); want.put(k, v);
                } else {
                    s = s.remove(k); want.remove(k);
                    if (s.size() == 0) s = new LongTrieMapStorage();
                }
                if (op == 9000) { snapshot = s; snapshotWant = new HashMap<>(want); }
                if (op % 997 == 0) check(s, want, "seed " + seed + " op " + op);
            }
            check(s, want, "seed " + seed + " end");
            // persistence: the snapshot taken mid-way still reads as it did then
            check(snapshot, snapshotWant, "seed " + seed + " snapshot");
        }
    }

    private static void check(MapStorage s, Map<Long, Object> want, String where) {
        assertEquals(want.size(), s.size(), where);
        for (var e : want.entrySet()) assertEquals(e.getValue(), s.get(e.getKey()), where + " key " + e.getKey());
        Object[] ks = s.keys();
        Object[] vs = s.values();
        assertEquals(want.size(), ks.length, where);
        long sum = 0;
        for (int i = 0; i < ks.length; i++) {
            assertEquals(want.get(ks[i]), vs[i], where + " values() at " + i);
            if (vs[i] instanceof Long l) sum += l;
        }
        assertEquals(sum, s.sumLongValues(), where + " sum");
        if (s instanceof LongTrieMapStorage t) {
            long[] lv = t.valuesLongOrNull();
            boolean allLong = Arrays.stream(vs).allMatch(v -> v instanceof Long);
            if (ks.length > 0) assertEquals(allLong, lv != null, where + " primitive copy exists iff every value is an Int");
            if (lv != null) for (int i = 0; i < lv.length; i++) assertEquals(vs[i], lv[i], where);
        }
    }
}
