package com.mezze.interpreter.nodes.builtin.dsl

import com.mezze.interpreter.nodes.builtin.io.DateTimeNatives
import com.mezze.language.truffleir.SlotKind

/**
 * Datetime natives in DSL form. See FloatOps for the migration pattern.
 *
 * WHY THESE, AND WHY NOW. An UNDECLARED native is reached through
 * `CallNativeIR(arg = MakeRecordIR(...))`, so a `MezzeRecord` is built per call
 * and each field is looked up BY NAME. `DequeOps` records what that costs, on
 * `allocsurface` at n=1e7:
 *
 *     counted loop (control)    226 ps  x 1.0    2 young objects
 *     map::size   (declared)    726     x 3.2    3
 *     seq::size   (NOT)       8 522     x37.7   19
 *     bytes::size (NOT)       8 893     x39.3   19
 *
 * 12x in time and 6.3x in allocation, purely from the ABI. Every op in this file
 * is an O(1) conversion whose own body is a field read or an `Instant.ofEpochMilli`,
 * so the marshalling IS the cost — which is exactly the shape that table says pays.
 *
 * SAFE TO DECLARE: `ChainCanonicalizer` guards all 32 of its match sites with
 * `&& !node.isScalarABI`, so declaring a FUSABLE op makes the fuser silently
 * refuse the chain — the reason `deque::size` must stay on the record ABI. None
 * of the names here is mentioned anywhere in `ast`, `typechecker` or
 * `bytecode`, so none takes part in fusion or special lowering.
 *
 * NOT PURE: `instant_now`, `duration_monotonic` and `zone_system` read the clock
 * or the environment, so they keep the conservative default — `pure = true` lets
 * the compiler duplicate or elide a call, which for a clock read is wrong.
 */
object DateTimeOps {
    /** Forces class load when referenced; used by NativeBootstrap. */
    @JvmField val MARKER: Unit = Unit

    // ==================== Instant ====================
    private val INSTANT_NOW = NativeOp("__native_instant_now",
        listOf(), SlotKind.OBJECT,
    ) { _ -> DateTimeNatives.instantNow() }

    private val INSTANT_FROM_MILLIS = NativeOp("__native_instant_from_millis",
        listOf(Param("millis", SlotKind.LONG)), SlotKind.OBJECT, pure = true,
    ) { args -> DateTimeNatives.instantFromMillis(args.long(0)) }

    // ==================== Duration ====================
    private val DURATION_MONOTONIC = NativeOp("__native_duration_monotonic",
        listOf(), SlotKind.OBJECT,
    ) { _ -> DateTimeNatives.durationMonotonic() }

    private val DURATION_FROM_NANOS = NativeOp("__native_duration_from_nanos",
        listOf(Param("n", SlotKind.LONG)), SlotKind.OBJECT, pure = true,
    ) { args -> DateTimeNatives.durationFromNanos(args.long(0)) }

    private val DURATION_FROM_MILLIS = NativeOp("__native_duration_from_millis",
        listOf(Param("n", SlotKind.LONG)), SlotKind.OBJECT, pure = true,
    ) { args -> DateTimeNatives.durationFromMillis(args.long(0)) }

    private val DURATION_FROM_SECONDS = NativeOp("__native_duration_from_seconds",
        listOf(Param("n", SlotKind.LONG)), SlotKind.OBJECT, pure = true,
    ) { args -> DateTimeNatives.durationFromSeconds(args.long(0)) }

    private val DURATION_FROM_MINUTES = NativeOp("__native_duration_from_minutes",
        listOf(Param("n", SlotKind.LONG)), SlotKind.OBJECT, pure = true,
    ) { args -> DateTimeNatives.durationFromMinutes(args.long(0)) }

    private val DURATION_FROM_HOURS = NativeOp("__native_duration_from_hours",
        listOf(Param("n", SlotKind.LONG)), SlotKind.OBJECT, pure = true,
    ) { args -> DateTimeNatives.durationFromHours(args.long(0)) }

    private val DURATION_FROM_DAYS = NativeOp("__native_duration_from_days",
        listOf(Param("n", SlotKind.LONG)), SlotKind.OBJECT, pure = true,
    ) { args -> DateTimeNatives.durationFromDays(args.long(0)) }

    // ==================== Zone ====================
    private val ZONE_UTC = NativeOp("__native_zone_utc",
        listOf(), SlotKind.OBJECT, pure = true,
    ) { _ -> DateTimeNatives.zoneUtc() }

    private val ZONE_SYSTEM = NativeOp("__native_zone_system",
        listOf(), SlotKind.OBJECT,
    ) { _ -> DateTimeNatives.zoneSystem() }

    private val ZONE_OF = NativeOp("__native_zone_of",
        listOf(Param("id", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { args -> DateTimeNatives.zoneOf(args.string(0)) }

    // ==================== Codec decode ====================
    private val INSTANT_DECODE = NativeOp("__native_instant_decode",
        listOf(Param("s", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { args -> DateTimeNatives.instantDecode(args.string(0)) }

    private val DURATION_DECODE = NativeOp("__native_duration_decode",
        listOf(Param("s", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { args -> DateTimeNatives.durationDecode(args.string(0)) }

    private val ZONE_DECODE = NativeOp("__native_zone_decode",
        listOf(Param("s", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { args -> DateTimeNatives.zoneDecode(args.string(0)) }
}
