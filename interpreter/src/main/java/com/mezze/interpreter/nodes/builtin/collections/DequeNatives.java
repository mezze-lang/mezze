package com.mezze.interpreter.nodes.builtin.collections;

import com.mezze.datastructures.deque.MezzeDeque;
import com.mezze.datastructures.map.MezzeMap;
import com.mezze.datastructures.list.MezzeList;
import com.mezze.datastructures.seq.MezzeSeq;
import com.mezze.datastructures.set.ElementHashing;
import com.mezze.datastructures.set.MezzeSet;
import com.mezze.datastructures.sorted.MezzeSortedMap;
import com.mezze.datastructures.sorted.MezzeSortedSet;
import com.mezze.interpreter.values.*;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;

/**
 * Native Deque operations - ULTRA PERFORMANT.
 *
 * Deque uses MezzeDeque with persistent semantics.
 * Backed by datastructures module ring buffer with O(1) operations on both ends.
 * All operations are immutable (return new deques).
 */
public final class DequeNatives {
    /** `{ fst, snd }`, hoisted: this was allocated per call. Names from
     *  {@link com.mezze.language.truffleir.NativeHofNames} so a rename reaches every spelling. */
    private static final String[] FIELD_FST_SND =
        {com.mezze.language.truffleir.NativeHofNames.PAIR_FST, com.mezze.language.truffleir.NativeHofNames.PAIR_SND};


    private DequeNatives() {}

    // ==================== Factory Operations ====================

    public static MezzeDeque<Object> empty() {
        return MezzeDeque.empty();
    }

    @TruffleBoundary
    public static MezzeDeque<Object> singleton(Object element) {
        return MezzeDeque.of(element);
    }

    @TruffleBoundary
    public static MezzeDeque<Object> fromList(MezzeList list) {
        MezzeDeque<Object> result = MezzeDeque.empty();
        for (Object elem : list) {
            result = result.pushBack(elem);
        }
        return result;
    }

    // ==================== Basic Operations ====================

    public static long length(MezzeDeque<Object> deque) {
        return deque.size();
    }

    public static boolean isEmpty(MezzeDeque<Object> deque) {
        return deque.isEmpty();
    }

    @TruffleBoundary
    public static MezzeDeque<Object> pushFront(MezzeDeque<Object> deque, Object element) {
        return deque.pushFront(element);
    }

    @TruffleBoundary
    public static MezzeDeque<Object> pushBack(MezzeDeque<Object> deque, Object element) {
        return deque.pushBack(element);
    }

    /**
     * Pop from front - returns Option { head: T, tail: Deque[T] }.
     * Returns None if empty, Some { val = { head, tail } } otherwise.
     */
    @TruffleBoundary
    public static MezzeVariant popFront(MezzeDeque<Object> deque) {
        if (deque.isEmpty()) {
            return MezzeVariant.none();
        }
        MezzeDeque.PopResult<Object> result = deque.popFront();
        MezzeRecord record = MezzeRecord.fromFields(
            new String[]{"head", "tail"}, new Object[]{result.element(), result.rest()}
        );
        return MezzeVariant.some(record);
    }

    /**
     * Pop from back - returns Option { init: Deque[T], last: T }.
     * Returns None if empty, Some { val = { init, last } } otherwise.
     */
    @TruffleBoundary
    public static MezzeVariant popBack(MezzeDeque<Object> deque) {
        if (deque.isEmpty()) {
            return MezzeVariant.none();
        }
        MezzeDeque.PopResult<Object> result = deque.popBack();
        MezzeRecord record = MezzeRecord.fromFields(
            new String[]{"init", "last"}, new Object[]{result.rest(), result.element()}
        );
        return MezzeVariant.some(record);
    }

    @TruffleBoundary
    public static MezzeVariant peekFront(MezzeDeque<Object> deque) {
        if (deque.isEmpty()) {
            return MezzeVariant.none();
        }
        return MezzeVariant.some(deque.peekFront());
    }

    @TruffleBoundary
    public static MezzeVariant peekBack(MezzeDeque<Object> deque) {
        if (deque.isEmpty()) {
            return MezzeVariant.none();
        }
        return MezzeVariant.some(deque.peekBack());
    }

    // ==================== Transform Operations ====================

    @TruffleBoundary
    public static MezzeDeque reverse(MezzeDeque deque) {
        return deque.reverse();
    }

