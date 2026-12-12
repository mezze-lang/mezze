package com.mezze.datastructures.set;

import org.junit.jupiter.api.Test;

/**
 * A PROBE: does `MezzeSet.iterator()` really allocate the set before walking it?
 *
 * <p>THE PREDICTION, WRITTEN BEFORE THE NUMBERS. `MezzeSet.iterator()` opens
 * with {@code storage.toArray()}, so every {@code for (Object e : set)} in
 * `SetNatives` — eighteen operations, including `any`, `all`, `none`, `find` and
 * `count` — should allocate an n-element {@code Object[]} per call and throw it
 * away. `MezzeSortedSet.iterator()` walks its {@code Object[] elements} field by
 * index with no copy, and the two modules' natives are otherwise the same loop,
 * so the pair isolates the iterator.
 *
 * <p>Unlike the key box in `map::sum_values` — which measured 0.0 bytes/elem
 * because C2 scalar-replaces it — an array whose LENGTH IS A RUNTIME VALUE and
 * which escapes into an iterator object is not a scalar-replacement candidate.
 * So this one is expected to show real bytes. If it does not, the item is dead
 * and that is worth knowing for the price of this file; PERF-LOG item 5 is what
 * happens when the mechanism is assumed instead.
 *
 * <p>AND THE EARLY-EXIT CASE IS THE INTERESTING ONE. A predicate that is true of
 * the first element makes the answer O(1), but the copy is O(n) regardless — so
 * `anyViaIterator` should cost about as much as a full walk while
 * `anyViaForEachUntil` should cost almost nothing. That is an asymptotic claim,
 * not a constant factor, and it is what the bench case cannot show on its own.
 */
class SetWalkProbe {

    private static final int N = 200_000;
    private static final int REPS = 200;

    private static long allocatedBytes() {
        try {
            java.lang.management.ThreadMXBean bean =
                    java.lang.management.ManagementFactory.getThreadMXBean();
            if (bean instanceof com.sun.management.ThreadMXBean sun) {
                return sun.getCurrentThreadAllocatedBytes();
            }
        } catch (Throwable ignored) {
            // no counter on this JVM
        }
        return -1L;
    }

    /** Full walk through the iterator — what SetNatives.sum's fallback does. */
    private static long sumViaIterator(MezzeSet<Object> set) {
        long total = 0;
        for (Object e : set) {
            if (e instanceof Long l) total += l;
        }
        return total;
    }

    /** Full walk through the storage's own consumer walk. */
    private static long sumViaForEach(MezzeSet<Object> set) {
        long[] total = {0L};
        set.storage().forEach(e -> {
            if (e instanceof Long l) total[0] += l;
        });
        return total[0];
    }

    /** `any` as SetNatives spells it: the iterator, so the copy happens first. */
    private static boolean anyViaIterator(MezzeSet<Object> set) {
        for (Object e : set) {
            if (e instanceof Long l && l >= 0) return true;
        }
        return false;
    }

    /** `any` as the storage already supports it, stopping at the first element. */
    private static boolean anyViaForEachUntil(MezzeSet<Object> set) {
        // forEachUntil returns false iff the predicate stopped it.
        return !set.storage().forEachUntil(e -> !(e instanceof Long l && l >= 0));
    }

    /**
     * EIGHT DISTINCT LAMBDA CLASSES through the set's shared consumer walk.
     *
     * <p>NOT OPTIONAL, AND PERF-LOG ITEM 5 IS WHY. The map's key box measured
     * 0.0 bytes/elem in a probe run alone and 24.0 inside a full suite, because
     * a lone probe leaves the walk's {@code consumer.accept} monomorphic and C2
     * then scalar-replaces the allocation. `SetNatives` has eighteen
     * `for (Object e : set)` loops plus the storage walks, so a real program's
     * site is polymorphic. Measure both regimes or measure an artefact.
     *
     * <p>The iterator route's allocation should be INDIFFERENT to this — an
     * array whose length is a runtime value, escaping into an iterator object,
     * is not a scalar-replacement candidate — and that contrast is itself the
     * evidence that the two routes fail for different reasons.
     */
    private static long polluteCallSites(MezzeSet<Object> s) {
        long[] sink = {0L};
        for (int i = 0; i < 200; i++) {
            s.storage().forEach(e -> { if (e instanceof Long l) sink[0] += l; });
            s.storage().forEach(e -> { if (e instanceof Long l) sink[0] -= l; });
            s.storage().forEach(e -> { if (e instanceof Long l) sink[0] ^= l; });
            s.storage().forEach(e -> { if (e instanceof Long l) sink[0] += l >>> 1; });
            s.storage().forEach(e -> sink[0] += (e == null ? 0 : 1));
            s.storage().forEachUntil(e -> { sink[0]++; return true; });
            s.storage().forEachUntil(e -> { sink[0] += 2; return true; });
            s.storage().forEachUntil(e -> { sink[0] ^= 3; return true; });
        }
        return sink[0];
    }

