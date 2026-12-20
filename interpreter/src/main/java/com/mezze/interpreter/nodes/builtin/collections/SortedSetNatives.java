package com.mezze.interpreter.nodes.builtin.collections;

import com.mezze.datastructures.list.MezzeList;
import com.mezze.datastructures.seq.MezzeSeq;
import com.mezze.datastructures.set.MezzeSet;
import com.mezze.datastructures.sorted.MezzeSortedSet;
import com.mezze.interpreter.values.*;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;

/**
 * Native SortedSet operations - ULTRA PERFORMANT.
 *
 * Now uses com.mezze.datastructures.sorted.MezzeSortedSet which provides:
 * - O(log n) contains (binary search)
 * - O(n) add, remove (due to array copy)
 * - O(1) min, max
 *
 * All operations are immutable (return new sets).
 */
@SuppressWarnings({"unchecked", "rawtypes"})
public final class SortedSetNatives {

    private SortedSetNatives() {}

    // ==================== Factory Operations ====================

    public static MezzeSortedSet empty() {
        return MezzeSortedSet.empty();
    }

    @TruffleBoundary
    public static MezzeSortedSet singleton(Object element, MezzeFunction cmpFn) {
        return MezzeSortedSet.<Comparable>empty(ElementComparator.of(cmpFn)).addObject(element);
    }

    @TruffleBoundary
    public static MezzeSortedSet fromList(MezzeList list, MezzeFunction cmpFn) {
        // One walk (`list.get(i)` on a cons list is O(i)) and one sort (an insert per element
        // into this flat array is O(n)): MezzeSortedSet.fromUnsorted.
        Object[] es = list.toArray();
        return MezzeSortedSet.fromUnsorted(es, es.length, ElementComparator.of(cmpFn));
    }

    /**
     * ORDERED BY THE ELEMENT'S `Ord`, which the caller supplies — as
     * {@link #fromList} has always done.
     *
     * <p>`sorted_set::from_set` declared `with Ord 'a` and then called this
     * bare, so the result was built with no comparator and came out naturally
     * ordered whatever that `Ord` said. A declared constraint that is never
     * passed on is worse than a missing one: it tells the reader the order is
     * handled. See known-bugs.md BUG 45.
     */
    @TruffleBoundary
    public static MezzeSortedSet fromSet(MezzeSet set, MezzeFunction cmpFn) {
        java.util.ArrayList<Object> es = new java.util.ArrayList<>();
        for (Object elem : set) es.add(elem);
        return MezzeSortedSet.fromUnsorted(es.toArray(), es.size(), ElementComparator.of(cmpFn));
    }

    // ==================== Basic Operations ====================

    public static long size(MezzeSortedSet set) {
        return set.size();
    }

    public static boolean isEmpty(MezzeSortedSet set) {
        return set.isEmpty();
    }

    @TruffleBoundary
    /**
     * The element at a position in sort order — the probe the guest-side binary
     * search in `std::collections::sorted_set` drives. See
     * {@link MezzeSortedSet#elementAt}.
     */
    public static Object elementAt(MezzeSortedSet set, Object index) {
        return set.elementAt((int) (long) (Long) index);
    }

    /**
     * Add at a position the GUEST search already computed. Takes no comparator
     * because it makes no comparison — see
     * {@code SortedMapNatives.setAt} for why the search belongs in guest code.
     */
    @TruffleBoundary
    public static MezzeSortedSet addAt(MezzeSortedSet set, Object index, Object element) {
        return set.addAt((int) (long) (Long) index, element);
    }

    /** See {@link #addAt}. Reached only when the element IS present. */
    @TruffleBoundary
    public static MezzeSortedSet removeAt(MezzeSortedSet set, Object index) {
        return set.removeAt((int) (long) (Long) index);
    }

    // ==================== Min/Max Operations ====================

    @TruffleBoundary
    public static MezzeVariant min(MezzeSortedSet set) {
        if (set.isEmpty()) {
            return MezzeVariant.none();
        }
        return MezzeVariant.some(set.min());
    }