    public static MezzeDeque map(MezzeDeque deque, MezzeFunction mapper,
                                 com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(mapper, "x");
        MezzeDeque result = MezzeDeque.empty();
        for (Object element : deque) {
            Object mapped = ctx.call1(callNode, element);
            result = result.pushBack(mapped);
        }
        return result;
    }

    public static MezzeDeque filter(MezzeDeque deque, MezzeFunction predicate,
                                    com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(predicate, "x");
        MezzeDeque result = MezzeDeque.empty();
        for (Object element : deque) {
            Object res = ctx.call1(callNode, element);
            if (res instanceof Boolean && (Boolean) res) {
                result = result.pushBack(element);
            }
        }
        return result;
    }

    /**
     * Uses ScalarCall for zero-alloc scalar bypass on the hot path.
     */
    public static Object fold(MezzeDeque deque, Object init, MezzeFunction folder,
                              com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare2(folder, "acc", "x");
        Object acc = init;
        for (Object element : deque) {
            acc = ctx.call2(callNode, acc, element);
        }
        return acc;
    }

    // ==================== Concat ====================

    @TruffleBoundary
    public static MezzeDeque concat(MezzeDeque deque1, MezzeDeque deque2) {
        return deque1.concat(deque2);
    }

    // ==================== Equality & Comparison ====================

    /**
     * Element-wise equality, each pair compared by the ELEMENT'S OWN `eq`.
     *
     * `deque1.equals(deque2)` compared the runtime representation, which is right
     * only when the element's equality is the derived structural one. A newtype
     * whose `Eq` compares mod 10 has `P.(1) == P.(11)`, and a newtype erases to its
     * payload, so the structural compare saw `1` and `11` and answered false where
     * the element type says true — silently, with no crash. `compare` below has
     * always threaded the element's comparator; this is its missing counterpart.
     */
    @TruffleBoundary
    public static boolean equals(MezzeDeque deque1, MezzeDeque deque2, MezzeFunction eqFn,
                                 com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        if (deque1.size() != deque2.size()) return false;
        var ctx = ScalarCall.prepare2(eqFn, "a", "b");
        for (int i = 0; i < deque1.size(); i++) {
            Object result = ctx.call2(callNode, deque1.get(i), deque2.get(i));
            if (!(result instanceof Boolean bool) || !bool) {
                return false;
            }
        }
        return true;
    }

    /**
     * Lexicographic comparison returning -1, 0, or 1.
     */
    @TruffleBoundary
    public static long compare(MezzeDeque deque1, MezzeDeque deque2, MezzeFunction cmpFn, com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var cmpCall = ScalarCall.prepare2(cmpFn, "a", "b");
        int minLen = Math.min(deque1.size(), deque2.size());
        for (int i = 0; i < minLen; i++) {
            int cmp = cmpCall.callCmp(callNode, deque1.get(i), deque2.get(i));
            if (cmp != 0) {
                return cmp < 0 ? -1L : 1L;
            }
        }
        return Integer.compare(deque1.size(), deque2.size());
    }


    // ==================== Conversion ====================

    @TruffleBoundary
    public static MezzeList toList(MezzeDeque deque) {
        return MezzeList.of(deque.toArray());
    }

    @TruffleBoundary
    public static Object[] toArray(MezzeDeque deque) {
        return deque.toArray();
    }


    // ==================== Predicate Operations ====================

    public static boolean any(MezzeDeque deque, MezzeFunction predicate,
                              com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(predicate, "x");
        for (Object element : deque) {
            Object result = ctx.call1(callNode, element);
            if (result instanceof Boolean && (Boolean) result) {
                return true;
            }
        }
        return false;
    }

    public static boolean all(MezzeDeque deque, MezzeFunction predicate,
                              com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(predicate, "x");
        for (Object element : deque) {
            Object result = ctx.call1(callNode, element);
            if (!(result instanceof Boolean) || !(Boolean) result) {
                return false;
            }
        }
        return true;
    }

    public static boolean none(MezzeDeque deque, MezzeFunction predicate,
                               com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        return !any(deque, predicate, callNode);
    }

