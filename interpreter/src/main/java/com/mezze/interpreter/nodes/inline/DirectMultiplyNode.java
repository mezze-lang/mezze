package com.mezze.interpreter.nodes.inline;

import com.mezze.interpreter.nodes.MezzeNode;
import com.mezze.interpreter.values.MezzeGuestException;
import com.mezze.interpreter.values.MezzeRecord;
import com.mezze.interpreter.values.MezzeSuspend;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.dsl.Fallback;
import com.oracle.truffle.api.dsl.NodeChild;
import com.oracle.truffle.api.bytecode.ForceQuickening;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.NodeInfo;
import com.oracle.truffle.api.bytecode.OperationProxy;
import com.oracle.truffle.api.nodes.UnexpectedResultException;

/**
 * Direct multiplication node that takes left and right operands directly.
 *
 * This bypasses the {l, r} record allocation used by BuiltinMulNode,
 * enabling much faster arithmetic when the typechecker has resolved
 * concrete types.
 */
@NodeChild(value = "left", type = MezzeNode.class)
@NodeChild(value = "right", type = MezzeNode.class)
@NodeInfo(shortName = "direct-mul")
@OperationProxy.Proxyable(allowUncached = true)
public abstract class DirectMultiplyNode extends MezzeNode {

    /** Typed execute methods so callers in tail-call hot loops can read
     *  the result without boxing through execute(). */
    @Override
    public abstract long executeLong(VirtualFrame frame) throws UnexpectedResultException;

    @Override
    public abstract double executeDouble(VirtualFrame frame) throws UnexpectedResultException;

    /**
     * Overflow THROWS, it does not widen.
     *
     * This used to answer `(double) left * (double) right`. `Int` is a 64-bit
     * signed long, so a result outside that range has no representable `Int` — and
     * returning a Double made a function declared `-> Int` produce one. Unsound
     * rather than imprecise: the Double flowed through comparisons unnoticed and blew
     * up only where something cast it back, which is why it surfaced as
     * `ClassCastException: Double cannot be cast to Long` from the VALUE RENDERER,
     * nowhere near the arithmetic. See S-6.
     *
     * Fatal and uncatchable, exactly as `/ 0` is — the same kind of situation, an
     * operation with no answer in the type, so it fails the same way.
     *
     * ## Why a try/catch and not `rewriteOn` + a throwing fallback
     *
     * The obvious edit — leave `rewriteOn = ArithmeticException.class` and make the
     * overflow specialization throw — carries `replaces = "mulLongs"`, so the FIRST
     * overflow at a site would remove the long specialization and every later
     * addition there would take the throwing one. `3 + 4` after one overflow would
     * fail. Catching here means there is never a state in which the long path has
     * been replaced.
     */
    @Specialization(rewriteOn = ArithmeticException.class)
    @ForceQuickening
    public static long mulLongs(long left, long right) {
        return Math.multiplyExact(left, right);
    }

    /**
     * THE GROWING Int (USER 2026-12-21). A site whose long multiplication overflowed lands here: the exact
     * long result, or a BigInteger past 64 bits. Declared BEFORE `mulDoubles`, so the long-to-double
     * implicit cast can never again take an Int multiplication (the S-6 widening was exactly that).
     */
    @Specialization(replaces = "mulLongs")
    public static Object mulLongsGrow(long left, long right) {
        return com.mezze.interpreter.values.BigInts.multiply(left, right);
    }

    /** An Int operand already past 64 bits (either side). */
    @Specialization(guards = {"isBigInt(left) || isBigInt(right)", "isIntValue(left)", "isIntValue(right)"})
    public static Object mulLongsBig(Object left, Object right) {
        return com.mezze.interpreter.values.BigInts.multiply(left, right);
    }

    public static boolean isBigInt(Object v) { return v instanceof java.math.BigInteger; }

    public static boolean isIntValue(Object v) { return com.mezze.interpreter.values.BigInts.isInt(v); }

    /**
     * Float multiplication. Also handles mixed types due to implicit widening.
     */
    @Specialization(replaces = "mulLongs")
    public static double mulDoubles(double left, double right) {
        return left * right;
    }

    @Specialization(guards = {"isFrac(left)", "isFrac(right)"})
    public static MezzeRecord mulFractions(MezzeRecord left, MezzeRecord right) {
        return FractionHelper.multiplyFractions(left, right);
    }

    public static boolean isFrac(Object value) {
        return FractionHelper.isFraction(value);
    }

    /**
     * MezzeSuspend propagation: if either operand is suspended, propagate it.
     */
    @Specialization(guards = "isSuspended(left)")
    public static MezzeSuspend mulLeftSuspended(MezzeSuspend left, Object right) {
        return left;
    }

    @Specialization(guards = "isSuspended(right)")
    public static MezzeSuspend mulRightSuspended(Object left, MezzeSuspend right) {
        return right;
    }

    public static boolean isSuspended(Object value) {
        return value instanceof MezzeSuspend;
    }

    @Fallback
    @TruffleBoundary
    public static Object typeError(Object left, Object right) {
        throw OperandTypeError.binary("multiply", left, "and", right);
    }

    public static DirectMultiplyNode create(MezzeNode left, MezzeNode right) {
        return DirectMultiplyNodeGen.create(left, right);
    }
}
