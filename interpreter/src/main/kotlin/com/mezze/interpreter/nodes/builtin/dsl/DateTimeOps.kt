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
 * THAT 12x IS NOT WHAT DECLARING BUYS — corrected 2026-12-15, same correction as
 * DequeOps carries. `map::size` has a DEDICATED INLINE OPERATION, applied on the
 * record ABI too, so the table compares the inline-operation tier against the
 * record ABI across two different ops with different bodies. Five same-op A/Bs,
 * where the declaration is the only variable, all land in **1.17-1.57x**
 * (`sorted_map::empty` 1.17, `nat::from_int` 1.19, `frac::numerator` 1.54,
 * `instant_from_millis` 1.57, `frac::add` 1.54). Quote the band, not the 12x.
 *
 * Every op in this file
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
    // PURITY CORRECTED 2026-12-15: `from_days`, `from_hours` and `from_minutes`
    // multiply (86400/3600/60 * n) through `Math.multiplyExact` and THROW
    // ArithmeticException on overflow, so they cannot be `pure` — eliding a call
    // that throws deletes an error the program should have seen. They shipped
    // `pure = true` in the first datetime batch earlier today, which contradicted
    // the standard the 23 ops at the bottom of this file are held to. `from_seconds`,
    // `from_millis` and `from_nanos` genuinely cannot overflow (the seconds field is
    // a long; millis and nanos only divide), and `Instant.ofEpochMilli` is in range
    // for every long, so those stay `pure = true`.
    //
    // Metadata only TODAY: `pure` has no codegen consumer (measured — its only
    // reader is `NativeSignatures.export()`), so this changes no behaviour and the
    // gate that passed before the flip still covers these ops. It is fixed because
    // the flag crosses the build boundary as data and becomes a real bug the day
    // something honours it.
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
        listOf(Param("n", SlotKind.LONG)), SlotKind.OBJECT,
    ) { args -> DateTimeNatives.durationFromMinutes(args.long(0)) }

    private val DURATION_FROM_HOURS = NativeOp("__native_duration_from_hours",
        listOf(Param("n", SlotKind.LONG)), SlotKind.OBJECT,
    ) { args -> DateTimeNatives.durationFromHours(args.long(0)) }

    private val DURATION_FROM_DAYS = NativeOp("__native_duration_from_days",
        listOf(Param("n", SlotKind.LONG)), SlotKind.OBJECT,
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

    // ──────────────────────────────────────────────────────────────────────
    // THE REST OF THE INSTANT/DURATION SURFACE, declared 2026-12-15.
    //
    // 23 ops that were still on the record ABI. Same family and same shape as
    // the batch above, which measured the best yield of any so far (1.57x on
    // `instant_from_millis`): every body here is one `java.time` call on an
    // immutable value, so the marshalling IS the cost.
    //
    // PURITY IS PER-OP AND READ OFF `java.time`'s CONTRACTS, not off the shape
    // of the name — `pure` lets the compiler ELIDE the call, and eliding an op
    // that throws deletes an error the program should have seen. `Duration.plus`,
    // `minus`, `negated`, `abs`, `toMillis`, `toNanos`, `Instant.plus`, `minus`,
    // `Duration.between`, `Instant.ofEpochSecond` and `toEpochMilli` all throw
    // (ArithmeticException on overflow, DateTimeException out of range), and
    // `DateTimeFormatter.ISO_INSTANT.format` throws for an out-of-range instant.
    // Those keep the conservative default. The comparisons, the field reads and
    // `Duration.toString` are total, so they are `pure = true`.
    //
    // NOTE, measured 2026-12-15: `pure` currently has NO codegen consumer — its
    // only reader is `NativeSignatures.export()`, which writes it out as data. So
    // the scalar-ABI win does NOT depend on it and a wrong value cannot misbehave
    // TODAY. It is set correctly anyway, because the flag is carried across the
    // build boundary and becomes a correctness bug the day something honours it.

    private fun inst(a: NativeArgs, i: Int, name: String) =
        NativeHelpers.asInstant(a.obj(i), name)

    private fun dur(a: NativeArgs, i: Int, name: String) =
        NativeHelpers.asDuration(a.obj(i), name)

    // ---- Duration: total ----
    private val DURATION_COMPARE = NativeOp("__native_duration_compare",
        listOf(Param("a", SlotKind.OBJECT), Param("b", SlotKind.OBJECT)), SlotKind.LONG, pure = true,
    ) { args -> DateTimeNatives.durationCompare(dur(args, 0, "a"), dur(args, 1, "b")) }

    private val DURATION_EQUALS = NativeOp("__native_duration_equals",
        listOf(Param("a", SlotKind.OBJECT), Param("b", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { args -> DateTimeNatives.durationEquals(dur(args, 0, "a"), dur(args, 1, "b")) }

    private val DURATION_IS_NEGATIVE = NativeOp("__native_duration_is_negative",
        listOf(Param("d", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { args -> DateTimeNatives.durationIsNegative(dur(args, 0, "d")) }

    private val DURATION_TO_SECONDS = NativeOp("__native_duration_to_seconds",
        listOf(Param("d", SlotKind.OBJECT)), SlotKind.LONG, pure = true,
    ) { args -> DateTimeNatives.durationToSeconds(dur(args, 0, "d")) }

    private val DURATION_ENCODE = NativeOp("__native_duration_encode",
        listOf(Param("d", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { args -> DateTimeNatives.durationEncode(dur(args, 0, "d")) }

    // ---- Duration: can throw, so NOT pure ----
    private val DURATION_ADD = NativeOp("__native_duration_add",
        listOf(Param("a", SlotKind.OBJECT), Param("b", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { args -> DateTimeNatives.durationAdd(dur(args, 0, "a"), dur(args, 1, "b")) }

    private val DURATION_SUB = NativeOp("__native_duration_sub",
        listOf(Param("a", SlotKind.OBJECT), Param("b", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { args -> DateTimeNatives.durationSub(dur(args, 0, "a"), dur(args, 1, "b")) }

    private val DURATION_NEGATE = NativeOp("__native_duration_negate",
        listOf(Param("d", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { args -> DateTimeNatives.durationNegate(dur(args, 0, "d")) }

    private val DURATION_ABS = NativeOp("__native_duration_abs",
        listOf(Param("d", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { args -> DateTimeNatives.durationAbs(dur(args, 0, "d")) }

    private val DURATION_TO_MILLIS = NativeOp("__native_duration_to_millis",
        listOf(Param("d", SlotKind.OBJECT)), SlotKind.LONG,
    ) { args -> DateTimeNatives.durationToMillis(dur(args, 0, "d")) }

    private val DURATION_TO_NANOS = NativeOp("__native_duration_to_nanos",
        listOf(Param("d", SlotKind.OBJECT)), SlotKind.LONG,
    ) { args -> DateTimeNatives.durationToNanos(dur(args, 0, "d")) }

    // ---- Instant: total ----
    private val INSTANT_AFTER = NativeOp("__native_instant_after",
        listOf(Param("a", SlotKind.OBJECT), Param("b", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { args -> DateTimeNatives.instantAfter(inst(args, 0, "a"), inst(args, 1, "b")) }

    private val INSTANT_BEFORE = NativeOp("__native_instant_before",
        listOf(Param("a", SlotKind.OBJECT), Param("b", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { args -> DateTimeNatives.instantBefore(inst(args, 0, "a"), inst(args, 1, "b")) }

    private val INSTANT_EQUALS = NativeOp("__native_instant_equals",
        listOf(Param("a", SlotKind.OBJECT), Param("b", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { args -> DateTimeNatives.instantEquals(inst(args, 0, "a"), inst(args, 1, "b")) }

    private val INSTANT_COMPARE = NativeOp("__native_instant_compare",
        listOf(Param("a", SlotKind.OBJECT), Param("b", SlotKind.OBJECT)), SlotKind.LONG, pure = true,
    ) { args -> DateTimeNatives.instantCompare(inst(args, 0, "a"), inst(args, 1, "b")) }

    private val INSTANT_NANO_OF_SECOND = NativeOp("__native_instant_nano_of_second",
        listOf(Param("i", SlotKind.OBJECT)), SlotKind.LONG, pure = true,
    ) { args -> DateTimeNatives.instantNanoOfSecond(inst(args, 0, "i")) }

    private val INSTANT_TO_SECONDS = NativeOp("__native_instant_to_seconds",
        listOf(Param("i", SlotKind.OBJECT)), SlotKind.LONG, pure = true,
    ) { args -> DateTimeNatives.instantToSeconds(inst(args, 0, "i")) }

    // ---- Instant: can throw, so NOT pure ----
    private val INSTANT_ADD = NativeOp("__native_instant_add",
        listOf(Param("i", SlotKind.OBJECT), Param("d", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { args -> DateTimeNatives.instantAdd(inst(args, 0, "i"), dur(args, 1, "d")) }

    private val INSTANT_SUB_DURATION = NativeOp("__native_instant_sub_duration",
        listOf(Param("i", SlotKind.OBJECT), Param("d", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { args -> DateTimeNatives.instantSubDuration(inst(args, 0, "i"), dur(args, 1, "d")) }

    private val INSTANT_DIFF = NativeOp("__native_instant_diff",
        listOf(Param("end", SlotKind.OBJECT), Param("start", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { args -> DateTimeNatives.instantDiff(inst(args, 0, "end"), inst(args, 1, "start")) }

    private val INSTANT_FROM_SECONDS_NANOS = NativeOp("__native_instant_from_seconds_nanos",
        listOf(Param("seconds", SlotKind.LONG), Param("nanos", SlotKind.LONG)), SlotKind.OBJECT,
    ) { args -> DateTimeNatives.instantFromSecondsNanos(args.long(0), args.long(1)) }

    private val INSTANT_TO_MILLIS = NativeOp("__native_instant_to_millis",
        listOf(Param("i", SlotKind.OBJECT)), SlotKind.LONG,
    ) { args -> DateTimeNatives.instantToMillis(inst(args, 0, "i")) }

    private val INSTANT_ENCODE = NativeOp("__native_instant_encode",
        listOf(Param("i", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { args -> DateTimeNatives.instantEncode(inst(args, 0, "i")) }

    // ==================== Typed handlers (no Object[] / PositionalArgs per call) ====================
    // The MEZZE_LOG_SCALAR_NATIVE census over `bench/cases/datetimeops` (2026-12-20): every core
    // Instant / Duration native was called per element through CallNativeScalar. Each entry point
    // is a boundary (the bodies reach java.time), registered by METHOD REFERENCE.
    // MEZZE_NO_TYPED_DT=1 = the A side.
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun instantFromMillisT(p0: Long): Any = DateTimeNatives.instantFromMillis(p0)

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun instantToMillisT(p0: Any): Long = DateTimeNatives.instantToMillis(p0 as DateTimeNatives.MezzeInstant)

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun instantToSecondsT(p0: Any): Long = DateTimeNatives.instantToSeconds(p0 as DateTimeNatives.MezzeInstant)

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun instantNanoOfSecondT(p0: Any): Long = DateTimeNatives.instantNanoOfSecond(p0 as DateTimeNatives.MezzeInstant)

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun instantFromSecondsNanosT(p0: Long, p1: Long): Any = DateTimeNatives.instantFromSecondsNanos(p0, p1)

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun instantAddT(p0: Any, p1: Any): Any = DateTimeNatives.instantAdd(p0 as DateTimeNatives.MezzeInstant, p1 as DateTimeNatives.MezzeDuration)

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun instantSubDurationT(p0: Any, p1: Any): Any = DateTimeNatives.instantSubDuration(p0 as DateTimeNatives.MezzeInstant, p1 as DateTimeNatives.MezzeDuration)

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun instantDiffT(p0: Any, p1: Any): Any = DateTimeNatives.instantDiff(p0 as DateTimeNatives.MezzeInstant, p1 as DateTimeNatives.MezzeInstant)

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun instantAfterT(p0: Any, p1: Any): Boolean = DateTimeNatives.instantAfter(p0 as DateTimeNatives.MezzeInstant, p1 as DateTimeNatives.MezzeInstant)

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun instantBeforeT(p0: Any, p1: Any): Boolean = DateTimeNatives.instantBefore(p0 as DateTimeNatives.MezzeInstant, p1 as DateTimeNatives.MezzeInstant)

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun durationFromNanosT(p0: Long): Any = DateTimeNatives.durationFromNanos(p0)

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun durationFromMillisT(p0: Long): Any = DateTimeNatives.durationFromMillis(p0)

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun durationFromSecondsT(p0: Long): Any = DateTimeNatives.durationFromSeconds(p0)

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun durationFromMinutesT(p0: Long): Any = DateTimeNatives.durationFromMinutes(p0)

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun durationFromHoursT(p0: Long): Any = DateTimeNatives.durationFromHours(p0)

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun durationFromDaysT(p0: Long): Any = DateTimeNatives.durationFromDays(p0)

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun durationToNanosT(p0: Any): Long = DateTimeNatives.durationToNanos(p0 as DateTimeNatives.MezzeDuration)

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun durationToMillisT(p0: Any): Long = DateTimeNatives.durationToMillis(p0 as DateTimeNatives.MezzeDuration)

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun durationToSecondsT(p0: Any): Long = DateTimeNatives.durationToSeconds(p0 as DateTimeNatives.MezzeDuration)

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun durationIsNegativeT(p0: Any): Boolean = DateTimeNatives.durationIsNegative(p0 as DateTimeNatives.MezzeDuration)

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun durationAbsT(p0: Any): Any = DateTimeNatives.durationAbs(p0 as DateTimeNatives.MezzeDuration)

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun durationNegateT(p0: Any): Any = DateTimeNatives.durationNegate(p0 as DateTimeNatives.MezzeDuration)

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun durationAddT(p0: Any, p1: Any): Any = DateTimeNatives.durationAdd(p0 as DateTimeNatives.MezzeDuration, p1 as DateTimeNatives.MezzeDuration)

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun durationSubT(p0: Any, p1: Any): Any = DateTimeNatives.durationSub(p0 as DateTimeNatives.MezzeDuration, p1 as DateTimeNatives.MezzeDuration)

    // The codec / zone natives, the last six the all-case census (2026-12-20) still found on the
    // generic call per element.
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun instantEncodeT(p0: Any): Any = DateTimeNatives.instantEncode(p0 as DateTimeNatives.MezzeInstant)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun durationEncodeT(p0: Any): Any = DateTimeNatives.durationEncode(p0 as DateTimeNatives.MezzeDuration)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun instantDecodeT(p0: Any): Any = DateTimeNatives.instantDecode(p0 as String)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun durationDecodeT(p0: Any): Any = DateTimeNatives.durationDecode(p0 as String)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun zoneDecodeT(p0: Any): Any = DateTimeNatives.zoneDecode(p0 as String)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun zoneOfT(p0: Any): Any = DateTimeNatives.zoneOf(p0 as String)


    // ==================== Batch 2 of the record-ABI census (2026-12-20) ====================
    // These were RECORD-ABI only (NativeDispatch): a MezzeRecord of the arguments per call
    // behind CallNativeRecord. Declared scalar-ABI here; the record forms stay registered.
    private val YEAR_OF = NativeOp("__native_year_of",
        listOf(Param("i", SlotKind.OBJECT), Param("z", SlotKind.OBJECT)), SlotKind.LONG, pure = true,
    ) { a -> DateTimeNatives.yearOf(inst(a, 0, "i"), a.obj(1) as DateTimeNatives.MezzeZone) }
    private val MONTH_OF = NativeOp("__native_month_of",
        listOf(Param("i", SlotKind.OBJECT), Param("z", SlotKind.OBJECT)), SlotKind.LONG, pure = true,
    ) { a -> DateTimeNatives.monthOf(inst(a, 0, "i"), a.obj(1) as DateTimeNatives.MezzeZone) }
    private val DAY_OF = NativeOp("__native_day_of",
        listOf(Param("i", SlotKind.OBJECT), Param("z", SlotKind.OBJECT)), SlotKind.LONG, pure = true,
    ) { a -> DateTimeNatives.dayOf(inst(a, 0, "i"), a.obj(1) as DateTimeNatives.MezzeZone) }
    private val HOUR_OF = NativeOp("__native_hour_of",
        listOf(Param("i", SlotKind.OBJECT), Param("z", SlotKind.OBJECT)), SlotKind.LONG, pure = true,
    ) { a -> DateTimeNatives.hourOf(inst(a, 0, "i"), a.obj(1) as DateTimeNatives.MezzeZone) }
    private val MINUTE_OF = NativeOp("__native_minute_of",
        listOf(Param("i", SlotKind.OBJECT), Param("z", SlotKind.OBJECT)), SlotKind.LONG, pure = true,
    ) { a -> DateTimeNatives.minuteOf(inst(a, 0, "i"), a.obj(1) as DateTimeNatives.MezzeZone) }
    private val SECOND_OF = NativeOp("__native_second_of",
        listOf(Param("i", SlotKind.OBJECT), Param("z", SlotKind.OBJECT)), SlotKind.LONG, pure = true,
    ) { a -> DateTimeNatives.secondOf(inst(a, 0, "i"), a.obj(1) as DateTimeNatives.MezzeZone) }
    private val NANOS_OF = NativeOp("__native_nanos_of",
        listOf(Param("i", SlotKind.OBJECT), Param("z", SlotKind.OBJECT)), SlotKind.LONG, pure = true,
    ) { a -> DateTimeNatives.nanosOf(inst(a, 0, "i"), a.obj(1) as DateTimeNatives.MezzeZone) }
    private val DATETIME_FORMAT = NativeOp("__native_datetime_format",
        listOf(Param("i", SlotKind.OBJECT), Param("pattern", SlotKind.OBJECT), Param("z", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> DateTimeNatives.format(inst(a, 0, "i"), a.string(1), a.obj(2) as DateTimeNatives.MezzeZone) }
    private val DATETIME_PARSE = NativeOp("__native_datetime_parse",
        listOf(Param("s", SlotKind.OBJECT), Param("pattern", SlotKind.OBJECT), Param("z", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> DateTimeNatives.parse(a.string(0), a.string(1), a.obj(2) as DateTimeNatives.MezzeZone) }
    private val ZONE_ENCODE = NativeOp("__native_zone_encode",
        listOf(Param("z", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { a -> DateTimeNatives.zoneEncode(a.obj(0) as DateTimeNatives.MezzeZone) }
    private val ZONE_ID = NativeOp("__native_zone_id",
        listOf(Param("z", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { a -> DateTimeNatives.zoneId(a.obj(0) as DateTimeNatives.MezzeZone) }
    private val ZONE_OFFSET_AT = NativeOp("__native_zone_offset_at",
        listOf(Param("z", SlotKind.OBJECT), Param("at", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { a -> DateTimeNatives.zoneOffsetAt(a.obj(0) as DateTimeNatives.MezzeZone, inst(a, 1, "at")) }

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun zoneUtcT(): Any = DateTimeNatives.zoneUtc()
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun yearOfT(i: Any, z: Any): Long = DateTimeNatives.yearOf(i as DateTimeNatives.MezzeInstant, z as DateTimeNatives.MezzeZone)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun monthOfT(i: Any, z: Any): Long = DateTimeNatives.monthOf(i as DateTimeNatives.MezzeInstant, z as DateTimeNatives.MezzeZone)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun dayOfT(i: Any, z: Any): Long = DateTimeNatives.dayOf(i as DateTimeNatives.MezzeInstant, z as DateTimeNatives.MezzeZone)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun hourOfT(i: Any, z: Any): Long = DateTimeNatives.hourOf(i as DateTimeNatives.MezzeInstant, z as DateTimeNatives.MezzeZone)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun minuteOfT(i: Any, z: Any): Long = DateTimeNatives.minuteOf(i as DateTimeNatives.MezzeInstant, z as DateTimeNatives.MezzeZone)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun secondOfT(i: Any, z: Any): Long = DateTimeNatives.secondOf(i as DateTimeNatives.MezzeInstant, z as DateTimeNatives.MezzeZone)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun nanosOfT(i: Any, z: Any): Long = DateTimeNatives.nanosOf(i as DateTimeNatives.MezzeInstant, z as DateTimeNatives.MezzeZone)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun formatT(i: Any, p: Any, z: Any): Any = DateTimeNatives.format(i as DateTimeNatives.MezzeInstant, p as String, z as DateTimeNatives.MezzeZone)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun parseT(s: Any, p: Any, z: Any): Any = DateTimeNatives.parse(s as String, p as String, z as DateTimeNatives.MezzeZone)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun zoneEncodeT(z: Any): Any = DateTimeNatives.zoneEncode(z as DateTimeNatives.MezzeZone)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun zoneIdT(z: Any): Any = DateTimeNatives.zoneId(z as DateTimeNatives.MezzeZone)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun zoneOffsetAtT(z: Any, at: Any): Any = DateTimeNatives.zoneOffsetAt(z as DateTimeNatives.MezzeZone, at as DateTimeNatives.MezzeInstant)

    // The clocks: zero-parameter, scalar since B-24, typed here (the `time` sweep, 2026-12-20:
    // `now` 30 ns, every `current_*` 32-36 ns — each one reads `instant_now`).
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun instantNowT(): Any = DateTimeNatives.instantNow()
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun durationMonotonicT(): Any = DateTimeNatives.durationMonotonic()

    init {
      if (System.getenv("MEZZE_NO_TYPED_DT") == null) {
        TypedNativeHandlers.registerZ("__native_instant_now", ::instantNowT)
        TypedNativeHandlers.registerZ("__native_duration_monotonic", ::durationMonotonicT)
        TypedNativeHandlers.registerZ("__native_zone_utc", ::zoneUtcT)
        TypedNativeHandlers.registerOOL("__native_year_of", ::yearOfT)
        TypedNativeHandlers.registerOOL("__native_month_of", ::monthOfT)
        TypedNativeHandlers.registerOOL("__native_day_of", ::dayOfT)
        TypedNativeHandlers.registerOOL("__native_hour_of", ::hourOfT)
        TypedNativeHandlers.registerOOL("__native_minute_of", ::minuteOfT)
        TypedNativeHandlers.registerOOL("__native_second_of", ::secondOfT)
        TypedNativeHandlers.registerOOL("__native_nanos_of", ::nanosOfT)
        TypedNativeHandlers.registerOOOO("__native_datetime_format", ::formatT)
        TypedNativeHandlers.registerOOOO("__native_datetime_parse", ::parseT)
        TypedNativeHandlers.registerOO("__native_zone_encode", ::zoneEncodeT)
        TypedNativeHandlers.registerOO("__native_zone_id", ::zoneIdT)
        TypedNativeHandlers.registerOOO("__native_zone_offset_at", ::zoneOffsetAtT)
        TypedNativeHandlers.registerOO("__native_instant_encode", ::instantEncodeT)
        TypedNativeHandlers.registerOO("__native_duration_encode", ::durationEncodeT)
        TypedNativeHandlers.registerOO("__native_instant_decode", ::instantDecodeT)
        TypedNativeHandlers.registerOO("__native_duration_decode", ::durationDecodeT)
        TypedNativeHandlers.registerOO("__native_zone_decode", ::zoneDecodeT)
        TypedNativeHandlers.registerOO("__native_zone_of", ::zoneOfT)
        TypedNativeHandlers.registerLO("__native_instant_from_millis", ::instantFromMillisT)
        TypedNativeHandlers.registerOL("__native_instant_to_millis", ::instantToMillisT)
        TypedNativeHandlers.registerOL("__native_instant_to_seconds", ::instantToSecondsT)
        TypedNativeHandlers.registerOL("__native_instant_nano_of_second", ::instantNanoOfSecondT)
        TypedNativeHandlers.registerLLO("__native_instant_from_seconds_nanos", ::instantFromSecondsNanosT)
        TypedNativeHandlers.registerOOO("__native_instant_add", ::instantAddT)
        TypedNativeHandlers.registerOOO("__native_instant_sub_duration", ::instantSubDurationT)
        TypedNativeHandlers.registerOOO("__native_instant_diff", ::instantDiffT)
        TypedNativeHandlers.registerOOB("__native_instant_after", ::instantAfterT)
        TypedNativeHandlers.registerOOB("__native_instant_before", ::instantBeforeT)
        TypedNativeHandlers.registerLO("__native_duration_from_nanos", ::durationFromNanosT)
        TypedNativeHandlers.registerLO("__native_duration_from_millis", ::durationFromMillisT)
        TypedNativeHandlers.registerLO("__native_duration_from_seconds", ::durationFromSecondsT)
        TypedNativeHandlers.registerLO("__native_duration_from_minutes", ::durationFromMinutesT)
        TypedNativeHandlers.registerLO("__native_duration_from_hours", ::durationFromHoursT)
        TypedNativeHandlers.registerLO("__native_duration_from_days", ::durationFromDaysT)
        TypedNativeHandlers.registerOL("__native_duration_to_nanos", ::durationToNanosT)
        TypedNativeHandlers.registerOL("__native_duration_to_millis", ::durationToMillisT)
        TypedNativeHandlers.registerOL("__native_duration_to_seconds", ::durationToSecondsT)
        TypedNativeHandlers.registerOB("__native_duration_is_negative", ::durationIsNegativeT)
        TypedNativeHandlers.registerOO("__native_duration_abs", ::durationAbsT)
        TypedNativeHandlers.registerOO("__native_duration_negate", ::durationNegateT)
        TypedNativeHandlers.registerOOO("__native_duration_add", ::durationAddT)
        TypedNativeHandlers.registerOOO("__native_duration_sub", ::durationSubT)
      }
    }
}
