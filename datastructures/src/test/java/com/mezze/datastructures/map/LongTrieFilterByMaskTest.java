package com.mezze.datastructures.map;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link LongTrieMapStorage#filterByMask} keeps exactly the entries its mask marks, in
 * {@code forEach} order, and leaves a trie in the SAME canonical form that removing the
 * dropped keys one at a time would leave.
 *
 * <p>The canonical form is checked through iteration order: two CHAMP tries over the same
 * keys walk them in the same order only if every entry sits at the same depth and slot, so
 * a child that should have moved up into its parent (or an empty child left behind) shows
 * as a different order. Differential against {@link HashMap}, over sizes that put the trie
 * at one to three levels and masks from nothing kept to everything kept.
 */
public class LongTrieFilterByMaskTest {

    private static List<Long> keyOrder(MapStorage m) {
        List<Long> out = new ArrayList<>();
        m.forEach((k, v) -> out.add((Long) k));
        return out;
    }

    @Test
    public void filterMatchesRemovingTheDroppedKeysOneByOne() {
        Random rnd = new Random(20261219L);
        for (int n : new int[]{1, 2, 31, 32, 33, 100, 1000, 5000}) {
            for (double density : new double[]{0.0, 0.05, 0.5, 0.95, 1.0}) {
                MapStorage m = new LongTrieMapStorage();
                Map<Long, Object> ref = new HashMap<>();
                for (int i = 0; i < n; i++) {
                    long k = rnd.nextBoolean() ? rnd.nextInt(4 * n + 1) - 2L * n : rnd.nextLong();
                    Object v = (i % 7 == 0) ? (Object) ("s" + k) : (Object) (k * 3);
                    m = m.put(k, v);
                    ref.put(k, v);
                }
                LongTrieMapStorage trie = (LongTrieMapStorage) m;
                List<Long> order = keyOrder(trie);
                boolean[] keep = new boolean[order.size()];
                MapStorage byRemove = trie;
                Map<Long, Object> expected = new HashMap<>();
                for (int i = 0; i < keep.length; i++) {
                    keep[i] = rnd.nextDouble() < density;
                    long k = order.get(i);
                    if (keep[i]) expected.put(k, ref.get(k));
                    else byRemove = byRemove.remove(k);
                }
                MapStorage filtered = trie.filterByMask(keep);
                String at = "n=" + n + " density=" + density;
                assertEquals(expected.size(), filtered.size(), "size " + at);
                for (Map.Entry<Long, Object> e : expected.entrySet()) {
                    assertEquals(e.getValue(), filtered.get(e.getKey()), "kept " + e.getKey() + " " + at);
                }
                for (long k : ref.keySet()) {
                    if (!expected.containsKey(k)) assertNull(filtered.get(k), "dropped " + k + " " + at);
                }
                assertEquals(keyOrder(byRemove), keyOrder(filtered), "canonical form (walk order) " + at);
                // The base is untouched.
                assertEquals(ref.size(), trie.size(), "base size " + at);
                for (Map.Entry<Long, Object> e : ref.entrySet()) assertEquals(e.getValue(), trie.get(e.getKey()), "base " + at);
                // And the result keeps working as a map.
                if (!expected.isEmpty()) {
                    long some = expected.keySet().iterator().next();
                    MapStorage after = filtered.remove(some).put(some, "back");
                    assertEquals("back", after.get(some), "update after filter " + at);
                    assertEquals(expected.size(), after.size(), "size after update " + at);
                }
            }
        }
    }

    @Test
    public void keepingEverythingReturnsTheSameStorage() {
        MapStorage m = new LongTrieMapStorage();
        for (long i = 0; i < 100; i++) m = m.put(i, i);
        boolean[] all = new boolean[100];
        java.util.Arrays.fill(all, true);
        assertSame(m, ((LongTrieMapStorage) m).filterByMask(all));
    }

    @Test
    public void keepingNothingIsEmpty() {
        MapStorage m = new LongTrieMapStorage();
        for (long i = 0; i < 100; i++) m = m.put(i, i);
        assertEquals(0, ((LongTrieMapStorage) m).filterByMask(new boolean[100]).size());
    }
}
