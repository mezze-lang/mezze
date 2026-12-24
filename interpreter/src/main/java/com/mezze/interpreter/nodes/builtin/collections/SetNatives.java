package com.mezze.interpreter.nodes.builtin.collections;

import com.mezze.datastructures.list.MezzeList;
import com.mezze.datastructures.seq.MezzeSeq;
import com.mezze.datastructures.set.ElementHashing;
import com.mezze.datastructures.set.EvidenceSetStorage;
import com.mezze.datastructures.set.MezzeSet;
import com.mezze.datastructures.set.SetStorage;
import com.mezze.datastructures.sorted.MezzeSortedSet;
import com.mezze.interpreter.values.*;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;

/**
 * Native Set operations - ULTRA PERFORMANT.
 *
 * Now uses com.mezze.interpreter.values.MezzeSet which is backed by
 * the optimized com.mezze.datastructures.set.MezzeSet with tiered storage.
 *
 * All operations are immutable (return new sets).
 */
public final class SetNatives {

    private SetNatives() {}

    // ============ Operations carrying the element's own Eq/Hash ============
    //
    // A hash container buckets by the element's runtime representation, which is
    // exactly right when the element's `Eq` is the compiler's derived structural
    // one — and wrong when the element wrote its own. `newtype P = Int` comparing
    // mod 10 has `P.(1) == P.(11)`, and a newtype is erased, so the structural
    // tiers see the payloads `1` and `11`, bucket them apart, and keep both.
    //
    // These entry points take that element's `hash` and `eq` closures and install
    // them ON THE SET, so every later insert, lookup and removal asks the element's
    // instance. Installed at the first operation that HAS an element: an empty set
    // has nothing to mis-bucket, so there is nothing to convert until then.
    //
    // The structural entry points above are untouched and stay the default — a set
    // whose elements derive their `Eq` keeps the specialised Long/String tiers and
    // their iteration order. Which form a call site uses is the COMPILER's decision,
    // taken once from the element type.

    /** [set] re-bucketed under [hashing], or itself when it already is. */
    private static MezzeSet withHashing(MezzeSet set, ElementHashing hashing) {
        if (hashing == null) return set;
        SetStorage storage = set.storage();
        if (storage instanceof EvidenceSetStorage e && e.hashing() == hashing) return set;
        return MezzeSet.fromStorage(EvidenceSetStorage.fromElements(set.toArray(), hashing));
    }

    @TruffleBoundary
    public static MezzeSet insertWithEvidence(MezzeSet set, Object element, MezzeFunction hashFn, MezzeFunction eqFn) {
        return withHashing(set, ClosureHashing.of(hashFn, eqFn)).add(element);
    }

    @TruffleBoundary
    public static boolean containsWithEvidence(MezzeSet set, Object element, MezzeFunction hashFn, MezzeFunction eqFn) {
        return withHashing(set, ClosureHashing.of(hashFn, eqFn)).contains(element);
    }

    @TruffleBoundary
    public static MezzeSet removeWithEvidence(MezzeSet set, Object element, MezzeFunction hashFn, MezzeFunction eqFn) {
        return withHashing(set, ClosureHashing.of(hashFn, eqFn)).remove(element);
    }

    @TruffleBoundary
    public static MezzeSet fromArrayWithEvidence(Object[] arr, MezzeFunction hashFn, MezzeFunction eqFn) {
        ElementHashing hashing = ClosureHashing.of(hashFn, eqFn);
        if (hashing == null) return MezzeSet.of(arr);
        return MezzeSet.fromStorage(EvidenceSetStorage.fromElements(arr, hashing));
    }

    /**
     * A conversion INTO a set, bucketed by the element's own instance.
     *
     * <p>`seq::to_set`, `list::to_set`, `deque::to_set` and
     * `sorted_set::to_set` all CREATE a hash set and declared nothing about
     * its elements, so they bucketed by representation: two values a
     * hand-written `Eq` calls one element stayed apart. `set::from_seq` is the
     * same operation spelled from the other side and always carried the
     * constraint — the asymmetry is what found these.
     *
     * <p>Takes the elements already collected, so one method serves every
     * source container.
     */
    @TruffleBoundary
    public static MezzeSet toSetWithEvidence(Object[] elems, MezzeFunction hashFn,
                                             MezzeFunction eqFn) {
        return fromArrayWithEvidence(elems, hashFn, eqFn);
    }

