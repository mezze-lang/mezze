package com.mezze.datastructures.util;

/**
 * {@link ChunkFill} for a collection whose elements are raw longs: the chunk is a long[], so the fused
 * loop's cursor reads each element unboxed and boxes it, if at all, in compiled code where escape analysis
 * can remove the box — rather than allocating a Long per element behind the refill's boundary. 2026-12-23.
 */
public interface LongChunkFill {
    /** Writes up to {@code buf.length} next elements into {@code buf} from index 0; returns how many (0 = done). */
    int fillLongs(long[] buf);
}