    public static MezzeVariant find(MezzeDeque deque, MezzeFunction predicate,
                                    com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(predicate, "x");
        for (Object element : deque) {
            Object result = ctx.call1(callNode, element);
            if (result instanceof Boolean && (Boolean) result) {
                return MezzeVariant.some(element);
            }
        }
        return MezzeVariant.none();
    }

    public static long count(MezzeDeque deque, MezzeFunction predicate,
                             com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(predicate, "x");
        long cnt = 0;
        for (Object element : deque) {
            Object result = ctx.call1(callNode, element);
            if (result instanceof Boolean && (Boolean) result) {
                cnt++;
            }
        }
        return cnt;
    }



    @TruffleBoundary
    public static long sum(MezzeDeque deque) {
        long total = 0;
        for (Object elem : deque) {
            if (elem instanceof Long l) total += l;
            else if (elem instanceof Integer n) total += n;
        }
        return total;
    }

    @TruffleBoundary
    public static long product(MezzeDeque deque) {
        if (deque.isEmpty()) return 1L;
        long result = 1;
        for (Object elem : deque) {
            if (elem instanceof Long l) result *= l;
            else if (elem instanceof Integer n) result *= n;
        }
        return result;
    }


    // ==================== To Seq ====================

    @TruffleBoundary
    public static MezzeSeq toSeq(MezzeDeque deque) {
        return MezzeSeq.fromArray(deque.toArray());
    }

    // ==================== From Seq ====================

    @TruffleBoundary
    public static MezzeDeque fromSeq(MezzeSeq seq) {
        MezzeDeque result = MezzeDeque.empty();
        for (int i = 0; i < seq.size(); i++) {
            result = result.pushBack(seq.get(i));
        }
        return result;
    }

    // ==================== Additional Operations ====================

    public static MezzeVariant reduce(MezzeDeque deque, MezzeFunction f,
                                      com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        if (deque.isEmpty()) {
            return MezzeVariant.none();
        }
        var ctx = ScalarCall.prepare2(f, "acc", "x");
        java.util.Iterator<Object> iter = deque.iterator();
        Object acc = iter.next();
        while (iter.hasNext()) {
            acc = ctx.call2(callNode, acc, iter.next());
        }
        return MezzeVariant.some(acc);
    }

    public static MezzeDeque flatMap(MezzeDeque deque, MezzeFunction f,
                                     com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(f, "val");
        MezzeDeque result = MezzeDeque.empty();
        for (Object elem : deque) {
            Object mapped = ctx.call1(callNode, elem);
            if (mapped instanceof MezzeDeque mappedDeque) {
                for (Object item : mappedDeque) {
                    result = result.pushBack(item);
                }
            }
        }
        return result;
    }

    public static MezzeRecord partition(MezzeDeque deque, MezzeFunction predicate,
                                        com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(predicate, "val");
        MezzeDeque passDeque = MezzeDeque.empty();
        MezzeDeque failDeque = MezzeDeque.empty();
        for (Object elem : deque) {
            Object result = ctx.call1(callNode, elem);
            if (result instanceof Boolean && (Boolean) result) {
                passDeque = passDeque.pushBack(elem);
            } else {
                failDeque = failDeque.pushBack(elem);
            }
        }
        return MezzeRecord.fromFields(
            new String[]{"pass", "fail"},
            new Object[]{passDeque, failDeque}
        );
    }

    @TruffleBoundary
    public static MezzeDeque take(MezzeDeque deque, long n) {
        return deque.take((int) n);
    }

    @TruffleBoundary
    public static MezzeDeque drop(MezzeDeque deque, long n) {
        return deque.drop((int) n);
    }

