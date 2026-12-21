package com.mezze.interpreter.nodes.builtin.dsl

import com.mezze.interpreter.nodes.builtin.primitives.NatNatives
import com.mezze.interpreter.nodes.builtin.primitives.PrimitiveNatives
import com.mezze.language.truffleir.SlotKind

/**
 * Nat natives in DSL form.
 *
 * Excluded:
 *  - `__native_nat_to_frac` — returns a MezzeRecord (Frac); kept on
 *    legacy with the rest of Frac.
 *  - `__native_nat_from_string` / `__native_nat_from_int` /
 *    `__native_nat_from_float` — return Option<Nat> via NatNatives
 *    helpers. Cold paths (parsing/conversion), kept on legacy to
 *    avoid duplicating the helper logic.
 */
object NatOps {
    /** Forces class load when referenced; used by NativeBootstrap. */
    @JvmField val MARKER: Unit = Unit

    // ==================== binary Nat, Nat -> Nat ====================

    // ── THE CHEAP OPS, per the Mut finding ──────────────────────────────────
    //
    // `MutOps` showed the typed ABI pays 1.2x on ops that allocate an `Option`
    // and walk a container, against 1.67-1.89x on a character predicate: the
    // argument record is a smaller share of a call that does real work. So this
    // batch is deliberately the CHEAP end of the sweep — comparisons, predicates
    // and scalar arithmetic — and deliberately leaves `repeat`, `reverse` and
    // `to_str` on the record path, since those allocate and would not pay.
    //
    // `MEZZE_NO_TYPED_CHEAP=1` at BUILD time keeps them on the record ABI, which
    // is how the A/B is taken: the emit decision reads the registration map while
    // the program compiles, so one gradle build serves both sides.

    private fun natClampT(v: Long, lo: Long, hi: Long): Long = NatNatives.clamp(v, lo, hi)

    init {
      if (System.getenv("MEZZE_NO_TYPED_CHEAP") == null) {
        TypedNativeHandlers.registerLLLL("__native_nat_clamp", ::natClampT)
      }
    }

    private val ADD = NativeOp("__native_nat_add",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> PrimitiveNatives.natAdd(args.long(0), args.long(1)) }

    private val MULTIPLY = NativeOp("__native_nat_multiply",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> PrimitiveNatives.natMultiply(args.long(0), args.long(1)) }

    private val DIVIDE = NativeOp("__native_nat_divide",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> PrimitiveNatives.natDivide(args.long(0), args.long(1)) }

    private val MODULO = NativeOp("__native_nat_modulo",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> PrimitiveNatives.natModulo(args.long(0), args.long(1)) }

    private val MIN = NativeOp("__native_nat_min",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> NatNatives.min(args.long(0), args.long(1)) }

    private val MAX = NativeOp("__native_nat_max",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> NatNatives.max(args.long(0), args.long(1)) }

