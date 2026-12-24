package com.mezze.datastructures.util;

/**
 * A map's entries handed over a chunk at a time, keys and values in parallel arrays, in the storage's walk
 * order — what the fused loop's chunked cursor reads for a `{ k, v }` predicate sink (2026-12-24).
 */
public interface PairChunkFill {
    /** Writes up to {@code keys.length} next entries (keys.length == values.length); returns how many, 0 = done. */
    int fillPairs(Object[] keys, Object[] values);
}