    /**
     * `unique` under the ELEMENT's own hash and equality.
     *
     * <p>The plain {@link #unique} below de-duplicates through a
     * {@code LinkedHashSet}, i.e. by Java {@code hashCode}/{@code equals}. For a
     * newtype or record whose `Eq` the author wrote, that is the wrong question:
     * two values that author calls one element are represented differently, so
     * structural bucketing never puts them in the same bucket to compare, and
     * both survive. `list::unique` and `seq::unique` were already fixed this
     * way; this is their sibling, and it was the only one left.
     *
     * <p>{@link ClosureHashing} supplies the pair or nothing: null means the
     * instances are derived and the structural walk below is already right.
     *
     * <p>An open-addressed table of INDICES rather than a wrapper per element,
     * so the author's `hash` runs once per element and the author's `eq` only
     * when two land in the same slot. Same shape as
     * {@code ListNatives.uniqueWithEvidence}.
     */
    @TruffleBoundary
    public static MezzeDeque uniqueWithEvidence(MezzeDeque deque, MezzeFunction hashFn,
                                                MezzeFunction eqFn) {
        ElementHashing hashing = ClosureHashing.of(hashFn, eqFn);
        if (hashing == null) return unique(deque);

        Object[] src = deque.toArray();
        int n = src.length;
        if (n <= 1) return deque;

        int cap = Integer.highestOneBit(Math.max(4, n)) << 2;   // load factor <= 0.5
        int mask = cap - 1;
        int[] slots = new int[cap];          // 0 = empty, else 1 + index into out
        int[] hashes = new int[n];
        Object[] out = new Object[n];
        int kept = 0;

        for (int i = 0; i < n; i++) {
            Object elem = src[i];
            int h = hashing.hashOf(elem);
            int slot = (h ^ (h >>> 16)) & mask;
            boolean duplicate = false;
            while (slots[slot] != 0) {
                int at = slots[slot] - 1;
                // The stored hash is checked first so the author's `eq` runs
                // only for a genuine collision, not for every probe.
                if (hashes[at] == h && hashing.eq(out[at], elem)) {
                    duplicate = true;
                    break;
                }
                slot = (slot + 1) & mask;
            }
            if (!duplicate) {
                hashes[kept] = h;
                out[kept] = elem;
                slots[slot] = kept + 1;
                kept++;
            }
        }

        if (kept == n) return deque;
        MezzeDeque result = MezzeDeque.empty();
        for (int i = 0; i < kept; i++) result = result.pushBack(out[i]);
        return result;
    }

    @TruffleBoundary
    public static MezzeDeque unique(MezzeDeque deque) {
        java.util.LinkedHashSet<Object> seen = new java.util.LinkedHashSet<>();
        for (Object elem : deque) {
            seen.add(elem);
        }
        MezzeDeque result = MezzeDeque.empty();
        for (Object elem : seen) {
            result = result.pushBack(elem);
        }
        return result;
    }

    @TruffleBoundary
    @SuppressWarnings("unchecked")
    public static MezzeDeque sort(MezzeDeque deque) {
        if (deque.size() <= 1) return deque;

        Object[] arr = deque.toArray();

        java.util.Arrays.sort(arr, (a, b) -> {
            if (a instanceof Long && b instanceof Long) {
                return Long.compare((Long) a, (Long) b);
            }
            if (a instanceof Double && b instanceof Double) {
                return Double.compare((Double) a, (Double) b);
            }
            if (a instanceof String && b instanceof String) {
                return ((String) a).compareTo((String) b);
            }
            return 0;
        });

        MezzeDeque result = MezzeDeque.empty();
        for (Object elem : arr) {
            result = result.pushBack(elem);
        }
        return result;
    }

    @TruffleBoundary
    public static double sumFloat(MezzeDeque deque) {
        double result = 0.0;
        for (Object elem : deque) {
            if (elem instanceof Double) {
                result += (Double) elem;
            } else if (elem instanceof Long) {
                result += (Long) elem;
            }
        }
        return result;
    }

    @TruffleBoundary
    public static double productFloat(MezzeDeque deque) {
        double result = 1.0;
        for (Object elem : deque) {
            if (elem instanceof Double) {
                result *= (Double) elem;
            } else if (elem instanceof Long) {
                result *= (Long) elem;
            }
        }
        return result;
    }

    // ==================== Min/Max By ====================

    public static MezzeVariant minBy(MezzeDeque deque, MezzeFunction f, MezzeFunction cmpFn,
                                     com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        if (deque.isEmpty()) return MezzeVariant.none();
        var ctx = ScalarCall.prepare1(f, "val");
        var cmp = ScalarCall.prepare2(cmpFn, "a", "b");
        Object minElem = null;
        Object minKey = null;
        for (Object elem : deque) {
            Object key = ctx.call1(callNode, elem);
            if (minKey == null || cmp.callCmp(callNode, key, minKey) < 0) {
                minKey = key;
                minElem = elem;
            }
        }
        return MezzeVariant.some(minElem);
    }

