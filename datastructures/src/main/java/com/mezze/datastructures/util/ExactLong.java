package com.mezze.datastructures.util;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;

import java.math.BigInteger;

/**
 * Sums and products of Ints for the GROWING Int (2026-12-21): an Int is a {@code long} while it fits and a
 * {@link BigInteger} past that, normalised back to a {@code Long} whenever it fits (one representation per
 * value). The interpreter's {@code BigInts} holds the scalar arithmetic; this is the part the collection
 * code here needs, which cannot see the interpreter module.
 *
 * <p>B-22, superseded: {@code seq::sum} WRAPPED while {@code +} trapped. Every collection sum now grows like
 * {@code +}.
 */
public final class ExactLong {

    private ExactLong() {
    }

    private static final BigInteger LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE);
    private static final BigInteger LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);

    /** Canonical form: a {@code Long} when the value fits. */
    @TruffleBoundary
    public static Object norm(BigInteger b) {
        return (b.compareTo(LONG_MIN) >= 0 && b.compareTo(LONG_MAX) <= 0) ? (Object) b.longValue() : b;
    }

    public static BigInteger big(Object v) {
        if (v instanceof BigInteger b) return b;
        if (v instanceof Integer i) return BigInteger.valueOf(i);
        return BigInteger.valueOf((Long) v);
    }

    /**
     * The exact sum of {@code n} longs. Each element is split into its signed high and unsigned low 32 bits
     * and the halves summed apart: for {@code n < 2^31} neither partial sum can overflow, and the loop has no
     * branch, so it still vectorises. The halves recombine exactly — a {@code Long} or a BigInteger.
     */
    public static Object sum(long[] d, int off, int n) {
        long hi = 0, lo = 0;
        for (int i = 0; i < n; i++) {
            long x = d[off + i];
            hi += x >> 32;
            lo += x & 0xFFFFFFFFL;
        }
        return combine(hi, lo);
    }

    /** As {@link #sum} but a {@code long}, throwing ArithmeticException when the total leaves 64 bits. */
    public static long sumOrThrow(long[] d, int off, int n) {
        long hi = 0, lo = 0;
        for (int i = 0; i < n; i++) {
            long x = d[off + i];
            hi += x >> 32;
            lo += x & 0xFFFFFFFFL;
        }
        hi += lo >>> 32;                       // lo >= 0, so this carry is exact
        lo &= 0xFFFFFFFFL;
        if (hi < Integer.MIN_VALUE || hi > Integer.MAX_VALUE) throw new ArithmeticException("Int sum grows");
        return (hi << 32) | lo;
    }

    /** {@code hi * 2^32 + lo} with {@code lo >= 0}. */
    public static Object combine(long hi, long lo) {
        hi += lo >>> 32;
        lo &= 0xFFFFFFFFL;
        if (hi >= Integer.MIN_VALUE && hi <= Integer.MAX_VALUE) return (hi << 32) | lo;
        return bigCombine(hi, lo);
    }

    @TruffleBoundary
    private static Object bigCombine(long hi, long lo) {
        return norm(BigInteger.valueOf(hi).shiftLeft(32).add(BigInteger.valueOf(lo)));
    }

    /** {@code init + start + (start+1) + ... + (end-1)}, exactly, in closed form. */
    @TruffleBoundary
    public static Object sumRange(long start, long end, Object init) {
        if (end <= start) return init;
        BigInteger n = BigInteger.valueOf(end).subtract(BigInteger.valueOf(start));
        BigInteger s = n.multiply(BigInteger.valueOf(start).add(BigInteger.valueOf(end)).subtract(BigInteger.ONE))
                .shiftRight(1);
        return norm(s.add(big(init)));
    }

    /** {@code a + b} on Int values in either form. */
    @TruffleBoundary
    public static Object add(Object a, Object b) {
        if (a instanceof Long x && b instanceof Long y) {
            long r = x + y;
            if (((x ^ r) & (y ^ r)) >= 0) return r;
        }
        return norm(big(a).add(big(b)));
    }

    /** {@code a * b} on Int values in either form. */
    @TruffleBoundary
    public static Object multiply(Object a, Object b) {
        if (a instanceof Long x && b instanceof Long y) {
            long hi = Math.multiplyHigh(x, y);
            long lo = x * y;
            if ((hi == 0 && lo >= 0) || (hi == -1 && lo < 0)) return lo;
        }
        return norm(big(a).multiply(big(b)));
    }

    /** The exact sum of Int elements in either form (a boxed collection). */
    @TruffleBoundary
    public static Object sumObjects(Iterable<?> xs) {
        long acc = 0;
        BigInteger big = null;
        for (Object e : xs) {
            if (big == null && e instanceof Long l) {
                long r = acc + l;
                if (((acc ^ r) & (l ^ r)) >= 0) { acc = r; continue; }
                big = BigInteger.valueOf(acc).add(BigInteger.valueOf(l));
            } else if (e instanceof Long || e instanceof Integer || e instanceof BigInteger) {
                if (big == null) big = BigInteger.valueOf(acc);
                big = big.add(big(e));
            }
        }
        return big == null ? (Object) acc : norm(big);
    }

    /** The exact product of Int elements in either form. */
    @TruffleBoundary
    public static Object productObjects(Iterable<?> xs) {
        Object acc = 1L;
        for (Object e : xs) {
            if (e instanceof Long || e instanceof Integer || e instanceof BigInteger) {
                acc = multiply(acc, e instanceof Integer i ? (Object) (long) i : e);
            }
        }
        return acc;
    }

    /** The exact product of {@code n} longs. */
    @TruffleBoundary
    public static Object product(long[] d, int off, int n) {
        long acc = 1;
        for (int i = 0; i < n; i++) {
            long x = d[off + i];
            long hi = Math.multiplyHigh(acc, x);
            long lo = acc * x;
            if ((hi == 0 && lo >= 0) || (hi == -1 && lo < 0)) { acc = lo; continue; }
            BigInteger b = BigInteger.valueOf(acc).multiply(BigInteger.valueOf(x));
            for (int j = i + 1; j < n; j++) {
                if (b.signum() == 0) break;
                b = b.multiply(BigInteger.valueOf(d[off + j]));
            }
            return norm(b);
        }
        return acc;
    }
}