    @Test
    void probe() {
        Object[] elems = new Object[N];
        long expected = 0;
        for (int i = 0; i < N; i++) {
            elems[i] = (long) i;
            expected += i;
        }
        MezzeSet<Object> s = MezzeSet.fromElements(elems, N);
        System.out.println("[probe] storage = " + s.storage().getClass().getSimpleName()
                + "  size = " + s.size());

        for (int i = 0; i < 20; i++) {
            if (sumViaIterator(s) != expected) throw new AssertionError("iterator sum wrong");
            if (sumViaForEach(s) != expected) throw new AssertionError("forEach sum wrong");
            if (!anyViaIterator(s)) throw new AssertionError("anyViaIterator wrong");
            if (!anyViaForEachUntil(s)) throw new AssertionError("anyViaForEachUntil wrong");
        }

        System.out.println("[probe] --- call sites FRESH ---");
        for (int pass = 1; pass <= 2; pass++) {
            timeFull("full walk, iterator (copies)  ", pass, s, true, expected);
            timeFull("full walk, storage.forEach    ", pass, s, false, expected);
            timeAny("any EARLY-EXIT, iterator      ", pass, s, true);
            timeAny("any EARLY-EXIT, forEachUntil  ", pass, s, false);
        }

        long poison = polluteCallSites(s);
        System.out.println("[probe] --- polluted with 8 distinct lambda classes"
                + " (sink=" + poison + ") ---");
        for (int i = 0; i < 20; i++) {
            if (sumViaIterator(s) != expected) throw new AssertionError("iterator sum wrong");
            if (sumViaForEach(s) != expected) throw new AssertionError("forEach sum wrong");
        }
        for (int pass = 1; pass <= 3; pass++) {
            timeFull("full walk, iterator (copies)  ", pass, s, true, expected);
            timeFull("full walk, storage.forEach    ", pass, s, false, expected);
            timeAny("any EARLY-EXIT, iterator      ", pass, s, true);
            timeAny("any EARLY-EXIT, forEachUntil  ", pass, s, false);
        }
    }

    private static void timeFull(String label, int pass, MezzeSet<Object> s,
                                 boolean viaIter, long expected) {
        long a0 = allocatedBytes(), t0 = System.nanoTime(), sink = 0;
        for (int i = 0; i < REPS; i++) sink += viaIter ? sumViaIterator(s) : sumViaForEach(s);
        long t1 = System.nanoTime(), a1 = allocatedBytes();
        if (sink != expected * REPS) throw new AssertionError(label + " wrong");
        emit(label, pass, a0, a1, t0, t1, (long) REPS * N);
    }

    private static void timeAny(String label, int pass, MezzeSet<Object> s, boolean viaIter) {
        long a0 = allocatedBytes(), t0 = System.nanoTime(), hits = 0;
        for (int i = 0; i < REPS; i++) {
            if (viaIter ? anyViaIterator(s) : anyViaForEachUntil(s)) hits++;
        }
        long t1 = System.nanoTime(), a1 = allocatedBytes();
        if (hits != REPS) throw new AssertionError(label + " wrong");
        // PER CALL, not per element: an early-exit `any` does O(1) logical work,
        // so dividing by the element count would hide the copy it still pays.
        emitPerCall(label, pass, a0, a1, t0, t1, REPS);
    }

    private static void emit(String label, int pass, long a0, long a1,
                             long t0, long t1, long elems) {
        String alloc = (a0 < 0 || a1 < 0) ? "n/a"
                : String.format("%.1f bytes/elem", (double) (a1 - a0) / elems);
        System.out.printf("[probe] pass %d  %s  %7d ps/elem   %s%n",
                pass, label, (t1 - t0) * 1000L / elems, alloc);
    }

    private static void emitPerCall(String label, int pass, long a0, long a1,
                                    long t0, long t1, long calls) {
        String alloc = (a0 < 0 || a1 < 0) ? "n/a"
                : String.format("%.0f bytes/call", (double) (a1 - a0) / calls);
        System.out.printf("[probe] pass %d  %s  %7d ns/call   %s%n",
                pass, label, (t1 - t0) / calls / 1000, alloc);
    }
}