    public static MezzeVariant maxBy(MezzeDeque deque, MezzeFunction f, MezzeFunction cmpFn,
                                     com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        if (deque.isEmpty()) return MezzeVariant.none();
        var ctx = ScalarCall.prepare1(f, "val");
        var cmp = ScalarCall.prepare2(cmpFn, "a", "b");
        Object maxElem = null;
        Object maxKey = null;
        for (Object elem : deque) {
            Object key = ctx.call1(callNode, elem);
            if (maxKey == null || cmp.callCmp(callNode, key, maxKey) > 0) {
                maxKey = key;
                maxElem = elem;
            }
        }
        return MezzeVariant.some(maxElem);
    }

    // ==================== Indexed Access ====================

    @TruffleBoundary
    /**
     * Indexed access, in O(1).
     *
     * <p>This used to WALK THE ITERATOR to the index, which made it O(n) for an
     * operation the structure supports in constant time: a Deque is a ring
     * buffer, and {@code MezzeDeque.get(int)} is one bounds check and
     * {@code buffer[(head + index) & mask]}. The cost showed up as a slope —
     * `bench/cases/dsmore` measured 71 933 / 221 294 / 839 410 ps at 250 /
     * 1 000 / 4 000 elements, which is linear in the size of the deque for a
     * lookup by position.
     *
     * <p>Every other iterating native in this file visits each element because
     * its answer depends on all of them. This one never did.
     */
    public static MezzeVariant get(MezzeDeque deque, long index) {
        if (index < 0 || index >= deque.size()) {
            return MezzeVariant.none();
        }
        return MezzeVariant.some(deque.get((int) index));
    }

    @TruffleBoundary
    public static MezzeDeque slice(MezzeDeque deque, long start, long end) {
        MezzeDeque result = MezzeDeque.empty();
        int i = 0;
        for (Object elem : deque) {
            if (i >= start && i < end) {
                result = result.pushBack(elem);
            }
            if (i >= end) break;
            i++;
        }
        return result;
    }


    public static MezzeVariant findIndex(MezzeDeque deque, MezzeFunction predicate,
                                         com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(predicate, "val");
        int i = 0;
        for (Object elem : deque) {
            Object result = ctx.call1(callNode, elem);
            if (result instanceof Boolean && (Boolean) result) {
                return MezzeVariant.some((long) i);
            }
            i++;
        }
        return MezzeVariant.none();
    }

    // ==================== Slicing Operations ====================

    public static MezzeDeque takeWhile(MezzeDeque deque, MezzeFunction predicate,
                                       com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(predicate, "val");
        MezzeDeque result = MezzeDeque.empty();
        for (Object elem : deque) {
            Object res = ctx.call1(callNode, elem);
            if (res instanceof Boolean && (Boolean) res) {
                result = result.pushBack(elem);
            } else {
                break;
            }
        }
        return result;
    }

    public static MezzeDeque dropWhile(MezzeDeque deque, MezzeFunction predicate,
                                       com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(predicate, "val");
        MezzeDeque result = MezzeDeque.empty();
        boolean dropping = true;
        for (Object elem : deque) {
            if (dropping) {
                Object res = ctx.call1(callNode, elem);
                if (!(res instanceof Boolean) || !(Boolean) res) {
                    dropping = false;
                    result = result.pushBack(elem);
                }
            } else {
                result = result.pushBack(elem);
            }
        }
        return result;
    }

    @TruffleBoundary
    public static MezzeRecord splitAt(MezzeDeque deque, long index) {
        MezzeDeque left = MezzeDeque.empty();
        MezzeDeque right = MezzeDeque.empty();
        int i = 0;
        for (Object elem : deque) {
            if (i < index) {
                left = left.pushBack(elem);
            } else {
                right = right.pushBack(elem);
            }
            i++;
        }
        return MezzeRecord.fromFields(
            new String[]{"l", "r"},
            new Object[]{left, right}
        );
    }

    public static MezzeRecord span(MezzeDeque deque, MezzeFunction predicate,
                                   com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(predicate, "val");
        MezzeDeque left = MezzeDeque.empty();
        MezzeDeque right = MezzeDeque.empty();
        boolean inLeft = true;
        for (Object elem : deque) {
            if (inLeft) {
                Object res = ctx.call1(callNode, elem);
                if (res instanceof Boolean && (Boolean) res) {
                    left = left.pushBack(elem);
                } else {
                    inLeft = false;
                    right = right.pushBack(elem);
                }
            } else {
                right = right.pushBack(elem);
            }
        }
        return MezzeRecord.fromFields(
            new String[]{"l", "r"},
            new Object[]{left, right}
        );
    }

