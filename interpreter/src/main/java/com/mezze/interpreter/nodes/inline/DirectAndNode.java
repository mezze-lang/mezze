package com.mezze.interpreter.nodes.inline;

import com.mezze.interpreter.nodes.MezzeNode;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.dsl.Fallback;
import com.oracle.truffle.api.dsl.NodeChild;
import com.oracle.truffle.api.bytecode.ForceQuickening;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.nodes.NodeInfo;
import com.oracle.truffle.api.bytecode.OperationProxy;

/**
 * Direct logical AND node that takes left and right operands directly.
 * Used for method-call syntax: x.and { r = y } (desugared from x && y).
 */
@NodeChild(value = "left", type = MezzeNode.class)
@NodeChild(value = "right", type = MezzeNode.class)
@NodeInfo(shortName = "direct-and")
@OperationProxy.Proxyable(allowUncached = true)
public abstract class DirectAndNode extends MezzeNode {

    @Specialization
    @ForceQuickening
    public static boolean andBooleans(boolean left, boolean right) {
        // `&`, not `&&`: both operands are already evaluated (an operation proxy evaluates every child), so the
        // answer is the same, and `&` carries no branch — the fused loop's branch-free filter relies on it
        // (2026-12-24: `&&` kept a per-element branch that mispredicts on a set's hash order).
        return left & right;
    }

    @Fallback
    @TruffleBoundary
    public static Object typeError(Object left, Object right) {
        throw OperandTypeError.binary("apply `&&` to", left, "and", right);
    }

    public static DirectAndNode create(MezzeNode left, MezzeNode right) {
        return DirectAndNodeGen.create(left, right);
    }
}
