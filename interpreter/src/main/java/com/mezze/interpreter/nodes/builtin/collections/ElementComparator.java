package com.mezze.interpreter.nodes.builtin.collections;

import com.mezze.interpreter.values.MezzeFunction;
import com.mezze.interpreter.values.MezzeRecord;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;

import java.util.Comparator;

/**
 * A {@link Comparator} backed by a Mezze {@code cmp} closure — the element type's
 * own {@code Ord} impl, resolved at the call site by a {@code with Ord 'a}
 * constraint.
 *
 * <p>Sorted containers keep their ordering INSIDE the data structure, so unlike the
 * flat containers (which call the closure per operation through
 * {@link ScalarCall}) they need a comparator they can store and re-use for every
 * later insert, lookup and range query. Without one they fall back to
 * {@code ((Comparable) a).compareTo(b)}, which throws {@code ClassCastException}
 * for any Mezze record or variant — sorted containers were usable with primitives
 * only.
 *
 * <p>This calls the closure's {@code CallTarget} directly rather than through an
 * {@code IndirectCallNode}: a stored comparator outlives the native call that
 * built it, so it cannot hold a Truffle node belonging to another root. Every
 * comparison is therefore a boundary call — the price of ordering by a user
 * instance, paid only by containers whose elements actually have one.
 */
public final class ElementComparator implements Comparator<Object> {
    private final MezzeFunction cmpFn;

    private ElementComparator(MezzeFunction cmpFn) {
        this.cmpFn = cmpFn;
    }

    /** The comparator for [cmpFn], or null when no closure was supplied (the
     *  container then keeps its natural ordering, which is right for primitives). */
    public static Comparator<Object> of(MezzeFunction cmpFn) {
        if (cmpFn == null) return null;
        if (cmpFn.getClosureValues().length == 0 && isNaturalIntOrder(cmpFn.getCallTarget())) {
            return new NaturalInt(new ElementComparator(cmpFn));
        }
        return new ElementComparator(cmpFn);
    }

    // ── Int's own comparison, compared natively (2026-12-22) ──────────────────────────────────────
    // A call target is registered here by the bytecode compiler when the lambda it was built for IS
    // Int's natural three-way comparison (NaturalIntOrder — a structural match on the IR, never a name).
    // Identity-keyed and weak: a target belongs to one compiled program.

    private static final java.util.Set<com.oracle.truffle.api.CallTarget> NATURAL_INT =
        java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>()));

    /** Called by the bytecode compiler for a lambda whose IR is Int's natural comparison. */
    public static void noteNaturalIntOrder(com.oracle.truffle.api.CallTarget target) {
        NATURAL_INT.add(target);
    }

    private static boolean isNaturalIntOrder(com.oracle.truffle.api.CallTarget target) {
        return NATURAL_INT.contains(target);
    }

    /**
     * Int's comparison without the guest call: {@code Long.compare}, or the BigInteger compare for a grown
     * Int — the same answer the lambda gives. Anything that is not an Int (it cannot be, by type) goes to the
     * guest comparator, so the result is never a guess.
     */
    private static final class NaturalInt implements Comparator<Object> {
        private final Comparator<Object> guest;
        NaturalInt(Comparator<Object> guest) { this.guest = guest; }

        @Override
        public int compare(Object a, Object b) {
            if (a instanceof Long x && b instanceof Long y) return Long.compare(x, y);
            if ((a instanceof Long || a instanceof java.math.BigInteger)
                    && (b instanceof Long || b instanceof java.math.BigInteger)) {
                return com.mezze.interpreter.values.BigInts.compare(a, b);
            }
            return guest.compare(a, b);
        }
    }

    @Override
    @TruffleBoundary
    public int compare(Object a, Object b) {
        Object[] closureValues = cmpFn.getClosureValues();
        Object[] args = new Object[closureValues.length + 1];
        System.arraycopy(closureValues, 0, args, 0, closureValues.length);
        args[closureValues.length] = MezzeRecord.wrapAB(a, b);
        Object result = cmpFn.getCallTarget().call(args);
        return result instanceof Long value ? Long.signum(value) : 0;
    }
}
