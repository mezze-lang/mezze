package com.mezze.interpreter.nodes.builtin.dsl

import com.mezze.interpreter.nodes.builtin.primitives.PrimitiveNatives
import com.mezze.interpreter.values.MezzeVariant
import com.mezze.language.truffleir.InlineOp
import com.mezze.language.truffleir.SlotKind

/**
 * Int natives in DSL form.
 *
 * Excluded:
 *  - `__native_int_to_mut` / `__native_int_to_immut` — Mut bridging,
 *    stays on the record path.
 *  - `__native_int_to_frac` — returns a MezzeRecord (Frac), kept on
 *    legacy path with the rest of Frac (which takes record args too).
 */
object IntOps {
    /** Forces class load when referenced; used by NativeBootstrap. */
    @JvmField val MARKER: Unit = Unit

    // ==================== unary Int -> Int ====================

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

    private fun intClampT(v: Long, lo: Long, hi: Long): Long = PrimitiveNatives.intClamp(v, lo, hi)
    private fun intFromNatT(n: Long): Long = n
    private fun intToFloatT(n: Long): Double = PrimitiveNatives.intToFloat(n)

    init {
      if (System.getenv("MEZZE_NO_TYPED_CHEAP") == null) {
        TypedNativeHandlers.registerLLLL("__native_int_clamp", ::intClampT)
        TypedNativeHandlers.registerLL("__native_int_from_nat", ::intFromNatT)
        TypedNativeHandlers.registerLD("__native_int_to_float", ::intToFloatT)
      }
    }

