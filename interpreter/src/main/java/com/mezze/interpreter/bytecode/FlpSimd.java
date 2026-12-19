package com.mezze.interpreter.bytecode;

/**
 * THE AVAILABILITY GATE for the SIMD fused-long-pipeline kernels.
 *
 * <p><b>This class names no {@code jdk.incubator.vector} type, and that is its
 * entire reason for existing.</b> Reading {@link #AVAILABLE} LINKS this class,
 * and linking verifies its methods — so a vector type anywhere in a signature
 * here is resolved before the guard can be consulted. That is what happened:
 * {@code FlpSimd} held both the probe and the kernels, including
 * {@code VectorMask<Long> sinkMask(LongVector v, ...)}, so a jar run WITHOUT the
 * module died at the gate instead of taking the scalar loop:
 *
 * <pre>
 * $ java -jar app.jar          # no --add-modules=jdk.incubator.vector
 * Error: java.lang.NoClassDefFoundError: jdk/incubator/vector/Vector
 * </pre>
 *
 * on a program as small as {@code range.map{...}.fold{...}}. The old comment
 * claimed the lazy {@code Vectors} holder kept the API untouched; a holder defers
 * a CONSTANT, not the verification of the methods around it.
 *
 * <p>Every vector-typed member now lives in {@link FlpSimdKernels}, which is
 * named only from inside a branch this gate has already allowed — so it links
 * when the API is really present and never otherwise. KEEP IT THAT WAY: adding a
 * vector import to this file re-breaks every runtime without the module, and the
 * failure is a hard error at first use rather than a slower path.
 */
final class FlpSimd {

    /**
     * True when the Vector API is available AND we are not on SVM.
     * SVM's JIT does not intrinsify the Vector API — operations fall back to
     * per-lane scalar code with Vector object overhead, which is strictly slower
     * than the PE-optimized scalar loop. Also false when jdk.incubator.vector is
     * simply not on the module path (e.g. {@code mez dev} without
     * {@code --add-modules}, or a built jar run plainly).
     */
    static final boolean AVAILABLE = com.mezze.datastructures.util.VectorApi.AVAILABLE;

    /**
     * Below this, the scalar PE-optimized loop wins on overhead; MAX_VALUE when
     * SIMD is unavailable so every caller's threshold check fails.
     *
     * <p>The kernels class is named only in the branch taken when
     * {@link #AVAILABLE}, so an unavailable runtime never executes that
     * reference and never resolves it.
     */
    static final int SIMD_THRESHOLD = AVAILABLE ? FlpSimdKernels.vectorLength() * 4 : Integer.MAX_VALUE;

    private static final int OP_DIV = 3, OP_MOD = 4;

    /**
     * Whether EVERY arithmetic step of the chain has a vector form worth taking.
     *
     * <p>There is no vector integer division on x86, so a lane-wise divide — and the
     * general remainder, which is built from one — runs as per-lane scalar code with a
     * fresh array per vector. MEASURED 2026-12-18, `bench/cases/collfold` kernel 21,
     * `filter { x % 3 == 0 }` then `sum` over 200 000 Ints: 10 276 ps/elem on this
     * path (11 GB of `long[]` allocated inside `Long512Vector.bOp`, 371 collections)
     * against ~1 100 for the SAME chain kept out of it. The kernel's own comment calls
     * the divide "disastrous for throughput"; nothing stopped a chain reaching it.
     *
     * <p>So: no DIV anywhere, and MOD only by a positive power of two, which the
     * kernel does with a mask. A step whose operand is the element itself
     * (`selfMap`) has no constant divisor and is refused for both.
     */
    static boolean vectorisable(int mapOp, long mapOperand, boolean selfMap,
                                int extraOps, long[] extraLits,
                                int filterPreOp, long filterPreRhs,
                                int foldOp,
                                int sinkPredPreOp, long sinkPredPreRhs) {
        if (!stepOk(mapOp, mapOperand, selfMap)) return false;
        if (!stepOk(filterPreOp, filterPreRhs, false)) return false;
        if (!stepOk(sinkPredPreOp, sinkPredPreRhs, false)) return false;
        if (foldOp == OP_DIV || foldOp == OP_MOD) return false;
        for (int s = 0; s < MezzeBytecodeRootNode.FLP_MAX_EXTRA_MAPS; s++) {
            int field = (extraOps >>> (s * 5)) & 0x1F;
            if (field == 0) break;
            long lit = extraLits != null && s < extraLits.length ? extraLits[s] : 0L;
            if (!stepOk((field & 0xF) - 1, lit, (field & 0x10) != 0)) return false;
        }
        return true;
    }

    private static boolean stepOk(int op, long rhs, boolean self) {
        if (op == OP_DIV) return false;
        if (op == OP_MOD) return !self && rhs > 0 && (rhs & (rhs - 1)) == 0;
        return true;
    }

    /** Delegates to the kernels. Callers gate on {@link #AVAILABLE} first. */
    static Object flpRangeSimd(long start, int n, int sinkKind,
                               int mapOp, long mapOperand, boolean selfMap,
                               int extraOps, long[] extraLits,
                               int filterPreOp, long filterPreRhs,
                               int filterCmpOp, long filterCmpRhs,
                               int foldOp, long foldInit, boolean filterFirst,
                               int sinkPredPreOp, long sinkPredPreRhs,
                               int sinkPredCmpOp, long sinkPredCmpRhs) {
        return FlpSimdKernels.flpRange(start, n, sinkKind, mapOp, mapOperand, selfMap, extraOps, extraLits, filterPreOp, filterPreRhs, filterCmpOp, filterCmpRhs, foldOp, foldInit, filterFirst, sinkPredPreOp, sinkPredPreRhs, sinkPredCmpOp, sinkPredCmpRhs);
    }

    /** Delegates to the kernels. Callers gate on {@link #AVAILABLE} first. */
    static Object flpArraySimd(long[] data, int off, int n, int sinkKind,
                               int mapOp, long mapOperand, boolean selfMap,
                               int extraOps, long[] extraLits,
                               int filterPreOp, long filterPreRhs,
                               int filterCmpOp, long filterCmpRhs,
                               int foldOp, long foldInit, boolean filterFirst,
                               int sinkPredPreOp, long sinkPredPreRhs,
                               int sinkPredCmpOp, long sinkPredCmpRhs) {
        return FlpSimdKernels.flpArray(data, off, n, sinkKind, mapOp, mapOperand, selfMap, extraOps, extraLits, filterPreOp, filterPreRhs, filterCmpOp, filterCmpRhs, foldOp, foldInit, filterFirst, sinkPredPreOp, sinkPredPreRhs, sinkPredCmpOp, sinkPredCmpRhs);
    }

    private FlpSimd() {}
}