    private val POW = NativeOp("__native_nat_pow",
        listOf(Param("base", SlotKind.LONG), Param("exp", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> NatNatives.pow(args.long(0), args.long(1)) }

    // subtract_to_int: saturating subtraction returning Int (can go
    // negative). Result is LONG (Mezze's Int kind).
    private val SUBTRACT_TO_INT = NativeOp("__native_nat_subtract_to_int",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> NatNatives.subtractToInt(args.long(0), args.long(1)) }

    // ==================== ternary clamp ====================
    private val CLAMP = NativeOp("__native_nat_clamp",
        listOf(Param("n", SlotKind.LONG), Param("min", SlotKind.LONG), Param("max", SlotKind.LONG)),
        SlotKind.LONG, pure = true,
    ) { args -> NatNatives.clamp(args.long(0), args.long(1), args.long(2)) }

    // ==================== Nat, Nat -> Bool comparisons ====================
    private val EQ = NativeOp("__native_nat_eq",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.BOOLEAN, pure = true,
    ) { args -> PrimitiveNatives.natEq(args.long(0), args.long(1)) }

    private val NEQ = NativeOp("__native_nat_neq",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.BOOLEAN, pure = true,
    ) { args -> PrimitiveNatives.natNeq(args.long(0), args.long(1)) }

    private val LT = NativeOp("__native_nat_lt",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.BOOLEAN, pure = true,
    ) { args -> PrimitiveNatives.natLt(args.long(0), args.long(1)) }

    private val LE = NativeOp("__native_nat_le",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.BOOLEAN, pure = true,
    ) { args -> PrimitiveNatives.natLte(args.long(0), args.long(1)) }

    private val GT = NativeOp("__native_nat_gt",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.BOOLEAN, pure = true,
    ) { args -> PrimitiveNatives.natGt(args.long(0), args.long(1)) }

    private val GE = NativeOp("__native_nat_ge",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.BOOLEAN, pure = true,
    ) { args -> PrimitiveNatives.natGte(args.long(0), args.long(1)) }

    // ==================== conversions ====================
    /**
     * THE ONE-PARAMETER POINT of the route's parameter-count test (2026-12-15).
     * Body is a sign compare and a fused single-payload `Some`/`None`, so it is
     * as near to nothing as a native gets — paired with `sorted_map::empty`,
     * which is the same shape with ZERO parameters.
     */
    private val FROM_INT = NativeOp("__native_nat_from_int",
        listOf(Param("n", SlotKind.LONG)), SlotKind.OBJECT, pure = true,
    ) { args -> NatNatives.fromInt(args.long(0)) }

    private val TO_INT = NativeOp("__native_nat_to_int",
        listOf(Param("n", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> NatNatives.toInt(args.long(0)) }

    private val TO_STR = NativeOp("__native_nat_to_str",
        listOf(Param("n", SlotKind.LONG)), SlotKind.OBJECT, pure = true,
    ) { args -> NatNatives.toString(args.long(0)) }

    // ==================== typed registrations for BDSL ====================
    init {
        // (long, long) -> long: nat arith (nats are stored as longs).
        TypedNativeHandlers.registerLLL("__native_nat_add", PrimitiveNatives::natAdd)
        TypedNativeHandlers.registerLLL("__native_nat_multiply", PrimitiveNatives::natMultiply)
        TypedNativeHandlers.registerLLL("__native_nat_divide", PrimitiveNatives::natDivide)
        TypedNativeHandlers.registerLLL("__native_nat_modulo", PrimitiveNatives::natModulo)
        TypedNativeHandlers.registerLLL("__native_nat_min", NatNatives::min)
        TypedNativeHandlers.registerLLL("__native_nat_max", NatNatives::max)
        TypedNativeHandlers.registerLLL("__native_nat_pow", NatNatives::pow)
        TypedNativeHandlers.registerLLL("__native_nat_subtract_to_int", NatNatives::subtractToInt)

        // (long, long) -> boolean: nat comparisons.
        TypedNativeHandlers.registerLLB("__native_nat_eq", PrimitiveNatives::natEq)
        TypedNativeHandlers.registerLLB("__native_nat_neq", PrimitiveNatives::natNeq)
        TypedNativeHandlers.registerLLB("__native_nat_lt", PrimitiveNatives::natLt)
        TypedNativeHandlers.registerLLB("__native_nat_le", PrimitiveNatives::natLte)
        TypedNativeHandlers.registerLLB("__native_nat_gt", PrimitiveNatives::natGt)
        TypedNativeHandlers.registerLLB("__native_nat_ge", PrimitiveNatives::natGte)

        // (long) -> long: nat_to_int (nats stored as longs).
        TypedNativeHandlers.registerLL("__native_nat_to_int", NatNatives::toInt)
    }

    // MEZZE_LOG_SCALAR_NATIVE census over `bench/cases/natops` (2026-12-20): the one Nat native
    // still called per element through CallNativeScalar. MEZZE_NO_TYPED_NC=1 = the A side.
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun fromIntT(n: Long): Any = NatNatives.fromInt(n)

    init {
      if (System.getenv("MEZZE_NO_TYPED_NC") == null) {
        TypedNativeHandlers.registerGrowLO("__native_nat_from_int", ::fromIntT) { a -> if (com.mezze.interpreter.values.BigInts.sign(a) as Long >= 0L) com.mezze.interpreter.values.MezzeVariant.some(a) else com.mezze.interpreter.values.MezzeVariant.none() }
      }
    }

    // Batch 4 of the record-ABI census (2026-12-20): the parsers were record-ABI only.
    private val FROM_STRING = NativeOp("__native_nat_from_string", listOf(Param("s", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { a -> NatNatives.fromString(a.string(0)) }
    private val FROM_FLOAT = NativeOp("__native_nat_from_float", listOf(Param("n", SlotKind.DOUBLE)), SlotKind.OBJECT, pure = true,
    ) { a -> NatNatives.fromFloat(a.double(0)) }
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun fromStringT(s: Any): Any = NatNatives.fromString(s as String)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun fromFloatT(n: Double): Any = NatNatives.fromFloat(n)
    init {
      if (System.getenv("MEZZE_NO_TYPED_NC") == null) {
        TypedNativeHandlers.registerOO("__native_nat_from_string", ::fromStringT)
        TypedNativeHandlers.registerDO("__native_nat_from_float", ::fromFloatT)
      }
    }
}
