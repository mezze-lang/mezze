package com.mezze.interpreter.nodes.inline;

import com.mezze.interpreter.nodes.MezzeNode;
import com.mezze.interpreter.values.MezzeGuestException;
import com.mezze.interpreter.values.MezzeRecord;
import com.mezze.interpreter.values.MezzeSuspend;
import com.oracle.truffle.api.bytecode.ForceQuickening;
import com.oracle.truffle.api.bytecode.OperationProxy;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.dsl.Fallback;
import com.oracle.truffle.api.dsl.NodeChild;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.NodeInfo;
import com.oracle.truffle.api.nodes.UnexpectedResultException;

/**
 * Direct addition node that takes left and right operands directly.
 *
 * This bypasses the {l, r} record allocation used by BuiltinAddNode,
 * enabling much faster arithmetic when the typechecker has resolved
 * concrete types.
 *
 * Use this when ResolvedAbility.typeArgs confirms the operand types.
 */
@NodeChild(value = "left", type = MezzeNode.class)
@NodeChild(value = "right", type = MezzeNode.class)
@NodeInfo(shortName = "direct-add")
@OperationProxy.Proxyable(allowUncached = true)
public abstract class DirectAddNode extends MezzeNode {

    /** Typed execute methods so callers in tail-call hot loops can read
     *  the result directly without Long/Double boxing through execute(). */
    @Override
    public abstract long executeLong(VirtualFrame frame) throws UnexpectedResultException;

    @Override
    public abstract double executeDouble(VirtualFrame frame) throws UnexpectedResultException;

    /**
     * Fast path: Int + Int (unboxed longs).
     *
     * {@code @ForceQuickening} opts this specialization into BDSL's
     * type-specialized bytecode. Without it, {@code DirectAdd} would only
     * appear in bytecode as the polymorphic op that dispatches through
     * every specialization every iteration — and the {@code LOAD_LOCAL} /
     * {@code STORE_LOCAL} pair around it would fall back to Object slots
     * and re-box every iteration. With the annotation, BDSL emits
     * {@code DirectAdd$Long} + long-typed load/store, keeping the fused
     * fold accumulator on a primitive long slot end-to-end (~2× win on
     * long-heavy loops like sum_fold).
     */
    /**
     * Overflow THROWS, it does not widen.
     *
     * This used to answer `(double) left + (double) right`. `Int` is a 64-bit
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
     * overflow specialization throw — carries `replaces = "addLongs"`, so the FIRST
     * overflow at a site would remove the long specialization and every later
     * addition there would take the throwing one. `3 + 4` after one overflow would
     * fail. Catching here means there is never a state in which the long path has
     * been replaced.
     */
    @Specialization(rewriteOn = ArithmeticException.class)
    @ForceQuickening
    public static long addLongs(long left, long right) {
        return Math.addExact(left, right);
    }

    /**
     * THE GROWING Int (USER 2026-12-21). A site whose long addition overflowed lands here: the exact
     * long result, or a BigInteger past 64 bits. Declared BEFORE `addDoubles`, so the long-to-double
     * implicit cast can never again take an Int addition (the S-6 widening was exactly that).
     */
    @Specialization(replaces = "addLongs")
    public static Object addLongsGrow(long left, long right) {
        return com.mezze.interpreter.values.BigInts.add(left, right);
    }

    /** An Int operand already past 64 bits (either side). */
    @Specialization(guards = {"isBigInt(left) || isBigInt(right)", "isIntValue(left)", "isIntValue(right)"})
    public static Object addLongsBig(Object left, Object right) {
        return com.mezze.interpreter.values.BigInts.add(left, right);
    }

    public static boolean isBigInt(Object v) { return v instanceof java.math.BigInteger; }

    public static boolean isIntValue(Object v) { return com.mezze.interpreter.values.BigInts.isInt(v); }

    /**
     * Fast path: Float + Float (unboxed doubles).
     * Also handles mixed long+double due to implicit widening.
     */
    @Specialization(replaces = "addLongs")
    public static double addDoubles(double left, double right) {
        return left + right;
    }

