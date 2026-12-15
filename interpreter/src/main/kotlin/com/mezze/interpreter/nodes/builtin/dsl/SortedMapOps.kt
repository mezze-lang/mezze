package com.mezze.interpreter.nodes.builtin.dsl

import com.mezze.interpreter.nodes.builtin.collections.SortedMapNatives
import com.mezze.language.truffleir.SlotKind

/**
 * Sorted-map natives in DSL form. See FloatOps for the migration pattern.
 *
 * ONLY `empty` SO FAR, and deliberately: it is the ZERO-PARAMETER point of the
 * route's parameter-count test. Three route measurements on 2026-12-15 came out
 * 3 055 ps (one record param), 7 005 (one long) and 12 387 (two records) — a 4x
 * spread that killed the idea of a fixed "~7 ns per native call" and suggested
 * the route scales with WHAT IS MARSHALLED. A native taking no arguments at all
 * is the sharpest available test of that: if the route is parameter-driven, this
 * one should show almost none of it.
 *
 * SAFE TO DECLARE despite being a collection op: `ChainCanonicalizer` guards
 * every match site with `!node.isScalarABI`, so a FUSABLE op must stay on the
 * record ABI — but map and sorted_map NEVER fuse (the fuser's source list is
 * range/seq/bytes directly, list with a stage, set/sorted_set/deque by
 * promotion), and the name appears nowhere in `ast`, `typechecker` or
 * `bytecode`. `SeqOpsFusionGuardTest` does not cover the `sorted_map` prefix, so
 * that is two independent reasons rather than a test result.
 */
object SortedMapOps {
    /** Forces class load when referenced; used by NativeBootstrap. */
    @JvmField val MARKER: Unit = Unit

    private val EMPTY = NativeOp("__native_sorted_map_empty",
        listOf(), SlotKind.OBJECT, pure = true,
    ) { _ -> SortedMapNatives.empty() }
}
