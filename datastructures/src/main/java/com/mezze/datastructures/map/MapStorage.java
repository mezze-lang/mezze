package com.mezze.datastructures.map;

/**
 * Base interface for all Map storage strategies.
 */
public sealed interface MapStorage permits
        EmptyMapStorage,
        SingleEntryMapStorage,
        SmallFlatMapStorage,
        LongKeyMapStorage,
        LongTrieMapStorage,
        TrieMapStorage,
        // Buckets by the KEY'S own hashing rather than its runtime representation.
        // Chosen for a key type that wrote its own `Eq`/`Hash`; never promoted away
        // from — see EvidenceMapStorage.
        EvidenceMapStorage {

    /**
     * Returns the number of entries.
     */
    int size();

    /**
     * Returns true if empty.
     */
    default boolean isEmpty() {
        return size() == 0;
    }

    /**
     * Gets the value for a key, or null if not present.
     */
    Object get(Object key);

    /**
     * Returns true if the key is present.
     */
    boolean containsKey(Object key);

    /**
     * Returns a new storage with the key-value pair added/updated.
     */
    MapStorage put(Object key, Object value);

    /**
     * Returns a new storage with the key removed.
     */
    MapStorage remove(Object key);

    /**
     * Returns all keys.
     */
    Object[] keys();

    /**
     * THIS MAP'S STRUCTURE WITH NEW VALUES, sharing every key.
     *
     * <p>A value-only transform leaves the keys, the hashes and the shape
     * untouched, so none of it needs recomputing. The implementations share
     * their key storage BY REFERENCE and allocate only what holds values.
     *
     * <p>{@code newValues} is in the order {@link #values()} returns them, and
     * must have exactly {@link #size()} elements. Callers get that order for
     * free by mapping over {@code values()} itself.
     *
     * <p>Replaces a {@code fromEntries} rebuild, which pushed every key back
     * through a builder and hashed it again: 29 302 ps/element against 10 925
     * for the node copy, measured on 1000 string keys.
     */
    MapStorage withValues(Object[] newValues);

    /**
     * Returns all values.
     */
    Object[] values();

    /**
     * The entries a chunk at a time, in {@link #forEachUntil} order, without copying them all first — for the
     * fused loop's chunked cursor, which may stop early. The tries override it with a depth-first walk; the
     * default copies keys() and values(), which for the storages that take it (at most 32 entries) is cheap.
     */
    default com.mezze.datastructures.util.PairChunkFill lazyPairs() {
        Object[] ks = keys();
        Object[] vs = values();
        return new com.mezze.datastructures.util.PairChunkFill() {
            private int i;
            @Override public int fillPairs(Object[] keys, Object[] values) {
                int k = Math.min(keys.length, ks.length - i);
                System.arraycopy(ks, i, keys, 0, k);
                System.arraycopy(vs, i, values, 0, k);
                i += k;
                return k;
            }
        };
    }

    /**
     * Iterates over all entries without creating intermediate arrays.
     * More efficient than extracting keys() and values() separately.
     */
    default void forEach(java.util.function.BiConsumer<Object, Object> consumer) {
        Object[] keys = keys();
        Object[] values = values();
        for (int i = 0; i < keys.length; i++) {
            consumer.accept(keys[i], values[i]);
        }
    }

    /**
     * {@link #forEach} that can STOP, for the operations that answer before the
     * end: `any`, `all`, `none` and `find`. Returns false iff the predicate
     * stopped it.
     *
     * <p>The two tries override this with a walk that returns early. The
     * default pays for {@link #keys()} and {@link #values()}, which is what
     * every storage used to do and is no worse than it was — the storages that
     * take it hold at most 32 entries, where the arrays are the cheap answer
     * anyway.
     */
    default boolean forEachUntil(java.util.function.BiPredicate<Object, Object> p) {
        Object[] keys = keys();
        Object[] values = values();
        for (int i = 0; i < keys.length; i++) {
            if (!p.test(keys[i], values[i])) return false;
        }
        return true;
    }

    /**
     * The sum of the VALUES, with the key never materialised.
     *
     * <p>EXISTS BECAUSE `forEach` IS NOT KEY-FREE ON THE LONG-KEYED TIERS, which
     * is where a large Int-keyed map actually lives. `MapSumValuesTest`'s header
     * says of `map::sum_values` that "keys and values are parallel arrays, so
     * `MapStorage.forEach` walks them with no intermediate array and no Entry" —
     * true of {@link TrieMapStorage}, whose keys are already {@code Object[]},
     * and of the default above, and FALSE of {@link LongTrieMapStorage}, whose
     * walk calls {@code Long.valueOf(n.keys[i])} on every entry to satisfy the
     * {@code BiConsumer}. A value sum never reads that key, so for a map of
     * 2e5 Int keys it allocated ~2e5 boxes per call for a column it discards.
     *
     * <p>THE BOX IS REAL, AND ONLY WHEN THE CALL SITE IS MEGAMORPHIC — which is
     * the whole reason this is worth having, and it took three measurements to
     * establish. {@code SumValuesWalkProbe} times both walks over the same
     * 200 000-entry trie in one JVM, feeds the walk's {@code consumer.accept}
     * eight distinct lambda classes, and times again:
     *
     * <pre>
     *   call site fresh      forEach 3 587 ps/elem   0.0 bytes/elem
     *                  sumLongValues 3 099            0.0
     *                  flat Object[]   883            0.0
     *   after pollution      forEach 7 744 ps/elem  24.0 bytes/elem
     *                  sumLongValues 2 948            0.0
     *                  flat Object[]   975            0.0
     * </pre>
     *
     * 24.0 bytes/elem is exactly one {@code java.lang.Long} per entry. Both
     * controls hold across the boundary — this walk has no consumer and is
     * immune, and the flat array walk does not move — so the pollution did not
     * merely slow the JVM. Worth <b>1.16x monomorphic and 2.74x megamorphic</b>,
     * and every real program is the second case: {@link #forEach} is the shared
     * walk for filter, map_values, count, any, all, none, merge, partition, fold
     * and sum_values, so calling any two of them poisons the site for all ten.
     *
     * <p>A BENCH SAID 1.02x AND WAS NOT WRONG. `ab.sh` runs one kernel per
     * process, so the `collfold` binary reaches only `map::sum_values` and that
     * site stays monomorphic. Do not take a single-kernel bench as evidence
     * about a shared walk. PERF-LOG item 5.
     *
     * <p>WHAT REMAINS IS THE TRAVERSAL: this walk at 2 823-3 099 against the
     * flat {@code Object[]} index loop's 810-1 153, zero allocation in both, so
     * ~2.9x is the trie's node chasing. {@code SortedMapNatives.sumValues} is
     * such an index loop. That part is representational and there is nothing
     * left to win here.
     *
     * <p>Incidentally, BOTH of the `collfold` rows that motivated this are value
     * sums and neither is a fold: `FoldToSumRewriter` rewrites the summing
     * spelling on both sides, which five rows of `perf/coverage.tsv` had named
     * wrongly.
     *
     * <p>The default below keeps the old behaviour's LENIENCE: a non-numeric
     * value is SKIPPED rather than raising. {@code SortedMapNatives} throws on
     * the same input, an inconsistency between two ops that should agree —
     * recorded rather than changed, because the declared type
     * {@code { m: Map 'k Int } -> Int} keeps non-numerics out and a perf change
     * is the wrong place to move a failure mode.
     */
    default long sumLongValues() {
        long total = 0L;
        Object[] values = values();
        for (Object v : values) {
            total = addNumeric(total, v);
        }
        return total;
    }

    /** One place for the lenient numeric add the value sums share. */
    static long addNumeric(long acc, Object v) {
        // EXACT (the growing Int): a total past 64 bits, or a value that already grew, throws
        // ArithmeticException and the caller sums again in Int form (ExactLong).
        if (v instanceof Long l) return Math.addExact(acc, l);
        if (v instanceof Integer n) return Math.addExact(acc, n);
        if (v instanceof java.math.BigInteger) throw new ArithmeticException("a grown Int value");
        return acc;
    }

    /**
     * Returns the storage strategy tag.
     */
    byte getStrategyTag();

    // Strategy tags
    byte TAG_EMPTY = 0;
    byte TAG_SINGLE = 1;
    byte TAG_SMALL_FLAT = 2;
    byte TAG_LONG_KEY = 3;
    byte TAG_HASH = 4;
}
