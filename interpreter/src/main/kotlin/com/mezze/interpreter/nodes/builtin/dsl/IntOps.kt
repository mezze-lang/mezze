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
        TypedNativeHandlers.registerGrowLL("__native_int_from_nat", ::intFromNatT) { a -> a }
        TypedNativeHandlers.registerGrowLD("__native_int_to_float", ::intToFloatT, com.mezze.interpreter.values.BigInts::toFloat)
      }
    }

    private val ABS = NativeOp("__native_int_abs",
        listOf(Param("n", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> com.mezze.interpreter.values.BigInts.abs(args.obj(0)) }

    private val NEG = NativeOp("__native_int_neg",
        listOf(Param("n", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> com.mezze.interpreter.values.BigInts.negate(args.obj(0)) }

    private val SIGN = NativeOp("__native_int_sign",
        listOf(Param("n", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> com.mezze.interpreter.values.BigInts.sign(args.obj(0)) }

    // ==================== binary Int, Int -> Int ====================
    private val ADD = NativeOp("__native_int_add",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.LONG,
        pure = true, inlineOp = InlineOp.ADD,
    ) { args -> com.mezze.interpreter.values.BigInts.add(args.obj(0), args.obj(1)) }

    private val SUBTRACT = NativeOp("__native_int_subtract",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.LONG,
        pure = true, inlineOp = InlineOp.SUB,
    ) { args -> com.mezze.interpreter.values.BigInts.subtract(args.obj(0), args.obj(1)) }

    private val MULTIPLY = NativeOp("__native_int_multiply",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.LONG,
        pure = true, inlineOp = InlineOp.MUL,
    ) { args -> com.mezze.interpreter.values.BigInts.multiply(args.obj(0), args.obj(1)) }

    private val DIVIDE = NativeOp("__native_int_divide",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.LONG,
        pure = true, inlineOp = InlineOp.DIV,
    ) { args -> com.mezze.interpreter.values.BigInts.divide(args.obj(0), args.obj(1)) }

    private val MODULO = NativeOp("__native_int_modulo",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.LONG,
        pure = true, inlineOp = InlineOp.MOD,
    ) { args -> com.mezze.interpreter.values.BigInts.remainder(args.obj(0), args.obj(1)) }

    private val MIN = NativeOp("__native_int_min",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> com.mezze.interpreter.values.BigInts.min(args.obj(0), args.obj(1)) }

    private val MAX = NativeOp("__native_int_max",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> com.mezze.interpreter.values.BigInts.max(args.obj(0), args.obj(1)) }

    private val POW = NativeOp("__native_int_pow",
        listOf(Param("base", SlotKind.LONG), Param("exp", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> com.mezze.interpreter.values.BigInts.pow(args.obj(0), args.obj(1)) }

    private val GCD = NativeOp("__native_int_gcd",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> com.mezze.interpreter.values.BigInts.gcd(args.obj(0), args.obj(1)) }

    private val LCM = NativeOp("__native_int_lcm",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> com.mezze.interpreter.values.BigInts.lcm(args.obj(0), args.obj(1)) }

    // ==================== ternary clamp ====================
    private val CLAMP = NativeOp("__native_int_clamp",
        listOf(Param("n", SlotKind.LONG), Param("min", SlotKind.LONG), Param("max", SlotKind.LONG)),
        SlotKind.LONG, pure = true,
    ) { args -> com.mezze.interpreter.values.BigInts.clamp(args.obj(0), args.obj(1), args.obj(2)) }

    // ==================== Int -> Bool predicates ====================
    private val IS_EVEN = NativeOp("__native_int_is_even",
        listOf(Param("n", SlotKind.LONG)), SlotKind.BOOLEAN, pure = true,
    ) { args -> com.mezze.interpreter.values.BigInts.isEven(args.obj(0)) }

    private val IS_ODD = NativeOp("__native_int_is_odd",
        listOf(Param("n", SlotKind.LONG)), SlotKind.BOOLEAN, pure = true,
    ) { args -> !com.mezze.interpreter.values.BigInts.isEven(args.obj(0)) }

    // ==================== Int, Int -> Bool comparisons ====================
    private val EQ = NativeOp("__native_int_eq",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.BOOLEAN,
        pure = true, inlineOp = InlineOp.EQ,
    ) { args -> com.mezze.interpreter.values.BigInts.eq(args.obj(0), args.obj(1)) }

    private val NEQ = NativeOp("__native_int_neq",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.BOOLEAN,
        pure = true, inlineOp = InlineOp.NEQ,
    ) { args -> !com.mezze.interpreter.values.BigInts.eq(args.obj(0), args.obj(1)) }

    private val LT = NativeOp("__native_int_lt",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.BOOLEAN,
        pure = true, inlineOp = InlineOp.LT,
    ) { args -> com.mezze.interpreter.values.BigInts.compare(args.obj(0), args.obj(1)) < 0 }

    private val LE = NativeOp("__native_int_le",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.BOOLEAN,
        pure = true, inlineOp = InlineOp.LE,
    ) { args -> com.mezze.interpreter.values.BigInts.compare(args.obj(0), args.obj(1)) <= 0 }

    private val GT = NativeOp("__native_int_gt",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.BOOLEAN,
        pure = true, inlineOp = InlineOp.GT,
    ) { args -> com.mezze.interpreter.values.BigInts.compare(args.obj(0), args.obj(1)) > 0 }

    private val GE = NativeOp("__native_int_ge",
        listOf(Param("l", SlotKind.LONG), Param("r", SlotKind.LONG)), SlotKind.BOOLEAN,
        pure = true, inlineOp = InlineOp.GE,
    ) { args -> com.mezze.interpreter.values.BigInts.compare(args.obj(0), args.obj(1)) >= 0 }

    // ==================== conversions ====================
    private val FROM_NAT = NativeOp("__native_int_from_nat",
        listOf(Param("n", SlotKind.LONG)), SlotKind.LONG, pure = true,
    ) { args -> args.obj(0) }   // Nat and Int share the growing representation

    private val TO_FLOAT = NativeOp("__native_int_to_float",
        listOf(Param("n", SlotKind.LONG)), SlotKind.DOUBLE, pure = true,
    ) { args -> com.mezze.interpreter.values.BigInts.toFloat(args.obj(0)) }

    // to_nat returns Option<Nat> — None when n is negative.
    private val TO_NAT = NativeOp("__native_int_to_nat",
        listOf(Param("n", SlotKind.LONG)), SlotKind.OBJECT, pure = true,
    ) { args ->
        val n = args.obj(0)
        if (com.mezze.interpreter.values.BigInts.sign(n) as Long >= 0L) MezzeVariant.some(n) else MezzeVariant.none()
    }

    private val TO_STR = NativeOp("__native_int_to_str",
        listOf(Param("n", SlotKind.LONG)), SlotKind.OBJECT, pure = true,
    ) { args -> com.mezze.interpreter.values.BigInts.toString(args.obj(0)) }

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
        TypedNativeHandlers.registerGrowLLL("__native_int_add", PrimitiveNatives::intAdd, com.mezze.interpreter.values.BigInts::add)
        TypedNativeHandlers.registerGrowLLL("__native_int_subtract", PrimitiveNatives::intSubtract, com.mezze.interpreter.values.BigInts::subtract)
        TypedNativeHandlers.registerGrowLLL("__native_int_multiply", PrimitiveNatives::intMultiply, com.mezze.interpreter.values.BigInts::multiply)
        TypedNativeHandlers.registerGrowLLL("__native_int_divide", PrimitiveNatives::intDivide, com.mezze.interpreter.values.BigInts::divide)
        TypedNativeHandlers.registerGrowLLL("__native_int_modulo", PrimitiveNatives::intModulo, com.mezze.interpreter.values.BigInts::remainder)
        TypedNativeHandlers.registerGrowLLL("__native_int_min", PrimitiveNatives::intMin, com.mezze.interpreter.values.BigInts::min)
        TypedNativeHandlers.registerGrowLLL("__native_int_max", PrimitiveNatives::intMax, com.mezze.interpreter.values.BigInts::max)
        TypedNativeHandlers.registerGrowLLL("__native_int_pow", PrimitiveNatives::intPow, com.mezze.interpreter.values.BigInts::pow)
        TypedNativeHandlers.registerGrowLLL("__native_int_gcd", NativeHelpers::intGcd, com.mezze.interpreter.values.BigInts::gcd)
        TypedNativeHandlers.registerGrowLLL("__native_int_lcm", NativeHelpers::intLcm, com.mezze.interpreter.values.BigInts::lcm)

        // (long) -> long
        TypedNativeHandlers.registerGrowLL("__native_int_abs", PrimitiveNatives::intAbs, com.mezze.interpreter.values.BigInts::abs)
        TypedNativeHandlers.registerGrowLL("__native_int_neg", PrimitiveNatives::intNegate, com.mezze.interpreter.values.BigInts::negate)
        TypedNativeHandlers.registerGrowLL("__native_int_sign", PrimitiveNatives::intSign, com.mezze.interpreter.values.BigInts::sign)

        // (long, long) -> boolean
        TypedNativeHandlers.registerGrowLLB("__native_int_eq", PrimitiveNatives::intEq, com.mezze.interpreter.values.BigInts::eq)
        TypedNativeHandlers.registerGrowLLB("__native_int_neq", PrimitiveNatives::intNeq) { a, b -> !com.mezze.interpreter.values.BigInts.eq(a, b) }
        TypedNativeHandlers.registerGrowLLB("__native_int_lt", PrimitiveNatives::intLt) { a, b -> com.mezze.interpreter.values.BigInts.compare(a, b) < 0 }
        TypedNativeHandlers.registerGrowLLB("__native_int_le", PrimitiveNatives::intLte) { a, b -> com.mezze.interpreter.values.BigInts.compare(a, b) <= 0 }
        TypedNativeHandlers.registerGrowLLB("__native_int_gt", PrimitiveNatives::intGt) { a, b -> com.mezze.interpreter.values.BigInts.compare(a, b) > 0 }
        TypedNativeHandlers.registerGrowLLB("__native_int_ge", PrimitiveNatives::intGte) { a, b -> com.mezze.interpreter.values.BigInts.compare(a, b) >= 0 }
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
        TypedNativeHandlers.registerGrowLO("__native_int_to_nat", ::toNatT) { a -> if (com.mezze.interpreter.values.BigInts.sign(a) as Long >= 0L) MezzeVariant.some(a) else MezzeVariant.none() }
        TypedNativeHandlers.registerOO("__native_int_from_string", ::fromStrT)
      }
    }
}

/** The exception-free parse (PrimitiveNatives.parseLongOrNull) as an Option. */
internal object PrimitiveNativesParse {
    fun long(s: String): Any =
        com.mezze.interpreter.nodes.builtin.primitives.PrimitiveNatives.parseLongOrNull(s)?.let { MezzeVariant.some(it) } ?: MezzeVariant.none()
}