    // ==================== Factory Operations ====================

    public static MezzeSet empty() {
        return MezzeSet.empty();
    }

    @TruffleBoundary
    public static MezzeSet fromArray(Object[] arr) {
        return MezzeSet.of(arr);
    }

    @TruffleBoundary
    public static MezzeSet fromList(MezzeList list) {
        // A cons list walked by index is quadratic (`get(i)` walks from the head): one pass instead (2026-12-23).
        Object[] out = list.toArray();
        return MezzeSet.fromElements(out, out.length);
    }

    // ==================== Basic Operations ====================

    public static long size(MezzeSet set) {
        return set.size();
    }

    public static boolean isEmpty(MezzeSet set) {
        return set.isEmpty();
    }

    @TruffleBoundary
    public static boolean contains(MezzeSet set, Object element) {
        return set.contains(element);
    }

    @TruffleBoundary
    public static MezzeSet insert(MezzeSet set, Object element) {
        return set.add(element);
    }

    @TruffleBoundary
    public static MezzeSet remove(MezzeSet set, Object element) {
        return set.remove(element);
    }

    @TruffleBoundary
    public static MezzeSet insertAll(MezzeSet set, Object[] elements) {
        // Many elements: one union with a bulk-built set of them instead of a persistent
        // add each (the threshold removeAll uses).
        if (elements.length >= 8 && elements.length * 16L >= set.size()) {
            return set.union(MezzeSet.fromElements(elements, elements.length));
        }
        MezzeSet result = set;
        for (Object element : elements) {
            result = result.add(element);
        }
        return result;
    }

    @TruffleBoundary
    public static MezzeSet removeAll(MezzeSet set, Object[] elements) {
        // Many elements: one difference against a set of them (a membership test per
        // member and one bulk build) instead of a persistent remove each — ~92 ns an
        // element at 20 000 (`bench/cases/setops` k remove_all, 2026-12-19); the same
        // threshold as MapNatives.removeMany. An element not in the set removes nothing
        // either way.
        if (elements.length >= 8 && elements.length * 16L >= set.size()) {
            return set.difference(MezzeSet.fromElements(elements, elements.length));
        }
        MezzeSet result = set;
        for (Object element : elements) {
            result = result.remove(element);
        }
        return result;
    }

    // ==================== Set Operations ====================

    @TruffleBoundary
    public static MezzeSet union(MezzeSet set1, MezzeSet set2) {
        return set1.union(set2);
    }

    @TruffleBoundary
    public static MezzeSet intersection(MezzeSet set1, MezzeSet set2) {
        return set1.intersect(set2);
    }

    @TruffleBoundary
    public static MezzeSet difference(MezzeSet set1, MezzeSet set2) {
        return set1.difference(set2);
    }

    @TruffleBoundary
    public static boolean isSubset(MezzeSet set1, MezzeSet set2) {
        return set1.isSubsetOf(set2);
    }

    @TruffleBoundary
    public static boolean isSuperset(MezzeSet set1, MezzeSet set2) {
        return set2.isSubsetOf(set1);
    }

    @TruffleBoundary
    public static boolean isDisjoint(MezzeSet set1, MezzeSet set2) {
        // Short-circuit: iterate the smaller set, probe the larger.
        MezzeSet smaller = set1.size() <= set2.size() ? set1 : set2;
        MezzeSet larger  = smaller == set1 ? set2 : set1;
        for (Object elem : smaller) {
            if (larger.contains(elem)) return false;
        }
        return true;
    }

    @TruffleBoundary
    public static boolean equals(MezzeSet set1, MezzeSet set2) {
        return set1.equals(set2);
    }

    // ==================== Transform Operations ====================

