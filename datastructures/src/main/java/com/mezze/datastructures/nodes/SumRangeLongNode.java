package com.mezze.datastructures.nodes;

import com.mezze.datastructures.util.ExactLong;
import com.oracle.truffle.api.bytecode.OperationProxy;
import com.oracle.truffle.api.dsl.GenerateUncached;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.nodes.NodeInfo;

/**
 * Sum {@code start + (start+1) + … + (end-1) + init} in closed form — no seq
 * materialization, no loop. Mirrors {@link SeqSumLongScalarNode}'s shape for the
 * range-fused fold-add case.
 *
 * This is the ADD-op specialization of the range-fused fold. Emitted by
 * {@code BytecodeCompiler.tryEmitFusedFold}'s range branch when the
 * folder is {@code {acc,x} -> acc + x} — collapses a Block/While with
 * multiple BDSL locals into one Java {@code for} loop.
 */
@NodeInfo(shortName = "sum-range-long")
@OperationProxy.Proxyable(allowUncached = true)
@GenerateUncached
public abstract class SumRangeLongNode extends Node {

    public abstract Object execute(long start, long end, Object init);

    /**
     * CLOSED FORM, exact: {@code init + n * (start + end - 1) / 2}. It was a counted loop (66 ps an element)
     * that WRAPPED past 64 bits; for the growing Int (2026-12-21) any overflow throws and the site moves to
     * {@link #doGrow}. One of {@code n} and {@code start + end - 1} is even, so halving first is exact.
     */
    @Specialization(rewriteOn = ArithmeticException.class)
    public static long doSum(long start, long end, long init) {
        if (end <= start) return init;
        long n = Math.subtractExact(end, start);
        long t = Math.subtractExact(Math.addExact(start, end), 1);
        long s = (n & 1) == 0 ? Math.multiplyExact(n >> 1, t) : Math.multiplyExact(n, t >> 1);
        return Math.addExact(init, s);
    }

    /** Past 64 bits, or an {@code init} that already grew. */
    @Specialization(replaces = "doSum")
    public static Object doGrow(long start, long end, Object init) {
        return ExactLong.sumRange(start, end, init);
    }
}
