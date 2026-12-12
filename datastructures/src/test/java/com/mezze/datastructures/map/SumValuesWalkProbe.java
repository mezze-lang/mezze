package com.mezze.datastructures.map;

import org.junit.jupiter.api.Test;

/**
 * A PROBE, NOT A TEST of timing — it asserts answers and prints costs.
 *
 * <p>WHAT IT SETTLES. `collfold` reads the map's value sum ~7x the sorted map's,
 * and the suspected cause was `LongTrieMapStorage.walk` boxing a key per entry
 * with `Long.valueOf` to fill a {@code BiConsumer} whose first argument a value
 * sum discards. Replacing that walk with a key-free one
 * ({@link MapStorage#sumLongValues()}) measured only 1.02x through `ab.sh`.
 *
 * <p>AN EARLIER VERSION OF THIS FILE "REFUTED" THE BOX BY MEASURING 0.0
 * bytes/elem ON BOTH ROUTES — and that was an artifact of how it was invoked.
 * Run alone (`--tests '*SumValuesWalkProbe*'`) it reports 0.0; run inside the
 * full `:datastructures:test`, with 817 tests ahead of it, the SAME code reports
 * **24.0 bytes/elem** on the forEach route, which is exactly one
 * {@code java.lang.Long} (12-byte header + 8-byte payload, padded to 24) per
 * entry. Allocation does not care about CPU load, so that is not noise.
 *
 * <p>THE SUSPECT IS CALL-SITE POLYMORPHISM, and a probe that gives opposite
 * answers depending on the gradle filter used to run it is worthless as
 * evidence. So this version proves it inside ONE process: time both routes with
 * the walk's {@code consumer.accept} site fresh, then feed that site several
 * DISTINCT lambda identities, then time both routes again. Distinct lambda
 * expressions are distinct classes, so the site goes from monomorphic to
 * megamorphic without one line of the measured code changing.
 *
 * <p>If forEach's allocation goes 0.0 -> ~24.0 across the pollution boundary and
 * sumLongValues stays at 0.0, the box is real whenever a program uses more than
 * one whole-map operation — which is every real program, because
 * {@code MapStorage.forEach} is the shared walk for filter, map_values, count,
 * any, all, none, merge, partition, fold and sum_values. It would also explain
 * the 1.02x: `ab.sh` runs ONE KERNEL PER PROCESS, so the `collfold` binary only
 * ever reaches `map::sum_values` and its site stays monomorphic.
 */
class SumValuesWalkProbe {

    private static final int N = 200_000;
    private static final int REPS = 200;

    /** The route `MapNatives.sumValues` used: BiConsumer + long[1] accumulator. */
    private static long viaForEach(MapStorage storage) {
        long[] total = {0L};
        storage.forEach((k, v) -> {
            if (v instanceof Long l) total[0] += l;
            else if (v instanceof Integer n) total[0] += n;
        });
        return total[0];
    }

    private static long allocatedBytes() {
        try {
            java.lang.management.ThreadMXBean bean =
                    java.lang.management.ManagementFactory.getThreadMXBean();
            if (bean instanceof com.sun.management.ThreadMXBean sun) {
                return sun.getCurrentThreadAllocatedBytes();
            }
        } catch (Throwable ignored) {
            // no allocation counter on this JVM — reported as n/a
        }
        return -1L;
    }

    /**
     * EIGHT DISTINCT LAMBDA CLASSES through the same walk. Each is a separate
     * lambda EXPRESSION, because one lambda called in a loop is one class and
     * would leave the site monomorphic — the whole point is the receiver type
     * profile at {@code consumer.accept}. Eight is past the JVM's type-profile
     * width, so the site cannot stay inlinable.
     */
    private static long polluteCallSite(MapStorage s) {
        long[] sink = {0L};
        for (int i = 0; i < 300; i++) {
            s.forEach((k, v) -> { if (v instanceof Long l) sink[0] += l; });
            s.forEach((k, v) -> { if (v instanceof Long l) sink[0] -= l; });
            s.forEach((k, v) -> { if (v instanceof Long l) sink[0] ^= l; });
            s.forEach((k, v) -> { if (v instanceof Long l) sink[0] += l >>> 1; });
            s.forEach((k, v) -> { if (v instanceof Long l) sink[0] += l & 0xffL; });
            s.forEach((k, v) -> { if (k instanceof Long l) sink[0] += l; });
            s.forEach((k, v) -> { if (k instanceof Long l) sink[0] -= l; });
            s.forEach((k, v) -> sink[0] += (v == null ? 0 : 1));
        }
        return sink[0];
    }