    /**
     * EVERY OPERATION THAT REBUILDS A SET COLLECTS AND BUILDS ONCE.
     *
     * <p>`result = result.add(e)` per element is a persistent add per element,
     * and a persistent add allocates a node at every level of the path it
     * touches — right for an update, wasted for a rebuild that discards the
     * base on the very next element. {@link MezzeSet#fromElements} takes the
     * elements already in hand and builds the trie in place instead; the map's
     * identical change measured 3.2x on the build.
     *
     * <p>`filter` keeping EVERYTHING returns the set itself, because an
     * immutable set that would be rebuilt element for element is already the
     * answer.
     */
    public static MezzeSet filter(MezzeSet set, MezzeFunction predicate,
                                  com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(predicate, "val");
        int size = set.size();
        Object[] out = new Object[size];
        int[] n = {0};
        set.walkElems(e -> {
            Object res = ctx.call1(callNode, e);
            if (res instanceof Boolean && (Boolean) res) {
                out[n[0]++] = e;
            }
        });
        if (n[0] == size) {
            return set;
        }
        return MezzeSet.fromElements(out, n[0]);
    }

    /**
     * `map` that collapses by the TARGET's equality.
     *
     * <p>The plain {@link #map} rebuilds through the structural `fromElements`,
     * so two results a hand-written `Eq` calls equal stayed apart: mapping the
     * distinct Ints 10 and 11 to a newtype equal BY TENS gave a set of two
     * where the author's `Eq` says one. Its sibling `sorted_set::map` already
     * carries `with Ord 'b` for the same reason — the result's elements are
     * `'b`, so the SOURCE's instance says nothing about them.
     *
     * <p>Reached only when `'b`'s `hash` and `eq` are hand-written; the plain
     * form stays the default, so a set of Int keeps its specialised storage.
     */
    @TruffleBoundary
    public static MezzeSet mapWithEvidence(MezzeSet set, MezzeFunction mapper,
                                           MezzeFunction hashFn, MezzeFunction eqFn,
                                           com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(mapper, "val");
        int size = set.size();
        Object[] out = new Object[size];
        int[] n = {0};
        set.walkElems(e -> out[n[0]++] = ctx.call1(callNode, e));
        ElementHashing hashing = ClosureHashing.of(hashFn, eqFn);
        if (hashing == null) return MezzeSet.fromElements(out, size);
        return MezzeSet.fromStorage(EvidenceSetStorage.fromElements(out, hashing));
    }

    public static MezzeSet map(MezzeSet set, MezzeFunction mapper,
                               com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(mapper, "val");
        int size = set.size();
        Object[] out = new Object[size];
        int[] n = {0};
        set.walkElems(e -> out[n[0]++] = ctx.call1(callNode, e));
        // Two elements may map to one: they collapse, as the adds did.
        return MezzeSet.fromElements(out, size);
    }

    /**
     * THE STORAGE WALK, not the iterator — see the note on the predicate ops
     * below for the 5.0x and the 28 bytes an element that buys. The accumulator
     * lives in a one-element array because a {@code Consumer} cannot assign a
     * local, which is the same shape {@code MapNatives.fold} carries.
     *
     * <p>NOTE FOR ANYONE BENCHING THIS: a summing fold never reaches here.
     * {@code FoldToSumRewriter} turns `fold { init = 0, f = { acc, x } -> acc + x }`
     * into `set::sum`, which is why five rows of `perf/coverage.tsv` named an op
     * that does not run and why no collection has a real fold number. Pricing
     * this function needs an `init` the rewriter refuses, or a compound body.
     */
    public static Object fold(MezzeSet set, Object init, MezzeFunction folder,
                              com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare2(folder, "acc", "x");
        Object[] acc = {init};
        set.walkElems(element -> acc[0] = ctx.call2(callNode, acc[0], element));
        return acc[0];
    }

    // ==================== Conversion ====================

    @TruffleBoundary
    public static Object[] toArray(MezzeSet set) {
        return set.toArray();
    }

    @TruffleBoundary
    public static MezzeList toList(MezzeSet set) {
        long[] raw = set.elemsLongOrNull();
        if (raw != null) {
            return (MezzeList) MezzeList.ofLongs(raw);
        }
        return MezzeList.of(set.toArray());
    }