    // ==================== Transformation Operations ====================

    public static MezzeDeque scan(MezzeDeque deque, Object init, MezzeFunction f,
                                  com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare2(f, "acc", "x");
        MezzeDeque result = MezzeDeque.empty();
        Object acc = init;
        result = result.pushBack(acc);
        for (Object elem : deque) {
            acc = ctx.call2(callNode, acc, elem);
            result = result.pushBack(acc);
        }
        return result;
    }

    @TruffleBoundary
    public static MezzeDeque dedup(MezzeDeque deque, MezzeFunction eqFn, com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var eq = ScalarCall.prepare2(eqFn, "a", "b");
        MezzeDeque result = MezzeDeque.empty();
        Object prev = null;
        boolean first = true;
        for (Object elem : deque) {
            if (first || !eq.callEq(callNode, elem, prev)) {
                result = result.pushBack(elem);
                prev = elem;
                first = false;
            }
        }
        return result;
    }

    public static MezzeDeque dedupBy(MezzeDeque deque, MezzeFunction f, MezzeFunction eqFn,
                                     com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(f, "val");
        var eq = ScalarCall.prepare2(eqFn, "a", "b");
        MezzeDeque result = MezzeDeque.empty();
        Object prevKey = null;
        boolean first = true;
        for (Object elem : deque) {
            Object key = ctx.call1(callNode, elem);
            if (first || !eq.callEq(callNode, key, prevKey)) {
                result = result.pushBack(elem);
                prevKey = key;
                first = false;
            }
        }
        return result;
    }

    @TruffleBoundary
    public static MezzeDeque intersperse(MezzeDeque deque, Object sep) {
        MezzeDeque result = MezzeDeque.empty();
        boolean first = true;
        for (Object elem : deque) {
            if (!first) {
                result = result.pushBack(sep);
            }
            result = result.pushBack(elem);
            first = false;
        }
        return result;
    }

    // ==================== Combining Operations ====================

    @TruffleBoundary
    public static MezzeDeque zip(MezzeDeque d1, MezzeDeque d2) {
        MezzeDeque result = MezzeDeque.empty();
        java.util.Iterator<Object> it1 = d1.iterator();
        java.util.Iterator<Object> it2 = d2.iterator();
        while (it1.hasNext() && it2.hasNext()) {
            result = result.pushBack(MezzeRecord.wrapFstSnd(it1.next(), it2.next()));
        }
        return result;
    }

    @TruffleBoundary
    public static MezzeDeque zipWithIndex(MezzeDeque deque) {
        MezzeDeque result = MezzeDeque.empty();
        long idx = 0;
        for (Object elem : deque) {
            result = result.pushBack(MezzeRecord.wrapValIdx(elem, idx));
            idx++;
        }
        return result;
    }

    @TruffleBoundary
    public static MezzeDeque rotateLeft(MezzeDeque deque, long n) {
        if (deque.isEmpty()) return deque;
        int size = deque.size();
        int shift = (int) (n % size);
        if (shift < 0) shift += size;
        if (shift == 0) return deque;

        Object[] arr = deque.toArray();
        MezzeDeque result = MezzeDeque.empty();
        for (int i = 0; i < size; i++) {
            result = result.pushBack(arr[(i + shift) % size]);
        }
        return result;
    }

    @TruffleBoundary
    public static MezzeDeque rotateRight(MezzeDeque deque, long n) {
        return rotateLeft(deque, -n);
    }


    // ==================== Cross-Collection Conversions ====================

    @TruffleBoundary
    public static MezzeSet toSet(MezzeDeque deque) {
        // One bulk build, not a persistent add per element (MezzeSet.fromElements):
        // 73 760 ps an element at 20 000 (`bench/cases/dequeops`, 2026-12-19).
        Object[] es = new Object[deque.size()];
        int n = 0;
        for (Object elem : deque) es[n++] = elem;
        return MezzeSet.fromElements(es, n);
    }