    @TruffleBoundary
    public static MezzeVariant max(MezzeSortedSet set) {
        if (set.isEmpty()) {
            return MezzeVariant.none();
        }
        return MezzeVariant.some(set.max());
    }

    // ==================== Set Operations ====================

    @TruffleBoundary
    /**
     * Merged against the order the CALLER supplies, not the one the set
     * carries. A set from `sorted_set::empty {}` holds its elements in the
     * author's order while its comparator says natural — correct array, wrong
     * label — so asking the set is wrong. Relabelling is O(1) and shares the
     * array; see {@code MezzeSortedSet.withComparator} and known-bugs.md
     * BUG 44.
     *
     * <p>`cmpFn` is null when the compiler proved the element directly
     * comparable and dropped the operand, which is natural order and keeps the
     * fast paths.
     */
    public static MezzeSortedSet union(MezzeSortedSet set1, MezzeSortedSet set2,
                                      MezzeFunction cmpFn) {
        var order = ElementComparator.of(cmpFn);
        return set1.withComparator(order).union(set2.withComparator(order));
    }

    @TruffleBoundary
    /** See {@link #union}. */
    public static MezzeSortedSet intersect(MezzeSortedSet set1, MezzeSortedSet set2,
                                          MezzeFunction cmpFn) {
        var order = ElementComparator.of(cmpFn);
        return set1.withComparator(order).intersect(set2.withComparator(order));
    }

    @TruffleBoundary
    @SuppressWarnings("unchecked")
    /** See {@link #union}. */
    public static MezzeSortedSet difference(MezzeSortedSet set1, MezzeSortedSet set2,
                                           MezzeFunction cmpFn) {
        var order = ElementComparator.of(cmpFn);
        return set1.withComparator(order).difference(set2.withComparator(order));
    }

    /**
     * Element-wise equality in sorted order, each pair compared by the ELEMENT'S
     * OWN `eq`.
     *
     * `set1.equals(set2)` compared the runtime representation, which is right only
     * when the element's equality is the derived structural one. A newtype whose
     * `Eq` compares mod 10 has `P.(1) == P.(11)`, and a newtype erases to its
     * payload, so the structural compare saw `1` and `11` and answered false —
     * silently, while `<` on the same two sets answered correctly because `compare`
     * below consults the comparator the set carries. Equality is asked of `Eq`
     * rather than of that comparator on purpose: they are separate abilities and a
     * type may implement them independently.
     */
    @TruffleBoundary
    public static boolean equals(MezzeSortedSet set1, MezzeSortedSet set2, MezzeFunction eqFn,
                                 com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        if (set1.size() != set2.size()) return false;
        var ctx = ScalarCall.prepare2(eqFn, "a", "b");
        for (int i = 0; i < set1.size(); i++) {
            Object result = ctx.call2(callNode, set1.get(i), set2.get(i));
            if (!(result instanceof Boolean bool) || !bool) {
                return false;
            }
        }
        return true;
    }

    /**
     * Lexicographic comparison of two sorted sets (by their sorted element order).
     * Returns -1, 0, or 1.
     */
    @TruffleBoundary
    public static long compare(MezzeSortedSet set1, MezzeSortedSet set2) {
        var order = set1.comparator();
        int minLen = Math.min(set1.size(), set2.size());
        for (int i = 0; i < minLen; i++) {
            int cmp = order.compare(set1.get(i), set2.get(i));
            if (cmp != 0) {
                return cmp < 0 ? -1L : 1L;
            }
        }
        return Integer.compare(set1.size(), set2.size());
    }


    // ==================== Conversion ====================

    @TruffleBoundary
    public static Object[] toArray(MezzeSortedSet set) {
        java.util.ArrayList<Object> result = new java.util.ArrayList<>(set.size());
        for (Object elem : set) {
            result.add(elem);
        }
        return result.toArray();
    }