    // ==================== Predicate Operations ====================
    //
    // ALL FIVE WALK THE STORAGE, NOT THE ITERATOR, AND THAT IS THE WHOLE POINT.
    // `MezzeSet.iterator()` opens with `storage.toArray()`, so a
    // `for (Object e : set)` loop materialises the entire set — the array AND a
    // `Long` per element from the trie's `collect()` — before testing anything.
    // `MezzeSet.walkElemsUntil`'s javadoc already said "for `any`, `all`, `none`
    // and `find`"; it was built, overridden on both tries, exposed, and called
    // by nothing.
    //
    // MEASURED (`SetWalkProbe`, one 200 000-element LongTrieSetStorage, one JVM,
    // bytes allocated beside the time):
    //
    //   full walk, iterator        11 852 ps/elem   28.0 bytes/elem
    //   full walk, storage walk     2 375             0.0
    //   any EARLY-EXIT, iterator    2 054 ns/call    5 596 996 bytes/call
    //   any EARLY-EXIT, until           0 ns/call           28 bytes/call
    //
    // So the full walk is 5.0x, and an early exit is not a constant factor at
    // all: ~2 microseconds and 5.6 MB to answer what costs 28 bytes and no
    // measurable time. `any` over a set whose first element matches was doing
    // O(n) work and O(n) allocation for an O(1) answer.
    //
    // AND THIS DEFECT IS UNCONDITIONAL, unlike the map's key box in PERF-LOG
    // item 5, which only exists when the shared consumer site is megamorphic.
    // Polluting the call sites with eight distinct lambda classes moved these
    // numbers not at all (28.0 bytes/elem and 5 596 996 bytes/call either side)
    // because an array whose length is a runtime value, escaping into an
    // iterator object, is not a scalar-replacement candidate at any
    // polymorphism. That contrast is why both regimes are in the probe.
    //
    // A PREDICATE RESULT THAT IS NOT A BOOLEAN COUNTS AS FALSE, which is what
    // the loops below did by `result instanceof Boolean && (Boolean) result` and
    // is preserved exactly; the declared type keeps non-Booleans out anyway.

    public static boolean any(MezzeSet set, MezzeFunction predicate,
                              com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(predicate, "val");
        // walkElemsUntil returns false iff the predicate STOPPED it, so "keep
        // going while the element does not match" inverts into "found one".
        return !set.walkElemsUntil(element -> !isTrue(ctx.call1(callNode, element)));
    }

    public static boolean all(MezzeSet set, MezzeFunction predicate,
                              com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(predicate, "val");
        return set.walkElemsUntil(element -> isTrue(ctx.call1(callNode, element)));
    }

    public static boolean none(MezzeSet set, MezzeFunction predicate,
                               com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        return !any(set, predicate, callNode);
    }

    public static MezzeVariant find(MezzeSet set, MezzeFunction predicate,
                                    com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(predicate, "val");
        // One cell, written at most once — the match, if there is one. A
        // Predicate cannot assign a local, which is the same reason
        // `MapNatives.fold` carries its accumulator in an array.
        Object[] hit = new Object[1];
        boolean ranToEnd = set.walkElemsUntil(element -> {
            if (isTrue(ctx.call1(callNode, element))) {
                hit[0] = element;
                return false;   // stop: found it
            }
            return true;
        });
        return ranToEnd ? MezzeVariant.none() : MezzeVariant.some(hit[0]);
    }

    public static long count(MezzeSet set, MezzeFunction predicate,
                             com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(predicate, "val");
        // No early exit to be had — a count reads every element by definition —
        // so this takes the non-stopping walk and pays one accumulator cell.
        long[] cnt = {0L};
        set.walkElems(element -> {
            if (isTrue(ctx.call1(callNode, element))) cnt[0]++;
        });
        return cnt[0];
    }

    /** The predicate-result test the five loops above shared, in one place. */
    private static boolean isTrue(Object result) {
        return result instanceof Boolean b && b;
    }

    // ==================== ForEach ====================

    /** The storage walk; nothing here needs an element's index or an array. */
    public static Object forEach(MezzeSet set, MezzeFunction f,
                                 com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(f, "val");
        set.walkElems(element -> ctx.call1(callNode, element));
        return MezzeRecord.empty();
    }