    @TruffleBoundary
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static MezzeSortedSet toSortedSet(MezzeDeque deque, MezzeFunction cmpFn) {
        // The order comes from the caller — see SeqNatives.toSortedSet.
        // One sort, not an insert per element into a flat sorted array (fromUnsorted).
        Object[] es = new Object[deque.size()];
        int n = 0;
        for (Object elem : deque) es[n++] = elem;
        return MezzeSortedSet.fromUnsorted(es, n, ElementComparator.of(cmpFn));
    }

    @TruffleBoundary
    public static MezzeMap toMap(MezzeDeque deque) {
        // Expects deque of {k, v} records.
        // One pass through the trie builder, not a persistent put per entry (MapNatives.buildMap).
        int size = deque.size();
        Object[] ks = new Object[size];
        Object[] vs = new Object[size];
        int n = 0;
        for (Object elem : deque) {
            if (elem instanceof MezzeRecord rec) {
                int keyIdx = rec.getFieldIndex("k");
                int valIdx = rec.getFieldIndex("v");
                if (keyIdx >= 0 && valIdx >= 0) {
                    ks[n] = rec.getField(keyIdx);
                    vs[n] = rec.getField(valIdx);
                    n++;
                }
            }
        }
        return MapNatives.buildMap(ks, vs, n, null);
    }

    @TruffleBoundary
    public static MezzeSortedMap toSortedMap(MezzeDeque deque, MezzeFunction cmpFn) {
        // Expects deque of {k, v} records.
        // One sort, not one insert per entry: see MezzeSortedMap.fromUnsorted.
        int size = deque.size();
        Object[] ks = new Object[size];
        Object[] vs = new Object[size];
        int n = 0;
        for (Object elem : deque) {
            if (elem instanceof MezzeRecord rec) {
                int keyIdx = rec.getFieldIndex("k");
                int valIdx = rec.getFieldIndex("v");
                if (keyIdx >= 0 && valIdx >= 0) {
                    ks[n] = rec.getField(keyIdx);
                    vs[n] = rec.getField(valIdx);
                    n++;
                }
            }
        }
        return MezzeSortedMap.fromUnsorted(ks, vs, n, ElementComparator.of(cmpFn));
    }

    @TruffleBoundary
    public static MezzeDeque fromSet(MezzeSet set) {
        MezzeDeque result = MezzeDeque.empty();
        for (Object elem : set) {
            result = result.pushBack(elem);
        }
        return result;
    }

    @TruffleBoundary
    public static MezzeDeque fromSortedSet(MezzeSortedSet set) {
        MezzeDeque result = MezzeDeque.empty();
        for (Object elem : set) {
            result = result.pushBack(elem);
        }
        return result;
    }

    @TruffleBoundary
    public static MezzeDeque fromMap(MezzeMap map) {
        // Returns deque of {k, v} records
        MezzeDeque result = MezzeDeque.empty();
        for (MezzeMap.Entry entry : (Iterable<MezzeMap.Entry>) (Object) map) {
            MezzeRecord rec = MezzeRecord.wrapKV(entry.key(), entry.value());
            result = result.pushBack(rec);
        }
        return result;
    }

    @TruffleBoundary
    public static MezzeDeque fromSortedMap(MezzeSortedMap map) {
        // Returns deque of {k, v} records (in sorted key order)
        MezzeDeque result = MezzeDeque.empty();
        for (Object entryObj : map.rawEntries()) {
            MezzeSortedMap.RawEntry entry = (MezzeSortedMap.RawEntry) entryObj;
            MezzeRecord rec = MezzeRecord.wrapKV(entry.key(), entry.value());
            result = result.pushBack(rec);
        }
        return result;
    }

    // ── forEach / first / last ──────────────────────────────────

    public static MezzeRecord forEach(MezzeDeque deque, MezzeFunction fn,
                                      com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
        var ctx = ScalarCall.prepare1(fn, "x");
        for (Object element : deque) {
            ctx.call1(callNode, element);
        }
        return MezzeRecord.empty();
    }

    @TruffleBoundary
    public static MezzeVariant first(MezzeDeque deque) {
        if (deque.isEmpty()) {
            return MezzeVariant.none();
        }
        return MezzeVariant.some(deque.peekFront());
    }

    @TruffleBoundary
    public static MezzeVariant last(MezzeDeque deque) {
        if (deque.isEmpty()) {
            return MezzeVariant.none();
        }
        return MezzeVariant.some(deque.peekBack());
    }
}
