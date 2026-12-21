package com.mezze.datastructures.nodes;

import com.mezze.datastructures.seq.LongSeqStorage;
import com.mezze.datastructures.seq.MezzeSeq;
import com.mezze.datastructures.util.ExactLong;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.bytecode.OperationProxy;
import com.oracle.truffle.api.dsl.GenerateUncached;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.nodes.NodeInfo;

/**
 * Sum a MezzeSeq of longs into a primitive long via a scalar counted
 * loop over LongSeqStorage.getArray(). No boxing, no MezzeRecord alloc,
 * no per-iteration @TruffleBoundary. Peer of {@link SeqReduceLongSIMDNode}
 * minus the SIMD path — per SeqNatives.sum:746-752 the scalar loop wins
 * on SVM/AOT because native-image has no LongVector intrinsic.
 */
@NodeInfo(shortName = "seq-sum-long-scalar")
@OperationProxy.Proxyable(allowUncached = true)
@GenerateUncached
public abstract class SeqSumLongScalarNode extends Node {

    public abstract Object execute(MezzeSeq<?> seq);

    /**
     * EXACT (the growing Int, 2026-12-21; it used to wrap — B-22). The sum splits each element into its high
     * and low 32 bits ({@link ExactLong}), so the loop stays branch-free; a total past 64 bits throws and the
     * site moves to {@link #doLongGrow}. An array VIEW (take / drop / slice) is read in place.
     */
    @Specialization(guards = "isLongStorage(seq)", rewriteOn = ArithmeticException.class)
    public static long doLongStorage(MezzeSeq<?> seq) {
        LongSeqStorage ls = (LongSeqStorage) seq.getStorage();
        long[] data = ls.rawData();
        int off = ls.rawOffset();
        if (data == null) { data = ls.getArray(); off = 0; }
        return ExactLong.sumOrThrow(data, off, ls.size());
    }

    @Specialization(guards = "isLongStorage(seq)", replaces = "doLongStorage")
    public static Object doLongGrow(MezzeSeq<?> seq) {
        LongSeqStorage ls = (LongSeqStorage) seq.getStorage();
        long[] data = ls.rawData();
        int off = ls.rawOffset();
        if (data == null) { data = ls.getArray(); off = 0; }
        return ExactLong.sum(data, off, ls.size());
    }

    /** Boxed storage: Longs and BigIntegers alike (a seq that holds a grown Int is never long-backed). */
    @Specialization(guards = "!isLongStorage(seq)")
    @TruffleBoundary
    public static Object doBoxed(MezzeSeq<?> seq) {
        return ExactLong.sumObjects(seq);
    }

    public static boolean isLongStorage(MezzeSeq<?> seq) {
        return seq.getStorage() instanceof LongSeqStorage;
    }
}