    @Test
    void probe() {
        Object[] keys = new Object[N];
        Object[] values = new Object[N];
        long expected = 0;
        for (int i = 0; i < N; i++) {
            keys[i] = (long) i;
            values[i] = (long) (i * 3 - 1);
            expected += (long) i * 3 - 1;
        }
        MezzeMap<Object, Object> m = MezzeMap.fromEntries(keys, values, N);
        MapStorage s = m.storage();
        System.out.println("[probe] storage = " + s.getClass().getSimpleName()
                + "  size = " + s.size());

        // The contiguous-array floor, in THIS JVM. Comparing the trie against
        // `sorted_map`'s 458 ps/elem from `collfold` would be the
        // cross-instrument error `perf/coverage.tsv` has a whole note about.
        Object[] flat = new Object[N];
        System.arraycopy(values, 0, flat, 0, N);

        warm(s, expected);
        System.out.println("[probe] --- call site FRESH (one lambda seen) ---");
        for (int pass = 1; pass <= 2; pass++) {
            report("forEach       ", pass, s, true, expected);
            report("sumLongValues ", pass, s, false, expected);
            reportFlat("flat Object[] ", pass, flat, expected);
        }

        long poison = polluteCallSite(s);
        System.out.println("[probe] --- polluted with 8 distinct lambda classes"
                + " (sink=" + poison + ") ---");
        warm(s, expected);
        for (int pass = 1; pass <= 3; pass++) {
            report("forEach       ", pass, s, true, expected);
            report("sumLongValues ", pass, s, false, expected);
            reportFlat("flat Object[] ", pass, flat, expected);
        }
    }

    private static void warm(MapStorage s, long expected) {
        for (int i = 0; i < 60; i++) {
            if (viaForEach(s) != expected) throw new AssertionError("forEach wrong");
            if (s.sumLongValues() != expected) throw new AssertionError("sumLongValues wrong");
        }
    }

    private static void report(String label, int pass, MapStorage s,
                               boolean useForEach, long expected) {
        long a0 = allocatedBytes();
        long t0 = System.nanoTime();
        long sink = 0;
        for (int i = 0; i < REPS; i++) {
            sink += useForEach ? viaForEach(s) : s.sumLongValues();
        }
        long t1 = System.nanoTime();
        long a1 = allocatedBytes();
        if (sink != expected * REPS) throw new AssertionError(label + " wrong total");
        emit(label, pass, a0, a1, t0, t1, (long) REPS * N);
    }

    private static void reportFlat(String label, int pass, Object[] flat, long expected) {
        long a0 = allocatedBytes();
        long t0 = System.nanoTime();
        long sink = 0;
        for (int i = 0; i < REPS; i++) {
            long total = 0;
            for (Object v : flat) total = MapStorage.addNumeric(total, v);
            sink += total;
        }
        long t1 = System.nanoTime();
        long a1 = allocatedBytes();
        if (sink != expected * REPS) throw new AssertionError(label + " wrong total");
        emit(label, pass, a0, a1, t0, t1, (long) REPS * N);
    }

    private static void emit(String label, int pass, long a0, long a1,
                             long t0, long t1, long elems) {
        String alloc = (a0 < 0 || a1 < 0) ? "n/a"
                : String.format("%5.1f bytes/elem", (double) (a1 - a0) / elems);
        System.out.printf("[probe] pass %d  %s  %7d ps/elem   %s%n",
                pass, label, (t1 - t0) * 1000L / elems, alloc);
    }
}