    private val ABS = NativeOp("__native_int_abs",
        listOf(Param("n", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> PrimitiveNatives.intAbs(args.long(0)) }

    private val NEG = NativeOp("__native_int_neg",
        listOf(Param("n", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> PrimitiveNatives.intNegate(args.long(0)) }

    private val SIGN = NativeOp("__native_int_sign",
        listOf(Param("n", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> PrimitiveNatives.intSign(args.long(0)) }

    // ==================== binary Int, Int -> Int ====================
    private val ADD = NativeOp("__native_int_add",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.LONG,
        pure = true, inlineOp = InlineOp.ADD,
    ) { args -> PrimitiveNatives.intAdd(args.long(0), args.long(1)) }

    private val SUBTRACT = NativeOp("__native_int_subtract",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.LONG,
        pure = true, inlineOp = InlineOp.SUB,
    ) { args -> PrimitiveNatives.intSubtract(args.long(0), args.long(1)) }

    private val MULTIPLY = NativeOp("__native_int_multiply",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.LONG,
        pure = true, inlineOp = InlineOp.MUL,
    ) { args -> PrimitiveNatives.intMultiply(args.long(0), args.long(1)) }

    private val DIVIDE = NativeOp("__native_int_divide",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.LONG,
        pure = true, inlineOp = InlineOp.DIV,
    ) { args -> PrimitiveNatives.intDivide(args.long(0), args.long(1)) }

    private val MODULO = NativeOp("__native_int_modulo",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.LONG,
        pure = true, inlineOp = InlineOp.MOD,
    ) { args -> PrimitiveNatives.intModulo(args.long(0), args.long(1)) }

    private val MIN = NativeOp("__native_int_min",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> PrimitiveNatives.intMin(args.long(0), args.long(1)) }

    private val MAX = NativeOp("__native_int_max",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> PrimitiveNatives.intMax(args.long(0), args.long(1)) }

    private val POW = NativeOp("__native_int_pow",
        listOf(Param("base", SlotKind.LONG), Param("exp", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> PrimitiveNatives.intPow(args.long(0), args.long(1)) }

    private val GCD = NativeOp("__native_int_gcd",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> NativeHelpers.intGcd(args.long(0), args.long(1)) }

    private val LCM = NativeOp("__native_int_lcm",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> NativeHelpers.intLcm(args.long(0), args.long(1)) }

    // ==================== ternary clamp ====================
    private val CLAMP = NativeOp("__native_int_clamp",
        listOf(Param("n", SlotKind.LONG), Param("min", SlotKind.LONG), Param("max", SlotKind.LONG)),
        SlotKind.LONG, pure = true,
    ) { args -> PrimitiveNatives.intClamp(args.long(0), args.long(1), args.long(2)) }

    // ==================== Int -> Bool predicates ====================
    private val IS_EVEN = NativeOp("__native_int_is_even",
        listOf(Param("n", SlotKind.LONG)), SlotKind.BOOLEAN, pure = true,
    ) { args -> args.long(0) % 2L == 0L }

    private val IS_ODD = NativeOp("__native_int_is_odd",
        listOf(Param("n", SlotKind.LONG)), SlotKind.BOOLEAN, pure = true,
    ) { args -> args.long(0) % 2L != 0L }

    // ==================== Int, Int -> Bool comparisons ====================
    private val EQ = NativeOp("__native_int_eq",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.BOOLEAN,
        pure = true, inlineOp = InlineOp.EQ,
    ) { args -> PrimitiveNatives.intEq(args.long(0), args.long(1)) }

    private val NEQ = NativeOp("__native_int_neq",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.BOOLEAN,
        pure = true, inlineOp = InlineOp.NEQ,
    ) { args -> PrimitiveNatives.intNeq(args.long(0), args.long(1)) }

    private val LT = NativeOp("__native_int_lt",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.BOOLEAN,
        pure = true, inlineOp = InlineOp.LT,
    ) { args -> PrimitiveNatives.intLt(args.long(0), args.long(1)) }

    private val LE = NativeOp("__native_int_le",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.BOOLEAN,
        pure = true, inlineOp = InlineOp.LE,
    ) { args -> PrimitiveNatives.intLte(args.long(0), args.long(1)) }

    private val GT = NativeOp("__native_int_gt",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.BOOLEAN,
        pure = true, inlineOp = InlineOp.GT,
    ) { args -> PrimitiveNatives.intGt(args.long(0), args.long(1)) }

    private val GE = NativeOp("__native_int_ge",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.BOOLEAN,
        pure = true, inlineOp = InlineOp.GE,
    ) { args -> PrimitiveNatives.intGte(args.long(0), args.long(1)) }

    // ==================== conversions ====================
    private val FROM_NAT = NativeOp("__native_int_from_nat",
        listOf(Param("n", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> args.long(0) }

    private val TO_FLOAT = NativeOp("__native_int_to_float",
        listOf(Param("n", SlotKind.LONG)), SlotKind.DOUBLE, pure = true,
    ) { args -> PrimitiveNatives.intToFloat(args.long(0)) }

    // to_nat returns Option<Nat> — None when n is negative.
    private val TO_NAT = NativeOp("__native_int_to_nat",
        listOf(Param("n", SlotKind.LONG)), SlotKind.OBJECT, pure = true,
    ) { args ->
        val n = args.long(0)
        if (n >= 0) MezzeVariant.some(n) else MezzeVariant.none()
    }

    private val TO_STR = NativeOp("__native_int_to_str",
        listOf(Param("n", SlotKind.LONG)), SlotKind.OBJECT, pure = true,
    ) { args -> PrimitiveNatives.intToString(args.long(0)) }

    // from_str: parse string → Option Int. Trims whitespace to match
    // NativeDispatch.intFromString.
    private val FROM_STR = NativeOp("__native_int_from_string",
        listOf(Param("s", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { args ->
        PrimitiveNativesParse.long(args.string(0))
    }

    // ==================== typed registrations for BDSL ====================
    // These bypass the untyped NativeHandler dispatch for the hot ops.
    // See TypedNativeHandlers.java for the interface + registry.
    init {
        // (long, long) -> long
        TypedNativeHandlers.registerLLL("__native_int_add", PrimitiveNatives::intAdd)
        TypedNativeHandlers.registerLLL("__native_int_subtract", PrimitiveNatives::intSubtract)
        TypedNativeHandlers.registerLLL("__native_int_multiply", PrimitiveNatives::intMultiply)
        TypedNativeHandlers.registerLLL("__native_int_divide", PrimitiveNatives::intDivide)
        TypedNativeHandlers.registerLLL("__native_int_modulo", PrimitiveNatives::intModulo)
        TypedNativeHandlers.registerLLL("__native_int_min", PrimitiveNatives::intMin)
        TypedNativeHandlers.registerLLL("__native_int_max", PrimitiveNatives::intMax)
        TypedNativeHandlers.registerLLL("__native_int_pow", PrimitiveNatives::intPow)
        TypedNativeHandlers.registerLLL("__native_int_gcd", NativeHelpers::intGcd)
        TypedNativeHandlers.registerLLL("__native_int_lcm", NativeHelpers::intLcm)

        // (long) -> long
        TypedNativeHandlers.registerLL("__native_int_abs", PrimitiveNatives::intAbs)
        TypedNativeHandlers.registerLL("__native_int_neg", PrimitiveNatives::intNegate)
        TypedNativeHandlers.registerLL("__native_int_sign", PrimitiveNatives::intSign)

        // (long, long) -> boolean
        TypedNativeHandlers.registerLLB("__native_int_eq", PrimitiveNatives::intEq)
        TypedNativeHandlers.registerLLB("__native_int_neq", PrimitiveNatives::intNeq)
        TypedNativeHandlers.registerLLB("__native_int_lt", PrimitiveNatives::intLt)
        TypedNativeHandlers.registerLLB("__native_int_le", PrimitiveNatives::intLte)
        TypedNativeHandlers.registerLLB("__native_int_gt", PrimitiveNatives::intGt)
        TypedNativeHandlers.registerLLB("__native_int_ge", PrimitiveNatives::intGte)
    }

    // ==================== Typed handlers for the per-element generic calls ====================
    // MEZZE_LOG_SCALAR_NATIVE census (2026-12-20); both build an Option, behind a boundary.
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun toNatT(n: Long): Any = if (n >= 0) MezzeVariant.some(n) else MezzeVariant.none()

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun fromStrT(s: Any): Any =
        PrimitiveNativesParse.long(s as String)

    init {
      if (System.getenv("MEZZE_NO_TYPED_HOT") == null) {
        TypedNativeHandlers.registerLO("__native_int_to_nat", ::toNatT)
        TypedNativeHandlers.registerOO("__native_int_from_string", ::fromStrT)
      }
    }
}

/** The exception-free parse (PrimitiveNatives.parseLongOrNull) as an Option. */
internal object PrimitiveNativesParse {
    fun long(s: String): Any =
        com.mezze.interpreter.nodes.builtin.primitives.PrimitiveNatives.parseLongOrNull(s)?.let { MezzeVariant.some(it) } ?: MezzeVariant.none()
}