    @TruffleBoundary
    public static MezzeSortedSet fromArray(Object[] arr, MezzeFunction cmpFn) {
        return MezzeSortedSet.fromUnsorted(arr, arr.length, ElementComparator.of(cmpFn));
    }

    @TruffleBoundary
    public static MezzeList toList(MezzeSortedSet set) {
        return MezzeList.of(toArray(set));
    }

    @TruffleBoundary
    public static MezzeSet toSet(MezzeSortedSet sortedSet) {
        return SetNatives.fromArray(toArray(sortedSet));
    }

    // ==================== Higher-Order Functions ====================

    public static MezzeSortedSet filter(MezzeSortedSet set, MezzeFunction predicate,
                                        com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(predicate, "val");
        // Inherits the SOURCE's order. Rebuilding through a bare
        // `empty()` dropped it — the failure `slice`'s doc already
        // names for `take`/`drop`. See known-bugs.md BUG 45.
        // Survivors are in order and unique: built with no comparison (MezzeSortedSet.ofSorted).
        Object[] kept = new Object[Math.min(set.size(), 16)];
        int n = 0;
        for (Object element : set) {
            Object res = ctx.call1(callNode, element);
            if (res instanceof Boolean && (Boolean) res) {
                if (n == kept.length) kept = java.util.Arrays.copyOf(kept, Math.min(set.size(), n * 2));
                kept[n++] = element;
            }
        }
        return MezzeSortedSet.ofSorted(kept, n, set.customComparator());
    }

    public static Object fold(MezzeSortedSet set, Object init, MezzeFunction f,
                              com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare2(f, "acc", "x");
        Object acc = init;
        for (Object element : set) {
            acc = ctx.call2(callNode, acc, element);
        }
        return acc;
    }

    /**
     * ORDERED BY THE TARGET'S `Ord`, which only the caller has.
     *
     * The result's element type is `'b`, so the source set's order says nothing
     * about it — this built `MezzeSortedSet.empty()` with no comparator and
     * produced a NATURALLY ordered result whatever `'b`'s `Ord` was. Mapping
     * into a descending newtype gave `1, 3, 5` and a `contains` that could not
     * find two of the three. known-bugs.md BUG 44's sibling, reached by
     * construction rather than by merging.
     *
     * <p>`cmpFn` is null when the compiler proved `'b` directly comparable.
     */
    public static MezzeSortedSet map(MezzeSortedSet set, MezzeFunction f,
                                     MezzeFunction cmpFn,
                                     com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(f, "val");
        java.util.List<Object> dbgMapped = System.getenv("MEZZE_DICT_DEBUG") != null
                ? new java.util.ArrayList<>() : null;
        // Mapped values arrive in any order: collect, then one sort (MezzeSortedSet.fromUnsorted).
        Object[] mappedAll = new Object[set.size()];
        int n = 0;
        for (Object element : set) {
            Object mapped = ctx.call1(callNode, element);
            if (dbgMapped != null) dbgMapped.add(mapped);
            mappedAll[n++] = mapped;
        }
        MezzeSortedSet result = MezzeSortedSet.fromUnsorted(mappedAll, n, ElementComparator.of(cmpFn));
        if (dbgMapped != null) {
            // ASK THE COMPARATOR THAT ACTUALLY ARRIVED which way it orders the
            // first two mapped elements. A wrong ANSWER here means the
            // typechecker handed over the wrong Ord; a right answer with a
            // wrong RESULT means the container is at fault.
            String verdict;
            if (cmpFn == null) {
                verdict = "cmpFn=NULL -> natural order";
            } else if (dbgMapped.size() >= 2) {
                var c2 = ScalarCall.prepare2(cmpFn, "a", "b");
                Object sign = c2.call2(callNode, dbgMapped.get(0), dbgMapped.get(1));
                verdict = "cmpFn(" + dbgMapped.get(0) + ", " + dbgMapped.get(1) + ") = " + sign;
            } else {
                verdict = "cmpFn present, fewer than two elements";
            }
            System.err.println("[ssmap] in=" + dbgMapped + " " + verdict
                + " result=" + result.toArray().length);
        }
        return result;
    }

