package com.mezze.datastructures.sorted;

import org.junit.jupiter.api.Test;

import java.util.Comparator;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link MezzeSortedMap#fromUnsorted} and {@link MezzeSortedSet#fromUnsorted} build exactly what
 * a chain of {@code putObject} / {@code addObject} over the same input builds — in one sort
 * instead of one O(n) insert per element.
 *
 * <p>The chain is the reference, element by element, including the rule for things that
 * compare EQUAL: a map keeps the first key with the last value, a set keeps the first element.
 * The comparator here orders by {@code x / 10}, so distinct values collide and which one
 * survives is visible.
 */
public class FromUnsortedTest {

    private static final Comparator<Object> BY_TENS = (a, b) -> Long.compare((Long) a / 10, (Long) b / 10);

    @Test
    public void mapMatchesAChainOfPuts() {
        Random rnd = new Random(1219);
        for (int n : new int[]{0, 1, 2, 31, 500, 3000}) {
            Object[] ks = new Object[n], vs = new Object[n];
            for (int i = 0; i < n; i++) { ks[i] = (long) rnd.nextInt(Math.max(1, n * 5)); vs[i] = "v" + i; }
            MezzeSortedMap<Object, Object> chain = MezzeSortedMap.empty(BY_TENS);
            for (int i = 0; i < n; i++) chain = chain.putObject(ks[i], vs[i]);
            MezzeSortedMap<Object, Object> once = MezzeSortedMap.fromUnsorted(ks, vs, n, BY_TENS);
            assertEquals(chain.size(), once.size(), "size n=" + n);
            for (int i = 0; i < chain.size(); i++) {
                assertEquals(chain.keyAt(i), once.keyAt(i), "key " + i + " n=" + n);
                assertEquals(chain.valueAt(i), once.valueAt(i), "value " + i + " n=" + n);
            }
        }
    }

    @Test
    public void setMatchesAChainOfAdds() {
        Random rnd = new Random(1219);
        for (int n : new int[]{0, 1, 2, 31, 500, 3000}) {
            Object[] es = new Object[n];
            for (int i = 0; i < n; i++) es[i] = (long) rnd.nextInt(Math.max(1, n * 5));
            MezzeSortedSet<Object> chain = MezzeSortedSet.empty(BY_TENS);
            for (int i = 0; i < n; i++) chain = chain.addObject(es[i]);
            MezzeSortedSet<Object> once = MezzeSortedSet.fromUnsorted(es, n, BY_TENS);
            assertEquals(chain.size(), once.size(), "size n=" + n);
            for (int i = 0; i < chain.size(); i++) assertEquals(chain.elementAt(i), once.elementAt(i), "element " + i + " n=" + n);
        }
    }

    @Test
    public void theInputArrayIsNotReordered() {
        Object[] es = {5L, 3L, 9L, 1L};
        MezzeSortedSet.fromUnsorted(es, 4, null);
        assertArrayEquals(new Object[]{5L, 3L, 9L, 1L}, es);
    }

    /** symmetricDifference by merge = the old two membership passes, under a comparator that
     *  makes distinct values collide, so "in both" is decided by the order, not by equals. */
    @Test
    public void symmetricDifferenceMatchesTwoMembershipPasses() {
        Random rnd = new Random(77);
        for (int n : new int[]{0, 1, 5, 40, 500, 3000}) {
            Object[] a = new Object[n], b = new Object[n];
            for (int i = 0; i < n; i++) { a[i] = (long) rnd.nextInt(n * 20 + 1); b[i] = (long) rnd.nextInt(n * 20 + 1); }
            MezzeSortedSet<Object> s1 = MezzeSortedSet.fromUnsorted(a, n, BY_TENS);
            MezzeSortedSet<Object> s2 = MezzeSortedSet.fromUnsorted(b, n, BY_TENS);
            MezzeSortedSet<Object> expected = MezzeSortedSet.empty(BY_TENS);
            for (int i = 0; i < s1.size(); i++) if (!s2.containsObject(s1.elementAt(i))) expected = expected.addObject(s1.elementAt(i));
            for (int i = 0; i < s2.size(); i++) if (!s1.containsObject(s2.elementAt(i))) expected = expected.addObject(s2.elementAt(i));
            MezzeSortedSet<Object> got = s1.symmetricDifference(s2);
            assertEquals(expected.size(), got.size(), "size n=" + n);
            for (int i = 0; i < expected.size(); i++) assertEquals(expected.elementAt(i), got.elementAt(i), "element " + i + " n=" + n);
        }
    }
}
