package com.mezze.interpreter.nodes.builtin.dsl

import com.mezze.interpreter.nodes.builtin.primitives.FracNatives
import com.mezze.language.truffleir.SlotKind

/**
 * Frac natives in DSL form. See FloatOps for the migration pattern.
 *
 * WHY FRAC. It was ENTIRELY UNMEASURED — no ledger row, no bench case, and no
 * bench anywhere even imported the module — while being 14 of the 31 remaining
 * fuser-free candidates for the scalar ABI. `numerator` is the purest trivial
 * body in the whole candidate set: it reads ONE field out of a record. And a
 * `Frac` IS a record, so an undeclared `numerator` marshals a record INTO a
 * per-call `MezzeRecord` in order to read a field out of it.
 *
 * `DequeOps` prices the route this removes; `datetime::instant_from_millis`
 * re-priced it at 7 005 ps on 2026-12-15. The route is worth most where the op's
 * own body is trivial, which is exactly this family.
 *
 * SAFE TO DECLARE: no name here appears anywhere in `ast`, `typechecker` or
 * `bytecode`, so none takes part in fusion — `ChainCanonicalizer` guards every
 * match site with `!node.isScalarABI`, and declaring a FUSABLE op makes the fuser
 * silently refuse the chain.
 *
 * PURITY IS ASSIGNED FROM THE BODIES, NOT ASSUMED. `pure = true` lets the
 * compiler duplicate or ELIDE a call, and eliding one whose only effect is
 * raising a guest error loses the error. `FracNatives.divide` throws
 * `dividingByZero`; `toFloat` and `fromFloat` throw; and `make` — the single
 * constructor, which `add`, `subtract`, `multiply`, `negate`, `abs`, `reduce`
 * and `fromInt` all route through — throws `zeroDenominator`. So only the four
 * that cannot throw for any input claim purity. The scalar ABI does not depend
 * on `pure`: the signature is what moves the call off the record path.
 */
object FracOps {
    /** Forces class load when referenced; used by NativeBootstrap. */
    @JvmField val MARKER: Unit = Unit

    private fun frac(a: NativeArgs, i: Int, name: String) =
        NativeHelpers.asRecord(a.obj(i), name)

    // ==================== Frac -> scalar (TOTAL, so pure) ====================
    private val NUMERATOR = NativeOp("__native_frac_numerator",
        listOf(Param("n", SlotKind.OBJECT)), SlotKind.LONG, pure = true,
    ) { a -> FracNatives.num(frac(a, 0, "n")) }

    private val DENOMINATOR = NativeOp("__native_frac_denominator",
        listOf(Param("n", SlotKind.OBJECT)), SlotKind.LONG, pure = true,
    ) { a -> FracNatives.den(frac(a, 0, "n")) }

    private val LESS_THAN = NativeOp("__native_frac_less_than",
        listOf(Param("l", SlotKind.OBJECT), Param("r", SlotKind.OBJECT)),
        SlotKind.BOOLEAN, pure = true,
    ) { a -> FracNatives.lessThan(frac(a, 0, "l"), frac(a, 1, "r")) }