    public static boolean any(MezzeSortedSet set, MezzeFunction predicate,
                              com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(predicate, "val");
        for (Object element : set) {
            Object result = ctx.call1(callNode, element);
            if (result instanceof Boolean && (Boolean) result) {
                return true;
            }
        }
        return false;
    }

    public static boolean all(MezzeSortedSet set, MezzeFunction predicate,
                              com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(predicate, "val");
        for (Object element : set) {
            Object result = ctx.call1(callNode, element);
            if (!(result instanceof Boolean) || !(Boolean) result) {
                return false;
            }
        }
        return true;
    }

    public static boolean none(MezzeSortedSet set, MezzeFunction predicate,
                               com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(predicate, "val");
        for (Object element : set) {
            Object result = ctx.call1(callNode, element);
            if (result instanceof Boolean && (Boolean) result) {
                return false;
            }
        }
        return true;
    }

    public static MezzeVariant find(MezzeSortedSet set, MezzeFunction predicate,
                                    com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(predicate, "val");
        for (Object element : set) {
            Object result = ctx.call1(callNode, element);
            if (result instanceof Boolean && (Boolean) result) {
                return MezzeVariant.some(element);
            }
        }
        return MezzeVariant.none();
    }

    public static long count(MezzeSortedSet set, MezzeFunction predicate,
                             com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(predicate, "val");
        long cnt = 0;
        for (Object element : set) {
            Object result = ctx.call1(callNode, element);
            if (result instanceof Boolean && (Boolean) result) {
                cnt++;
            }
        }
        return cnt;
    }

    public static MezzeVariant reduce(MezzeSortedSet set, MezzeFunction f,
                                      com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        if (set.isEmpty()) {
            return MezzeVariant.none();
        }
        var ctx = ScalarCall.prepare2(f, "acc", "x");
        java.util.Iterator<Object> iter = set.iterator();
        Object acc = iter.next();
        while (iter.hasNext()) {
            acc = ctx.call2(callNode, acc, iter.next());
        }
        return MezzeVariant.some(acc);
    }

    public static MezzeRecord forEach(MezzeSortedSet set, MezzeFunction fn,
                                      com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(fn, "val");
        for (Object element : set) {
            ctx.call1(callNode, element);
        }
        return MezzeRecord.empty();  // Returns unit
    }

    // ==================== Aggregation ====================

    @TruffleBoundary
    public static long sum(MezzeSortedSet set) {
        long result = 0;
        for (Object elem : set) {
            if (elem instanceof Long) {
                result += (Long) elem;
            }
        }
        return result;
    }

    @TruffleBoundary
    public static double sumFloat(MezzeSortedSet set) {
        double result = 0.0;
        for (Object elem : set) {
            if (elem instanceof Double) {
                result += (Double) elem;
            } else if (elem instanceof Long) {
                result += (Long) elem;
            }
        }
        return result;
    }

    @TruffleBoundary
    public static long product(MezzeSortedSet set) {
        long result = 1;
        for (Object elem : set) {
            if (elem instanceof Long) {
                result *= (Long) elem;
            }
        }
        return result;
    }

    @TruffleBoundary
    public static double productFloat(MezzeSortedSet set) {
        double result = 1.0;
        for (Object elem : set) {
            if (elem instanceof Double) {
                result *= (Double) elem;
            } else if (elem instanceof Long) {
                result *= (Long) elem;
            }
        }
        return result;
    }

    // ==================== Conversion ====================

    @TruffleBoundary
    public static MezzeSeq toSeq(MezzeSortedSet set) {
        return MezzeSeq.fromArray(toArray(set));
    }

    // ==================== Additional Operations (Task #13) ====================

