package com.mezze.datastructures.util;

/**
 * An iterator that can hand over its next elements IN BULK. The fused loop's chunked cursor
 * (MezzeBytecodeRootNode.FusedCursor) refills its buffer through this when the collection's iterator
 * offers it, instead of a hasNext/next pair per element: a trie copies a whole node's elements at once,
 * an array-backed collection one arraycopy. 2026-12-23.
 */
public interface ChunkFill {
    /** Writes up to {@code buf.length} next elements into {@code buf} from index 0; returns how many (0 = done). */
    int fill(Object[] buf);
}
