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

    /** A BigInteger result in its canonical form: a {@code Long} when it fits. */
    @TruffleBoundary
    public static Object norm(BigInteger b) {
        return com.mezze.datastructures.util.ExactLong.norm(b);   // one definition of the canonical form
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

    /**
     * An Int used as an INDEX / COUNT / SIZE, as a long: a value past 64 bits saturates to Long.MAX_VALUE /
     * MIN_VALUE. Every such use is already range-checked (an out-of-range index answers None, a huge count
     * takes everything, a huge repeat runs out of memory and crashes — the user's rules, 2026-12-21).
     */
    public static long sat(Object v) {
        if (v instanceof Long l) return l;
        return satBig(v);
    }

    @TruffleBoundary
    private static long satBig(Object v) {
        if (v instanceof BigInteger b) return b.signum() > 0 ? Long.MAX_VALUE : Long.MIN_VALUE;
        return (Long) v;   // not an Int: the cast reports it as before
    }

    /** Int order across both forms (a Long and a BigInteger do not compare as Comparables). */
    public static final java.util.Comparator<Object> ORDER = BigInts::compare;

    /**
     * Sort elements that are directly comparable. When any is a grown Int, every element is an Int (the seq is
     * one type) and they sort by {@link #ORDER}; otherwise by their natural order, as before.
     */
    @TruffleBoundary
    public static void sortDirect(Object[] arr) {
        for (Object e : arr) {
            if (e instanceof BigInteger) {
                java.util.Arrays.sort(arr, ORDER);
                return;
            }
        }
        java.util.Arrays.sort(arr);
    }

    @TruffleBoundary
    public static Object abs(Object a) {
        if (a instanceof Long x) return x == Long.MIN_VALUE ? BigInteger.valueOf(x).negate() : (Object) Math.abs(x);
        return norm(big(a).abs());
    }

    @TruffleBoundary
    public static Object sign(Object a) {
        if (a instanceof Long x) return Long.signum(x) + 0L;
        return (long) big(a).signum();
    }

    public static Object min(Object a, Object b) { return compare(a, b) <= 0 ? a : b; }

    public static Object max(Object a, Object b) { return compare(a, b) >= 0 ? a : b; }

    public static Object clamp(Object n, Object lo, Object hi) {
        if (compare(n, lo) < 0) return lo;
        if (compare(n, hi) > 0) return hi;
        return n;
    }

    /** Canonical form (a Long iff it fits) makes equality plain; the virtual `equals` stays behind a boundary. */
    public static boolean eq(Object a, Object b) {
        if (a instanceof Long x && b instanceof Long y) return x.longValue() == y.longValue();
        return eqBig(a, b);
    }

    @TruffleBoundary
    private static boolean eqBig(Object a, Object b) {
        return a.equals(b);
    }

    @TruffleBoundary
    public static boolean isEven(Object a) {
        if (a instanceof Long x) return x % 2L == 0L;
        return !big(a).testBit(0);
    }

    /** Int -> Float: a value past ~1.8e308 is Infinity, past 2^53 it loses low digits (the user's rule). */
    @TruffleBoundary
    public static double toFloat(Object a) {
        if (a instanceof Long x) return (double) x;
        return big(a).doubleValue();
    }

    /**
     * `base ^ exp`. A negative exponent answers 0, as the long version always has. Past 64 bits the result
     * is a BigInteger; an exponent past Integer.MAX_VALUE on a base other than 0 / 1 / -1 cannot be held in
     * memory and fails as running out of memory does (BigInteger refuses it).
     */
    @TruffleBoundary
    public static Object pow(Object base, Object exp) {
        BigInteger e = big(exp);
        if (e.signum() < 0) return 0L;
        if (base instanceof Long b && exp instanceof Long x) {
            long r = 1, bb = b, ee = x;
            try {
                while (ee > 0) {
                    if ((ee & 1) == 1) r = Math.multiplyExact(r, bb);
                    ee >>= 1;
                    if (ee > 0) bb = Math.multiplyExact(bb, bb);
                }
                return r;
            } catch (ArithmeticException overflow) {
                // fall through to the BigInteger form
            }
        }
        BigInteger bb = big(base);
        if (bb.equals(BigInteger.ZERO) || bb.equals(BigInteger.ONE)) return norm(bb);
        if (bb.equals(BigInteger.ONE.negate())) return e.testBit(0) ? (Object) (-1L) : (Object) 1L;
        if (e.bitLength() > 31) throw new OutOfMemoryError("Int power too large to represent: exponent " + e);
        return norm(bb.pow(e.intValue()));
    }

    @TruffleBoundary
    public static Object gcd(Object a, Object b) {
        return norm(big(a).gcd(big(b)));
    }

    @TruffleBoundary
    public static Object lcm(Object a, Object b) {
        BigInteger x = big(a), y = big(b);
        if (x.signum() == 0 || y.signum() == 0) return 0L;
        return norm(x.multiply(y).abs().divide(x.gcd(y)));
    }

    @TruffleBoundary
    public static String toString(Object v) {
        return v.toString();
    }
}