    public static MezzeRecord partition(MezzeSortedSet set, MezzeFunction predicate,
                                        com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(predicate, "val");
        // Inherits the SOURCE's order. Rebuilding through a bare
        // `empty()` dropped it — the failure `slice`'s doc already
        // names for `take`/`drop`. See known-bugs.md BUG 45.
        MezzeSortedSet passSet = MezzeSortedSet.empty(set.customComparator());
        MezzeSortedSet failSet = MezzeSortedSet.empty(set.customComparator());
        for (Object elem : set) {
            Object result = ctx.call1(callNode, elem);
            if (result instanceof Boolean && (Boolean) result) {
                passSet = passSet.addObject(elem);
            } else {
                failSet = failSet.addObject(elem);
            }
        }
        return MezzeRecord.fromFields(
            new String[]{"pass", "fail"},
            new Object[]{passSet, failSet}
        );
    }

    public static MezzeVariant minBy(MezzeSortedSet set, MezzeFunction f, MezzeFunction cmpFn,
                                     com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        if (set.isEmpty()) return MezzeVariant.none();
        var ctx = ScalarCall.prepare1(f, "val");
        var keyOrder = ScalarCall.prepare2(cmpFn, "a", "b");
        Object minElem = null;
        Object minKey = null;
        for (Object elem : set) {
            Object key = ctx.call1(callNode, elem);
            if (minKey == null || keyOrder.callCmp(callNode, key, minKey) < 0) {
                minKey = key;
                minElem = elem;
            }
        }
        return MezzeVariant.some(minElem);
    }

    public static MezzeVariant maxBy(MezzeSortedSet set, MezzeFunction f, MezzeFunction cmpFn,
                                     com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        if (set.isEmpty()) return MezzeVariant.none();
        var ctx = ScalarCall.prepare1(f, "val");
        var keyOrder = ScalarCall.prepare2(cmpFn, "a", "b");
        Object maxElem = null;
        Object maxKey = null;
        for (Object elem : set) {
            Object key = ctx.call1(callNode, elem);
            if (maxKey == null || keyOrder.callCmp(callNode, key, maxKey) > 0) {
                maxKey = key;
                maxElem = elem;
            }
        }
        return MezzeVariant.some(maxElem);
    }

    /**
     * A contiguous run of the sort order. See
     * {@code SortedMapNatives.slice}; the set's {@code take} and {@code drop}
     * were worse than the map's — they rebuilt through
     * {@code MezzeSortedSet.empty()} with NO comparator, so the result lost the
     * ordering it was sliced from as well as paying a search per element.
     */
    @TruffleBoundary
    public static MezzeSortedSet slice(MezzeSortedSet set, Object from, Object to) {
        return set.slice((int) (long) (Long) from, (int) (long) (Long) to);
    }

    @TruffleBoundary
    public static MezzeSortedSet range(MezzeSortedSet set, Object lo, Object hi) {
        var order = set.comparator();
        // Range is inclusive on both ends: [lo, hi]
        // Inherits the SOURCE's order. Rebuilding through a bare
        // `empty()` dropped it — the failure `slice`'s doc already
        // names for `take`/`drop`. See known-bugs.md BUG 45.
        // Survivors are in order and unique: built with no comparison (MezzeSortedSet.ofSorted).
        Object[] kept = new Object[set.size()];
        int n = 0;
        for (Object elem : set) {
            if (order.compare(elem, lo) >= 0 && order.compare(elem, hi) <= 0) {
                kept[n++] = elem;
            }
        }
        return MezzeSortedSet.ofSorted(kept, n, set.customComparator());
    }

    // ==================== Advanced Operations (Task #14) ====================

    @TruffleBoundary
    /** See {@link #union}; `containsObject` searches by the set's order too. */
    public static MezzeSortedSet symmetricDifference(MezzeSortedSet src1, MezzeSortedSet src2,
                                                     MezzeFunction cmpFn) {
        var order = ElementComparator.of(cmpFn);
        // One merge, as `union` does (MezzeSortedSet.symmetricDifference). The result
        // carries the order the comparator gives, as the per-element build did.
        return src1.withComparator(order).symmetricDifference(src2.withComparator(order));
    }

