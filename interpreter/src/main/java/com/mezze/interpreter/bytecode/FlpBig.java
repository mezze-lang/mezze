package com.mezze.interpreter.bytecode;

import com.mezze.datastructures.list.MezzeList;
import com.mezze.datastructures.seq.MezzeSeq;
import com.mezze.interpreter.values.BigInts;
import com.mezze.interpreter.values.MezzeVariant;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Iterator;

/**
 * The fused long pipeline (FusedLongPipeline / FusedLongRangePipeline) in GROWING-Int form: the same packed
 * config, evaluated on Int values in either representation (BigInts). It runs only when the long loop met a
 * value outside 64 bits — an op that overflowed (the long loop then RESTARTS here: every stage is pure, so
 * re-running from the first element is unobservable) or a source that already holds BigIntegers.
 *
 * <p>Before the growing Int (2026-12-21) the long loop WRAPPED, a silent wrong answer (B-22: `seq::sum`
 * wrapped while `+` trapped).
 */
final class FlpBig {

    private FlpBig() {
    }

    /** A source of Int elements, at most {@code n} of them. */
    interface Source {
        /** The next element, or null at the end. */
        Object next();
    }

    static Source ofArray(long[] data, int off, int n) {
        return new Source() {
            int i;

            @Override
            public Object next() {
                return i < n ? (Object) data[off + i++] : null;
            }
        };
    }

    static Source ofRange(long start, int n) {
        return new Source() {
            int i;

            @Override
            public Object next() {
                return i < n ? (Object) (start + i++) : null;
            }
        };
    }

    static Source ofIterator(Iterator<?> it, int n) {
        return new Source() {
            int i;

            @Override
            public Object next() {
                if (i >= n || !it.hasNext()) return null;
                i++;
                return it.next();
            }
        };
    }

    private static Object op(int op, Object a, Object b) {
        return MezzeBytecodeRootNode.FusedLongPipeline.flpOpBig(op, a, b);
    }

    private static boolean cmp(int op, Object a, Object b) {
        return MezzeBytecodeRootNode.FusedLongPipeline.flpCmpBig(op, a, b);
    }

    private static Object extraMaps(int extraOps, long[] extraLits, Object v) {
        for (int s = 0; s < MezzeBytecodeRootNode.FLP_MAX_EXTRA_MAPS; s++) {
            int field = (extraOps >>> (s * 5)) & 0x1F;
            if (field == 0) break;
            int o = (field & 0xF) - 1;
            boolean self = (field & 0x10) != 0;
            v = op(o, v, self ? v : (Object) extraLits[s]);
        }
        return v;
    }

    @TruffleBoundary
    static Object eval(int config, int extraOps, long[] extraLits, Source src,
                       Object mapOperand, Object filterPreRhs, Object filterCmpRhs,
                       Object sinkPredPreRhs, Object sinkPredCmpRhs, Object foldInit) {
        int sinkKind      = config & 0xF;
        int mapOp         = ((config >> 4) & 0xF) - 1;
        int filterPreOp   = ((config >> 8) & 0xF) - 1;
        int filterCmpOp   = ((config >> 12) & 0xF) - 1;
        int sinkPredPreOp = ((config >> 16) & 0xF) - 1;
        int sinkPredCmpOp = ((config >> 20) & 0xF) - 1;
        int foldOp        = ((config >> 24) & 0xF) - 1;
        boolean selfMap   = (config & (1 << 28)) != 0;
        boolean filterFirst = (config & (1 << 29)) != 0;

        Object acc = foldInit;
        boolean reduceNeedInit = sinkKind == MezzeBytecodeRootNode.FLP_SINK_REDUCE;
        boolean materializes = sinkKind == MezzeBytecodeRootNode.FLP_SINK_TO_SEQ
                || sinkKind == MezzeBytecodeRootNode.FLP_SINK_TO_LIST;
        ArrayList<Object> mat = materializes ? new ArrayList<>() : null;
        boolean found = false;
        Object foundVal = null;

        for (Object v = src.next(); v != null; v = src.next()) {
            if (filterFirst && filterCmpOp >= 0) {
                Object fv = filterPreOp >= 0 ? op(filterPreOp, v, filterPreRhs) : v;
                if (!cmp(filterCmpOp, fv, filterCmpRhs)) continue;
            }
            if (mapOp >= 0) v = op(mapOp, v, selfMap ? v : mapOperand);
            if (extraOps != 0) v = extraMaps(extraOps, extraLits, v);
            if (!filterFirst && filterCmpOp >= 0) {
                Object fv = filterPreOp >= 0 ? op(filterPreOp, v, filterPreRhs) : v;
                if (!cmp(filterCmpOp, fv, filterCmpRhs)) continue;
            }
            switch (sinkKind) {
                case MezzeBytecodeRootNode.FLP_SINK_SUM -> acc = op(foldOp, acc, v);
                case MezzeBytecodeRootNode.FLP_SINK_REDUCE -> {
                    if (reduceNeedInit) { acc = v; reduceNeedInit = false; }
                    else acc = op(foldOp, acc, v);
                }
                case MezzeBytecodeRootNode.FLP_SINK_COUNT -> acc = BigInts.add(acc, 1L);
                case MezzeBytecodeRootNode.FLP_SINK_TO_SEQ, MezzeBytecodeRootNode.FLP_SINK_TO_LIST -> mat.add(v);
                default -> {
                    // As the long loop: ANY / NONE / FIND stop at the first match, ALL at the first miss;
                    // without a predicate ANY / NONE stop at the first element and ALL / FIND never stop.
                    boolean hit;
                    if (sinkPredCmpOp >= 0) {
                        Object sv = sinkPredPreOp >= 0 ? op(sinkPredPreOp, v, sinkPredPreRhs) : v;
                        boolean c = cmp(sinkPredCmpOp, sv, sinkPredCmpRhs);
                        hit = sinkKind == MezzeBytecodeRootNode.FLP_SINK_ALL ? !c : c;
                    } else {
                        hit = sinkKind == MezzeBytecodeRootNode.FLP_SINK_ANY
                                || sinkKind == MezzeBytecodeRootNode.FLP_SINK_NONE;
                    }
                    if (hit) { found = true; foundVal = v; }
                }
            }
            if (found) break;
        }

        switch (sinkKind) {
            case MezzeBytecodeRootNode.FLP_SINK_TO_SEQ:
                return mat.isEmpty() ? MezzeSeq.empty() : MezzeSeq.fromArray(mat.toArray());
            case MezzeBytecodeRootNode.FLP_SINK_TO_LIST:
                return mat.isEmpty() ? MezzeList.empty() : MezzeList.of(mat.toArray());
            case MezzeBytecodeRootNode.FLP_SINK_REDUCE:
                return reduceNeedInit ? MezzeVariant.none() : MezzeVariant.some(acc);
            case MezzeBytecodeRootNode.FLP_SINK_ANY:
                return found;
            case MezzeBytecodeRootNode.FLP_SINK_ALL:
            case MezzeBytecodeRootNode.FLP_SINK_NONE:
                return !found;
            case MezzeBytecodeRootNode.FLP_SINK_FIND:
                return found ? MezzeVariant.some(foundVal) : MezzeVariant.none();
            default:
                return acc;
        }
    }

    static boolean isBig(Object v) {
        return v instanceof BigInteger;
    }
}
