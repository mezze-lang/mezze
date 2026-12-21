package com.mezze.interpreter.values;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;

import java.math.BigInteger;

/**
 * THE GROWING Int (USER 2026-12-21: "growing Int is great"). An `Int` is a JVM {@code long} while it fits
 * and a {@link BigInteger} past that — like Haskell's {@code Integer} or Python's {@code int}. Overflow is
 * no longer an error; the only arithmetic error left is division or remainder by zero.
 *
 * <p>ONE REPRESENTATION PER VALUE. A result that fits in a long is ALWAYS a {@code Long}: {@link #norm}
 * runs on every BigInteger result. Equality ({@code .equals}) and hashing then need no special case —
 * {@code 5} is never both a Long and a BigInteger.
 *
 * <p>The hot path stays the {@code long} specialisations in the Direct* nodes (an {@code addExact} and
 * its overflow branch, exactly what the trap cost before); these helpers run only once a site has seen
 * a value outside 64 bits, behind a boundary.
 */
public final class BigInts {

    private BigInts() {
    }

    private static final BigInteger LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE);
    private static final BigInteger LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);

    /** A BigInteger result in its canonical form: a {@code Long} when it fits. */
    @TruffleBoundary
    public static Object norm(BigInteger b) {
        return (b.compareTo(LONG_MIN) >= 0 && b.compareTo(LONG_MAX) <= 0) ? (Object) b.longValue() : b;
    }

    /** An Int value (Long or BigInteger) as a BigInteger. */
    public static BigInteger big(Object v) {
        if (v instanceof BigInteger b) return b;
        return BigInteger.valueOf((Long) v);
    }

    /** True for a value of the growing Int's large form. */
    public static boolean isBig(Object v) {
        return v instanceof BigInteger;
    }

    /** True for an Int value in either form. */
    public static boolean isInt(Object v) {
        return v instanceof Long || v instanceof BigInteger;
    }

    // ── arithmetic: exact on longs, BigInteger past them ─────────────────────────────

    @TruffleBoundary
    public static Object add(long a, long b) {
        long r = a + b;
        if (((a ^ r) & (b ^ r)) < 0) return BigInteger.valueOf(a).add(BigInteger.valueOf(b));
        return r;
    }

    @TruffleBoundary
    public static Object subtract(long a, long b) {
        long r = a - b;
        if (((a ^ b) & (a ^ r)) < 0) return BigInteger.valueOf(a).subtract(BigInteger.valueOf(b));
        return r;
    }

    @TruffleBoundary
    public static Object multiply(long a, long b) {
        long hi = Math.multiplyHigh(a, b);
        long lo = a * b;
        if ((hi == 0 && lo >= 0) || (hi == -1 && lo < 0)) return lo;
        return BigInteger.valueOf(a).multiply(BigInteger.valueOf(b));
    }

    @TruffleBoundary
    public static Object negate(long a) {
        return a == Long.MIN_VALUE ? BigInteger.valueOf(a).negate() : (Object) (-a);
    }

    @TruffleBoundary
    public static Object add(Object a, Object b) {
        if (a instanceof Long x && b instanceof Long y) return add((long) x, (long) y);
        return norm(big(a).add(big(b)));
    }

    @TruffleBoundary
    public static Object subtract(Object a, Object b) {
        if (a instanceof Long x && b instanceof Long y) return subtract((long) x, (long) y);
        return norm(big(a).subtract(big(b)));
    }

    @TruffleBoundary
    public static Object multiply(Object a, Object b) {
        if (a instanceof Long x && b instanceof Long y) return multiply((long) x, (long) y);
        return norm(big(a).multiply(big(b)));
    }

    @TruffleBoundary
    public static Object negate(Object a) {
        if (a instanceof Long x) return negate((long) x);
        return norm(big(a).negate());
    }

    /** Truncating division, as Java's `/` and `BigInteger.divide`; `int_min / -1` is 2^63. By zero: the error. */
    @TruffleBoundary
    public static Object divide(Object a, Object b) {
        if (a instanceof Long x && b instanceof Long y) {
            if (y == 0) throw MezzeGuestException.dividingByZero("Division");
            if (x == Long.MIN_VALUE && y == -1) return BigInteger.valueOf(x).negate();
            return x / y;
        }
        BigInteger d = big(b);
        if (d.signum() == 0) throw MezzeGuestException.dividingByZero("Division");
        return norm(big(a).divide(d));
    }

    /** Remainder with the dividend's sign, as Java's `%` and `BigInteger.remainder`. By zero: the error. */
    @TruffleBoundary
    public static Object remainder(Object a, Object b) {
        if (a instanceof Long x && b instanceof Long y) {
            if (y == 0) throw MezzeGuestException.dividingByZero("Modulo");
            return x % y;
        }
        BigInteger d = big(b);
        if (d.signum() == 0) throw MezzeGuestException.dividingByZero("Modulo");
        return norm(big(a).remainder(d));
    }

    @TruffleBoundary
    public static int compare(Object a, Object b) {
        if (a instanceof Long x && b instanceof Long y) return Long.compare(x, y);
        return big(a).compareTo(big(b));
    }

    @TruffleBoundary
    public static String toString(Object v) {
        return v.toString();
    }
}