    @TruffleBoundary
    public static Object sum(MezzeSet set) {
        // A set of Ints already stores them in a `long[]`; the iterator and
        // `toArray()` both hand back `Object`, so the generic walk below boxes
        // every element only to unbox it again one line later. MEASURED: that
        // boxing IS the set fold's remaining cost once the guest callback is
        // gone (7 447 ps/elem on `fuseall` kernel 7).
        if (set.storage() instanceof com.mezze.datastructures.set.LongTrieSetStorage ls) {
            try {
                return ls.sumLongs();
            } catch (ArithmeticException grows) {
                // the total left 64 bits: sum again in Int form below
            }
        }
        // EXACT (the growing Int): Longs and BigIntegers alike.
        Object[] total = {0L};
        set.walkElems(elem -> {
            if (elem instanceof Long || elem instanceof Integer || elem instanceof java.math.BigInteger) {
                total[0] = com.mezze.datastructures.util.ExactLong.add(total[0], elem instanceof Integer n ? (Object) (long) n : elem);
            }
        });
        return total[0];
    }

    @TruffleBoundary
    public static Object product(MezzeSet set) {
        if (set.isEmpty()) return 1L;
        Object[] result = {1L};
        set.walkElems(elem -> {
            if (elem instanceof Long || elem instanceof Integer || elem instanceof java.math.BigInteger) {
                result[0] = com.mezze.datastructures.util.ExactLong.multiply(result[0], elem instanceof Integer n ? (Object) (long) n : elem);
            }
        });
        return result[0];
    }

    // ==================== To Seq ====================

    @TruffleBoundary
    public static MezzeSeq toSeq(MezzeSet set) {
        // Raw longs where the storage has them: `MezzeSeq.fromLongs` has
        // primitive storage, so the boxes `toArray()` allocates would be built
        // and dropped. See `MezzeSet.elemsLongOrNull`.
        long[] raw = set.elemsLongOrNull();
        if (raw != null) {
            return MezzeSeq.fromLongs(raw);
        }
        return MezzeSeq.fromArray(set.toArray());
    }

    // ==================== Singleton ====================

    @TruffleBoundary
    public static MezzeSet singleton(Object element) {
        return MezzeSet.of(element);
    }

    // ==================== Additional Operations ====================

