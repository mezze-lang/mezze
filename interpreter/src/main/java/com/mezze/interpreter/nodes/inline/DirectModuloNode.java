package com.mezze.interpreter.nodes.inline;

import com.mezze.interpreter.nodes.MezzeNode;
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.dsl.Fallback;
import com.oracle.truffle.api.dsl.NodeChild;
import com.oracle.truffle.api.bytecode.ForceQuickening;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.nodes.NodeInfo;
import com.oracle.truffle.api.bytecode.OperationProxy;

/**
 * Direct modulo node that takes left and right operands directly.
 *
 * This bypasses the {l, r} record allocation used by BuiltinModNode,
 * enabling much faster arithmetic when the typechecker has resolved
 * concrete types.
 */
@NodeChild(value = "left", type = MezzeNode.class)
@NodeChild(value = "right", type = MezzeNode.class)
@NodeInfo(shortName = "direct-mod")
@OperationProxy.Proxyable(allowUncached = true)
public abstract class DirectModuloNode extends MezzeNode {

    @Specialization
    @ForceQuickening
    public static long modLongs(long left, long right) {
        if (right == 0) {
            CompilerDirectives.transferToInterpreterAndInvalidate();
            throw com.mezze.interpreter.values.MezzeGuestException.dividingByZero("Modulo");
        }
        return left % right;
    }

    /** THE GROWING Int: an operand past 64 bits. Before the doubles case (see DirectAddNode). */
    @Specialization(guards = {"isBigInt(left) || isBigInt(right)", "isIntValue(left)", "isIntValue(right)"})
    public static Object modBig(Object left, Object right) {
        return com.mezze.interpreter.values.BigInts.remainder(left, right);
    }

    public static boolean isBigInt(Object v) { return v instanceof java.math.BigInteger; }

    public static boolean isIntValue(Object v) { return com.mezze.interpreter.values.BigInts.isInt(v); }

    /**
     * Float modulo. Also handles mixed types due to implicit widening.
     */
    @Specialization(replaces = "modLongs")
    public static double modDoubles(double left, double right) {
        return left % right;
    }

    @Fallback
    @TruffleBoundary
    public static Object typeError(Object left, Object right) {
        throw OperandTypeError.binary("modulo", left, "by", right);
    }

    public static DirectModuloNode create(MezzeNode left, MezzeNode right) {
        return DirectModuloNodeGen.create(left, right);
    }
}