    private val TO_STR = NativeOp("__native_frac_to_str",
        listOf(Param("n", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { a -> FracNatives.fracToString(frac(a, 0, "n")) }

    // ==================== Arithmetic (routes through `make`, which throws) ====
    private val ADD = NativeOp("__native_frac_add",
        listOf(Param("l", SlotKind.OBJECT), Param("r", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> FracNatives.add(frac(a, 0, "l"), frac(a, 1, "r")) }

    private val SUBTRACT = NativeOp("__native_frac_subtract",
        listOf(Param("l", SlotKind.OBJECT), Param("r", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> FracNatives.subtract(frac(a, 0, "l"), frac(a, 1, "r")) }

    private val MULTIPLY = NativeOp("__native_frac_multiply",
        listOf(Param("l", SlotKind.OBJECT), Param("r", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> FracNatives.multiply(frac(a, 0, "l"), frac(a, 1, "r")) }

    /** Throws `dividingByZero`, so NOT pure: eliding it would lose the error. */
    private val DIVIDE = NativeOp("__native_frac_divide",
        listOf(Param("l", SlotKind.OBJECT), Param("r", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> FracNatives.divide(frac(a, 0, "l"), frac(a, 1, "r")) }

    private val NEGATE = NativeOp("__native_negate_frac",
        listOf(Param("n", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> FracNatives.negate(frac(a, 0, "n")) }

    private val ABS = NativeOp("__native_abs_frac",
        listOf(Param("n", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> FracNatives.abs(frac(a, 0, "n")) }

    private val REDUCE = NativeOp("__native_reduce_frac",
        listOf(Param("n", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> FracNatives.reduce(frac(a, 0, "n")) }

    // ==================== Conversions (throw, so not pure) ================
    private val TO_FLOAT = NativeOp("__native_frac_to_float",
        listOf(Param("n", SlotKind.OBJECT)), SlotKind.DOUBLE,
    ) { a -> FracNatives.toFloat(frac(a, 0, "n")) }

    private val FROM_INT = NativeOp("__native_int_to_frac",
        listOf(Param("n", SlotKind.LONG)), SlotKind.OBJECT,
    ) { a -> FracNatives.fromInt(a.obj(0)) }

    private val FROM_NAT = NativeOp("__native_nat_to_frac",
        listOf(Param("n", SlotKind.LONG)), SlotKind.OBJECT,
    ) { a -> FracNatives.fromInt(a.obj(0)) }

    private val FROM_FLOAT = NativeOp("__native_float_to_frac",
        listOf(Param("f", SlotKind.DOUBLE)), SlotKind.OBJECT,
    ) { a -> FracNatives.fromFloat(a.double(0)) }

    // ==================== Scalar ABI for the three that were record-only ====================
    // `make` THROWS (zero denominator), so it is not pure; equals / greater_than are total.
    private val MAKE = NativeOp("__native_make_frac",
        listOf(Param("numerator", SlotKind.LONG), Param("denominator", SlotKind.LONG)), SlotKind.OBJECT,
    ) { a -> FracNatives.make(a.obj(0), a.obj(1)) }

    private val EQUALS = NativeOp("__native_frac_equals",
        listOf(Param("l", SlotKind.OBJECT), Param("r", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { a -> FracNatives.equals(frac(a, 0, "l"), frac(a, 1, "r")) }

    private val GREATER_THAN = NativeOp("__native_frac_greater_than",
        listOf(Param("l", SlotKind.OBJECT), Param("r", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { a -> FracNatives.greaterThan(frac(a, 0, "l"), frac(a, 1, "r")) }

    // ==================== Typed handlers (no Object[] / PositionalArgs per call) ====================
    // By METHOD REFERENCE to the boundaried entry points in FracNatives (see TypedNativeHandlers.OL
    // for why never through a Kotlin function type). MEZZE_NO_TYPED_FRAC=1 at run time = the A side.
    init {
      if (System.getenv("MEZZE_NO_TYPED_FRAC") == null) {
        TypedNativeHandlers.registerGrowLLO("__native_make_frac", FracNatives::makeT, FracNatives::makeBig)
        TypedNativeHandlers.registerGrowLO("__native_int_to_frac", FracNatives::fromIntT, FracNatives::fromIntBig)
        TypedNativeHandlers.registerGrowLO("__native_nat_to_frac", FracNatives::fromNatT, FracNatives::fromIntBig)
        TypedNativeHandlers.registerGrowOL("__native_frac_numerator", FracNatives::numeratorT, FracNatives::numBig)
        TypedNativeHandlers.registerGrowOL("__native_frac_denominator", FracNatives::denominatorT, FracNatives::denBig)
        TypedNativeHandlers.registerOOO("__native_frac_add", FracNatives::addT)
        TypedNativeHandlers.registerOOO("__native_frac_subtract", FracNatives::subtractT)
        TypedNativeHandlers.registerOOO("__native_frac_multiply", FracNatives::multiplyT)
        TypedNativeHandlers.registerOOO("__native_frac_divide", FracNatives::divideT)
        TypedNativeHandlers.registerOO("__native_negate_frac", FracNatives::negateT)
        TypedNativeHandlers.registerOO("__native_abs_frac", FracNatives::absT)
        TypedNativeHandlers.registerOO("__native_reduce_frac", FracNatives::reduceT)
        TypedNativeHandlers.registerOO("__native_frac_to_str", FracNatives::toStrT)
        TypedNativeHandlers.registerOOB("__native_frac_equals", FracNatives::equalsT)
        TypedNativeHandlers.registerOOB("__native_frac_less_than", FracNatives::lessThanT)
        TypedNativeHandlers.registerOOB("__native_frac_greater_than", FracNatives::greaterThanT)
        TypedNativeHandlers.registerOD("__native_frac_to_float", FracNatives::toFloatT)
      }
    }
}