    public static MezzeVariant reduce(MezzeSet set, MezzeFunction f,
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

    public static MezzeVariant minBy(MezzeSet set, MezzeFunction f, MezzeFunction cmpFn,
                                     com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        if (set.isEmpty()) {
            return MezzeVariant.none();
        }
        var ctx = ScalarCall.prepare1(f, "val");
        var cmp = ScalarCall.prepare2(cmpFn, "a", "b");
        // [0] the winning element, [1] its key. Two cells because a Consumer
        // cannot assign a local; `null` key still means "nothing seen yet", as
        // the loop this replaces assumed.
        Object[] best = new Object[2];
        set.walkElems(elem -> {
            Object key = ctx.call1(callNode, elem);
            if (best[1] == null || cmp.callCmp(callNode, key, best[1]) < 0) {
                best[1] = key;
                best[0] = elem;
            }
        });
        return MezzeVariant.some(best[0]);
    }

    public static MezzeVariant maxBy(MezzeSet set, MezzeFunction f, MezzeFunction cmpFn,
                                     com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        if (set.isEmpty()) {
            return MezzeVariant.none();
        }
        var ctx = ScalarCall.prepare1(f, "val");
        var cmp = ScalarCall.prepare2(cmpFn, "a", "b");
        Object[] best = new Object[2];
        set.walkElems(elem -> {
            Object key = ctx.call1(callNode, elem);
            if (best[1] == null || cmp.callCmp(callNode, key, best[1]) > 0) {
                best[1] = key;
                best[0] = elem;
            }
        });
        return MezzeVariant.some(best[0]);
    }

    public static MezzeRecord partition(MezzeSet set, MezzeFunction predicate,
                                        com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(predicate, "val");
        // ONE WALK, AND EACH SIDE BUILT IN BULK. This did a PERSISTENT `add`
        // per element, so partitioning n elements paid n copy-on-write inserts
        // on top of materialising the set through the iterator first. The map's
        // `partition` was given exactly this treatment in the earlier bulk-build
        // sweep and was missed by it only because it returns a RECORD of two
        // collections rather than one.
        java.util.ArrayList<Object> pass = new java.util.ArrayList<>();
        java.util.ArrayList<Object> fail = new java.util.ArrayList<>();
        set.walkElems(elem -> {
            Object result = ctx.call1(callNode, elem);
            if (result instanceof Boolean b && b) pass.add(elem);
            else fail.add(elem);
        });
        return MezzeRecord.fromFields(
            new String[]{"pass", "fail"},
            new Object[]{
                MezzeSet.fromElements(pass.toArray(), pass.size()),
                MezzeSet.fromElements(fail.toArray(), fail.size()),
            }
        );
    }

    @TruffleBoundary
    public static double sumFloat(MezzeSet set) {
        double[] result = {0.0};
        set.walkElems(elem -> {
            if (elem instanceof Double d) {
                result[0] += d;
            } else if (elem instanceof Long l) {
                result[0] += l;
            }
        });
        return result[0];
    }

    @TruffleBoundary
    public static double productFloat(MezzeSet set) {
        double[] result = {1.0};
        set.walkElems(elem -> {
            if (elem instanceof Double d) {
                result[0] *= d;
            } else if (elem instanceof Long l) {
                result[0] *= l;
            }
        });
        return result[0];
    }


    // ==================== Task #20: Additional Operations ====================

    public static MezzeSet flatMap(MezzeSet set, MezzeFunction f,
                                   com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(f, "val");
        // The per-element `union` stays: it is already the structural merge
        // the union work made 3.6x, and replacing it with a flat collect would
        // rehash every element of every inner set.
        MezzeSet[] result = {MezzeSet.empty()};
        set.walkElems(elem -> {
            Object mapped = ctx.call1(callNode, elem);
            if (mapped instanceof MezzeSet innerSet) {
                // A small inner set goes in an element at a time: `union` costs the size of the ACCUMULATED
                // result, so one per element made flat_map quadratic — 153 us an element at 1e5 (miscops k2).
                if (innerSet.size() < result[0].size()) {
                    MezzeSet[] acc = {result[0]};
                    innerSet.walkElems(e -> acc[0] = acc[0].addObject(e));
                    result[0] = acc[0];
                } else {
                    result[0] = result[0].union(innerSet);
                }
            }
        });
        return result[0];
    }

    public static MezzeList groupBy(MezzeSet set, MezzeFunction keyFn,
                                    com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(keyFn, "val");
        java.util.LinkedHashMap<Object, java.util.ArrayList<Object>> groups = new java.util.LinkedHashMap<>();
        set.walkElems(elem -> {
            Object key = ctx.call1(callNode, elem);
            groups.computeIfAbsent(key, k -> new java.util.ArrayList<>()).add(elem);
        });
        Object[] result = new Object[groups.size()];
        int idx = 0;
        for (var entry : groups.entrySet()) {
            result[idx++] = MezzeRecord.wrapKeyValues(entry.getKey(), fromArray(entry.getValue().toArray()));
        }
        return MezzeList.of(result);
    }

    /** `group_by` under the key's own `Eq`/`Hash` — see SeqNatives.groupKeysWithEvidence. */
    public static MezzeList groupByWithEvidence(MezzeSet set, MezzeFunction keyFn,
                                                MezzeFunction hashFn, MezzeFunction eqFn,
                                                com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        ElementHashing hashing = ClosureHashing.of(hashFn, eqFn);
        if (hashing == null) return groupBy(set, keyFn, callNode);
        var ctx = ScalarCall.prepare1(keyFn, "val");
        java.util.ArrayList<Object> elems = new java.util.ArrayList<>();
        set.walkElems(elems::add);
        var groups = SeqNatives.groupKeysWithEvidence(elems, ctx, callNode, hashing);
        Object[] result = new Object[groups.size()];
        for (int i = 0; i < result.length; i++) {
            Object[] g = groups.get(i);
            result[i] = MezzeRecord.wrapKeyValues(g[0], fromArray(((java.util.ArrayList<?>) g[1]).toArray()));
        }
        return MezzeList.of(result);
    }

    /**
     * Elements in exactly one of the two sets.
     *
     * <p>THIS USED TO HAVE ITS OWN WALK AND REBUILD — both sides walked while
     * probing the other, survivors collected, then `fromElements` rehashing
     * every one — and that is why `set::symmetric_difference` did NOT move when
     * `set::union` became 3.6x faster: it never called
     * {@code MezzeSet.symmetricDifference} at all, so that method was dead code
     * for this path. The control not moving when the composition said it must
     * is what exposed it.
     *
     * <p>It delegates now, and the trie pair is answered structurally in one
     * pass by `LongTrieSetStorage.symmetricDifferenceWith`.
     */
    @TruffleBoundary
    public static MezzeSet symmetricDifference(MezzeSet s1, MezzeSet s2) {
        return s1.symmetricDifference(s2);
    }

    // ==================== Task #30: Collect Operations ====================

    /**
     * Apply a function that returns Option to each element and collect only the Some values.
     * Similar to flatMap but specifically for Option-returning functions.
     */
    /**
     * `filter_map` that collapses by the TARGET's equality — same reasoning as
     * {@link #mapWithEvidence}: the result's elements are `'b`, so the SOURCE's
     * instance says nothing about which of them are the same element.
     */
    @TruffleBoundary
    public static MezzeSet filterMapWithEvidence(MezzeSet set, MezzeFunction f,
                                                 MezzeFunction hashFn, MezzeFunction eqFn,
                                                 com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(f, "val");
        Object[] out = new Object[set.size()];
        int[] n = {0};
        set.walkElems(e -> {
            Object mapped = ctx.call1(callNode, e);
            if (mapped instanceof MezzeVariant v && v.isSome()) {
                out[n[0]++] = v.getPayloadFieldByName("val");
            }
        });
        ElementHashing hashing = ClosureHashing.of(hashFn, eqFn);
        if (hashing == null) return MezzeSet.fromElements(out, n[0]);
        // Only the filled prefix is the result, so the array is trimmed before
        // the storage buckets it — `fromElements` takes a count, this does not.
        Object[] kept = java.util.Arrays.copyOf(out, n[0]);
        return MezzeSet.fromStorage(EvidenceSetStorage.fromElements(kept, hashing));
    }

    public static MezzeSet filterMap(MezzeSet set, MezzeFunction f,
                                     com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(f, "val");
        Object[] out = new Object[set.size()];
        int[] n = {0};
        set.walkElems(e -> {
            Object mapped = ctx.call1(callNode, e);
            if (mapped instanceof MezzeVariant v && v.isSome()) {
                out[n[0]++] = v.getPayloadFieldByName("val");
            }
        });
        return MezzeSet.fromElements(out, n[0]);
    }

    /**
     * Filter elements and transform them in one pass, returning a Seq.
     * The function returns Option[B] - None filters out, Some(b) includes b.
     */
    public static Object[] collectArray(MezzeSet set, MezzeFunction f,
                                        com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(f, "val");
        java.util.ArrayList<Object> result = new java.util.ArrayList<>();
        set.walkElems(elem -> {
            Object mapped = ctx.call1(callNode, elem);
            if (mapped instanceof MezzeVariant v && v.isSome()) {
                result.add(v.getPayloadFieldByName("val"));
            }
        });
        return result.toArray();
    }

    /**
     * Like filterMap but returns a List for ordered result.
     */
    public static MezzeList collectList(MezzeSet set, MezzeFunction f,
                                        com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(f, "val");
        java.util.ArrayList<Object> result = new java.util.ArrayList<>();
        set.walkElems(elem -> {
            Object mapped = ctx.call1(callNode, elem);
            if (mapped instanceof MezzeVariant v && v.isSome()) {
                result.add(v.getPayloadFieldByName("val"));
            }
        });
        return MezzeList.of(result.toArray());
    }

    // ==================== SortedSet Conversions ====================

    /**
     * Convert Set to SortedSet, ordered by the element's `Ord`.
     *
     * <p>`set::to_sorted_set` used to say "elements must be comparable" in its
     * DOC COMMENT and carry no constraint, so nothing supplied the order and
     * the result was naturally ordered whatever that `Ord` said. See
     * known-bugs.md BUG 45.
     */
    @TruffleBoundary
    public static MezzeSortedSet toSortedSet(MezzeSet set, MezzeFunction cmpFn) {
        return SortedSetNatives.fromSet(set, cmpFn);
    }

    /**
     * Convert SortedSet to Set.
     */
    @TruffleBoundary
    public static MezzeSet fromSortedSet(MezzeSortedSet sortedSet) {
        return fromArray(SortedSetNatives.toArray(sortedSet));
    }
}
