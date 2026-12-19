package com.mezze.interpreter.nodes.builtin.dsl

import com.mezze.interpreter.nodes.builtin.primitives.PrimitiveNatives
import com.mezze.language.truffleir.SlotKind

/**
 * Bool natives in DSL form. See FloatOps for the migration pattern.
 *
 * Excluded:
 *  - `__native_bool_to_mut` / `__native_bool_to_immut` — Mut bridging,
 *    stays on the record path until the Mut surface migrates.
 */
object BoolOps {
    /** Forces class load when referenced; used by NativeBootstrap. */
    @JvmField val MARKER: Unit = Unit

    // `inlineOp` IS WHAT MAKES `&&` AND `||` SHORT-CIRCUIT IN A CALLBACK. `a && b` is
    // the `and` method of LogicalAnd; where the compiler resolves it to Bool's impl
    // (the monomorphised path a lambda takes) the impl body is inlined and what is left
    // is THIS native with two scalar arguments — both evaluated. With an inline form
    // declared, that call collapses to an inline AND / OR, and the emitter writes those
    // as conditionals: the right operand runs only when the left leaves the answer
    // open. Found 2026-12-19: `x != 0 && 100 / x > 20` in a filter predicate divided by
    // zero at x = 0 after the direct route had already been fixed.
    //
    // It applies to a direct `bool::and { l = a, r = b }` call too, when its fields are
    // written in that order (the collapse refuses a record written the other way
    // round, which would reorder two evaluations). A call through a function VALUE is
    // an ordinary call and evaluates both.
    private val AND = NativeOp("__native_bool_and",
        listOf(Param("l", SlotKind.BOOLEAN), Param("r", SlotKind.BOOLEAN)), SlotKind.BOOLEAN, pure = true,
        inlineOp = com.mezze.language.truffleir.InlineOp.AND,
    ) { args -> PrimitiveNatives.boolAnd(args.bool(0), args.bool(1)) }

    private val OR = NativeOp("__native_bool_or",
        listOf(Param("l", SlotKind.BOOLEAN), Param("r", SlotKind.BOOLEAN)), SlotKind.BOOLEAN, pure = true,
        inlineOp = com.mezze.language.truffleir.InlineOp.OR,
    ) { args -> PrimitiveNatives.boolOr(args.bool(0), args.bool(1)) }

    private val XOR = NativeOp("__native_bool_xor",
        listOf(Param("l", SlotKind.BOOLEAN), Param("r", SlotKind.BOOLEAN)), SlotKind.BOOLEAN, pure = true,
    ) { args -> PrimitiveNatives.boolXor(args.bool(0), args.bool(1)) }

    private val NOT = NativeOp("__native_bool_not",
        listOf(Param("b", SlotKind.BOOLEAN)), SlotKind.BOOLEAN, pure = true,
    ) { args -> PrimitiveNatives.boolNot(args.bool(0)) }

    private val EQ = NativeOp("__native_bool_eq",
        listOf(Param("l", SlotKind.BOOLEAN), Param("r", SlotKind.BOOLEAN)), SlotKind.BOOLEAN, pure = true,
    ) { args -> PrimitiveNatives.boolEq(args.bool(0), args.bool(1)) }

    private val NEQ = NativeOp("__native_bool_neq",
        listOf(Param("l", SlotKind.BOOLEAN), Param("r", SlotKind.BOOLEAN)), SlotKind.BOOLEAN, pure = true,
    ) { args -> PrimitiveNatives.boolNeq(args.bool(0), args.bool(1)) }

    private val TO_STR = NativeOp("__native_bool_to_str",
        listOf(Param("b", SlotKind.BOOLEAN)), SlotKind.OBJECT, pure = true,
    ) { args -> if (args.bool(0)) "True" else "False" }

    // ==================== typed registrations for BDSL ====================
    init {
        // (boolean, boolean) -> boolean
        TypedNativeHandlers.registerBBB("__native_bool_and", PrimitiveNatives::boolAnd)
        TypedNativeHandlers.registerBBB("__native_bool_or", PrimitiveNatives::boolOr)
        TypedNativeHandlers.registerBBB("__native_bool_xor", PrimitiveNatives::boolXor)
        TypedNativeHandlers.registerBBB("__native_bool_eq", PrimitiveNatives::boolEq)
        TypedNativeHandlers.registerBBB("__native_bool_neq", PrimitiveNatives::boolNeq)

        // (boolean) -> boolean
        TypedNativeHandlers.registerBB("__native_bool_not", PrimitiveNatives::boolNot)
    }
}