    /**
     * String concatenation. `@TruffleBoundary` because `String + String` in
     * JDK 24+ lowers to `StringConcatHelper.simpleConcat`, a blocklisted method
     * under native-image SVM runtime compilation (#402).
     *
     * <p>THE BOUNDARY IS NOT FREE, and this comment used to say it was —
     * "string concat is inherently allocating so the boundary is free". It
     * costs 2x. Measured on `bench/cases/surface` with this annotation as the
     * only difference between two builds:
     *
     * <pre>
     *   row                     boundary   no boundary    ratio
     *   concat    15 chars          8 662         4 323    2.00x
     *   concat   131 chars         12 159         6 536    1.86x
     *   str::size (control)           895           890    1.01x
     *
     *   fixed per concat            8 210         4 037
     *   per character                30.1          19.1
     * </pre>
     *
     * ~4.2 ns of FIXED cost per concatenation against 30 ps a character of
     * copying — for a short string that is most of the operation, and it is the
     * same per-op floor a boundary imposes everywhere else.
     *
     * <p>IT STAYS ANYWAY, and not for the reason above. Avoiding `+` does not
     * help: `String.concat` has delegated to the same helper since JDK 21, and
     * copying through a `char[]` with `getChars` fails the image build too —
     * for a different reason worth knowing, since it is the one that closes the
     * whole route. `getChars` bounds-checks, and the FAILURE path builds its
     * message through `Preconditions.outOfBoundsMessage`, which reaches
     * `List.of`, `Collection.toArray` and `ConcurrentHashMap.get` — all
     * blocklisted. Without a boundary that error path becomes
     * runtime-compilable. Every bounds-checked String accessor has the same
     * shape, so the PE-safe formulations all end up allocating more than the
     * 4.2 ns they save.
     *
     * <p>Verified in BOTH directions rather than assumed: with the boundary
     * `mez build --native` succeeds in ~1m28s, without it the analysis phase
     * fails in ~57s. Do not remove this without re-running that check.
     */
    // 2026-12-18: THE BOUNDARY NOW STAYS ONLY WHERE IT IS NEEDED. Everything above is
    // about the native IMAGE build; the JVM launcher — the primary target — has no
    // blocklist, and was paying the 2x for a restriction that does not apply to it.
    // `TruffleOptions.AOT` is a build-time constant, so in an image the `concat`
    // branch is dead and the boundary is the only thing reachable; on the JVM the
    // branch folds the other way and the concat inlines.
    // NOT YET VERIFIED BY A NATIVE BUILD — the box had no idle window that day. If
    // `:cli:installNative` fails naming String.concat / StringConcatHelper, this is
    // why, and restoring the unconditional @TruffleBoundary on this method is the fix.
    @Specialization
    public static String addStrings(String left, String right) {
        if (com.oracle.truffle.api.TruffleOptions.AOT) return addStringsBoundary(left, right);
        return left.concat(right);
    }

    @TruffleBoundary
    private static String addStringsBoundary(String left, String right) {
        return left + right;
    }

    /**
     * Fraction addition: (a/b) + (c/d) = (a*d + c*b) / (b*d)
     */
    @Specialization(guards = {"isFrac(left)", "isFrac(right)"})
    public static MezzeRecord addFractions(MezzeRecord left, MezzeRecord right) {
        return FractionHelper.addFractions(left, right);
    }

    public static boolean isFrac(Object value) {
        return FractionHelper.isFraction(value);
    }

    /**
     * MezzeSuspend propagation: if either operand is suspended, propagate it.
     * This handles the case where an unhandled effect returns MezzeSuspend
     * and the result flows into arithmetic.
     */
    @Specialization(guards = "isSuspended(left)")
    public static MezzeSuspend addLeftSuspended(MezzeSuspend left, Object right) {
        return left;
    }

    @Specialization(guards = "isSuspended(right)")
    public static MezzeSuspend addRightSuspended(Object left, MezzeSuspend right) {
        return right;
    }

    public static boolean isSuspended(Object value) {
        return value instanceof MezzeSuspend;
    }

    /**
     * Fallback: Type error.
     */
    @Fallback
    @TruffleBoundary
    public static Object typeError(Object left, Object right) {
        throw OperandTypeError.binary("add", left, "and", right);
    }

    public static DirectAddNode create(MezzeNode left, MezzeNode right) {
        return DirectAddNodeGen.create(left, right);
    }
}
