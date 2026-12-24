package com.mezze.datastructures.util;

/**
 * {@link PairChunkFill} for an Int-keyed map whose values are Ints too: keys and values as long[], so the
 * fused loop reads both unboxed (2026-12-24). A storage may hold boxed values in some nodes; at such a node
 * this stops, and returns -1 if it has filled nothing — the cursor then continues through
 * {@link PairChunkFill#fillPairs}, which picks up where this left off.
 */
public interface LongPairChunkFill extends PairChunkFill {
    /** Up to {@code keys.length} next entries as longs; how many, 0 = done, -1 = the next entry's value is not a long. */
    int fillLongPairs(long[] keys, long[] values);
}