    @TruffleBoundary
    public static MezzeSortedSet headSet(MezzeSortedSet set, Object toElement) {
        var order = set.comparator();
        // headSet is strictly less than toElement (Java standard behavior)
        // Inherits the SOURCE's order. Rebuilding through a bare
        // `empty()` dropped it — the failure `slice`'s doc already
        // names for `take`/`drop`. See known-bugs.md BUG 45.
        // Survivors are in order and unique: built with no comparison (MezzeSortedSet.ofSorted).
        Object[] kept = new Object[set.size()];
        int n = 0;
        for (Object elem : set) {
            if (order.compare(elem, toElement) < 0) {
                kept[n++] = elem;
            }
        }
        return MezzeSortedSet.ofSorted(kept, n, set.customComparator());
    }

    @TruffleBoundary
    public static MezzeSortedSet tailSet(MezzeSortedSet set, Object fromElement) {
        var order = set.comparator();
        // above returns elements greater than, but tailSet should include fromElement
        // Inherits the SOURCE's order. Rebuilding through a bare
        // `empty()` dropped it — the failure `slice`'s doc already
        // names for `take`/`drop`. See known-bugs.md BUG 45.
        // Survivors are in order and unique: built with no comparison (MezzeSortedSet.ofSorted).
        Object[] kept = new Object[set.size()];
        int n = 0;
        for (Object elem : set) {
            if (order.compare(elem, fromElement) >= 0) {
                kept[n++] = elem;
            }
        }
        return MezzeSortedSet.ofSorted(kept, n, set.customComparator());
    }


    // ==================== Comparison Helper ====================

    @TruffleBoundary
    @SuppressWarnings("unchecked")

    // ==================== Task #30: Collect Operations ====================

    /**
     * Apply a function that returns Option to each element and collect only the Some values.
     * Similar to flatMap but specifically for Option-returning functions.
     */
    /** See {@link #map}: the result's element type is `'b`, so its order is
     *  the target's and comes from the caller. */
    public static MezzeSortedSet filterMap(MezzeSortedSet set, MezzeFunction f,
                                           MezzeFunction cmpFn,
                                           com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(f, "val");
        // USES the order it is given. This took `cmpFn` and ignored it for one
        // commit — the signature read as handled while the body still built a
        // naturally-ordered set.
        // Mapped values arrive in any order: collect, then one sort (fromUnsorted).
        Object[] mapped0 = new Object[set.size()];
        int n0 = 0;
        for (Object elem : set) {
            Object mapped = ctx.call1(callNode, elem);
            if (mapped instanceof MezzeVariant v && v.isSome()) {
                mapped0[n0++] = v.getPayloadFieldByName("val");
            }
        }
        MezzeSortedSet result = MezzeSortedSet.fromUnsorted(mapped0, n0, ElementComparator.of(cmpFn));
        return result;
    }

    /**
     * Filter elements and transform them in one pass, returning a Seq.
     * The function returns Option[B] - None filters out, Some(b) includes b.
     */
    public static Object[] collectArray(MezzeSortedSet set, MezzeFunction f,
                                        com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(f, "val");
        java.util.ArrayList<Object> result = new java.util.ArrayList<>();
        for (Object elem : set) {
            Object mapped = ctx.call1(callNode, elem);
            if (mapped instanceof MezzeVariant v && v.isSome()) {
                result.add(v.getPayloadFieldByName("val"));
            }
        }
        return result.toArray();
    }

    /**
     * Like filterMap but returns a List for ordered result.
     */
    public static MezzeList collectList(MezzeSortedSet set, MezzeFunction f,
                                        com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(f, "val");
        java.util.ArrayList<Object> result = new java.util.ArrayList<>();
        for (Object elem : set) {
            Object mapped = ctx.call1(callNode, elem);
            if (mapped instanceof MezzeVariant v && v.isSome()) {
                result.add(v.getPayloadFieldByName("val"));
            }
        }
        return MezzeList.of(result.toArray());
    }

}
