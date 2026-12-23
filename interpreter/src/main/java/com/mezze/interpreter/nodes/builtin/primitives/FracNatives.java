package com.mezze.interpreter.nodes.builtin.primitives;

import com.mezze.interpreter.values.*;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;

/**
 * Native Frac (Fraction) operations - ULTRA PERFORMANT.
 *
 * Frac is represented as a MezzeRecord with {numerator: Int, denominator: Int}.
 * All operations maintain reduced form.
 */
public final class FracNatives {

    private FracNatives() {}

    // ==================== Factory Operations ====================

    /**
     * S-9: a zero denominator is a GUEST error, not a host one.
     *
     * This threw a bare {@code ArithmeticException}, which Truffle classifies as a
     * host failure — so `frac::make { numerator = 1, denominator = 0 }` surfaced to
     * the user as `java.lang.ArithmeticException: Division by zero in fraction`,
     * where `1 / 0` on an `Int` says `Division by zero`. Two routes to the same
     * mistake, two different kinds of failure, one of them a JVM leak.
     *
     * {@link FracNatives#divide} below had always raised correctly via
     * {@code dividingByZero}, which is what makes this an oversight rather than a
     * choice.
     */
    // THE GROWING Int (2026-12-21): a Frac's numerator and denominator are Ints, so they grow past 64 bits
    // too. Every operation below runs on Int values in either form (BigInts); the old long code multiplied
    // with no overflow check at all — a silent wrong answer in the type meant for exact arithmetic.

    @TruffleBoundary
    public static MezzeRecord make(long numerator, long denominator) {
        return make((Object) numerator, (Object) denominator);
    }

    /** The one constructor: denominator positive, the pair reduced, each part in canonical Int form. */
    @TruffleBoundary
    public static MezzeRecord make(Object numerator, Object denominator) {
        if (numerator instanceof Long n && denominator instanceof Long d) {
            MezzeRecord r = makeLong(n, d);
            if (r != null) return r;
        }
        return makeExact(numerator, denominator);
    }

    /**
     * The LONG fast path of {@link #make} — a long gcd, no BigInteger. Null only for the one pair it cannot
     * normalise in a long (a Long.MIN_VALUE part whose sign must flip). Step 5b computed EVERY gcd through
     * BigInteger: every Frac op 2-4x slower (fracops k2 add 40 910 -> 120 583 ps), the gcd allocations.
     */
    private static MezzeRecord makeLong(long n, long d) {
        if (d == 0) throw MezzeGuestException.zeroDenominator(n);
        if (d < 0) {
            if (n == Long.MIN_VALUE || d == Long.MIN_VALUE) return null;
            n = -n;
            d = -d;
        }
        long g = gcd(n == Long.MIN_VALUE ? n : Math.abs(n), d);
        if (g < 0) return null;   // gcd of MIN_VALUE and 0 / MIN_VALUE: let BigInteger answer
        return g == 1 ? MezzeRecord.wrapFrac(n, d) : MezzeRecord.wrapFrac(n / g, d / g);
    }

    private static long gcd(long a, long b) {
        while (b != 0) {
            long t = b;
            b = a % b;
            a = t;
        }
        return Math.abs(a);
    }

    private static MezzeRecord makeExact(Object numerator, Object denominator) {
        if (com.mezze.interpreter.values.BigInts.sign(denominator).equals(0L)) {
            throw MezzeGuestException.zeroDenominator(com.mezze.interpreter.values.BigInts.sat(numerator));
        }
        if (com.mezze.interpreter.values.BigInts.sign(denominator).equals(-1L)) {
            numerator = com.mezze.interpreter.values.BigInts.negate(numerator);
            denominator = com.mezze.interpreter.values.BigInts.negate(denominator);
        }
        Object g = com.mezze.interpreter.values.BigInts.gcd(numerator, denominator);
        if (g.equals(1L)) return MezzeRecord.wrapFrac(numerator, denominator);
        return MezzeRecord.wrapFrac(com.mezze.interpreter.values.BigInts.divide(numerator, g), com.mezze.interpreter.values.BigInts.divide(denominator, g));
    }

    @TruffleBoundary
    public static MezzeRecord fromInt(long n) {
        return MezzeRecord.wrapFrac(n, 1L);
    }

    @TruffleBoundary
    public static MezzeRecord fromInt(Object n) {
        return MezzeRecord.wrapFrac(n, 1L);
    }

    @TruffleBoundary
    public static MezzeRecord fromNat(long n) {
        return MezzeRecord.wrapFrac(n, 1L);
    }

    // ==================== Accessors ====================

    /** The numerator, a Long or a BigInteger. */
    public static Object num(MezzeRecord frac) {
        return frac.getField(frac.getFieldIndex("numerator"));
    }

    /** The denominator, a Long or a BigInteger. */
    public static Object den(MezzeRecord frac) {
        return frac.getField(frac.getFieldIndex("denominator"));
    }

    /** As a long — ArithmeticException past 64 bits, so a typed site moves to the growing form. */
    public static long numerator(MezzeRecord frac) {
        return longOrThrow(num(frac));
    }

    public static long denominator(MezzeRecord frac) {
        return longOrThrow(den(frac));
    }

    private static long longOrThrow(Object v) {
        if (v instanceof Long l) return l;
        throw new ArithmeticException("a Frac part past 64 bits");
    }

    // ==================== Arithmetic ====================

    @TruffleBoundary
    public static MezzeRecord add(MezzeRecord l, MezzeRecord r) {
        if (num(l) instanceof Long ln && den(l) instanceof Long ld && num(r) instanceof Long rn && den(r) instanceof Long rd) {
            try {
                return make((Object) Math.addExact(Math.multiplyExact((long) ln, (long) rd), Math.multiplyExact((long) rn, (long) ld)),
                        (Object) Math.multiplyExact((long) ld, (long) rd));
            } catch (ArithmeticException grows) {
                // past 64 bits: the exact form below
            }
        }
        return make(com.mezze.interpreter.values.BigInts.add(com.mezze.interpreter.values.BigInts.multiply(num(l), den(r)), com.mezze.interpreter.values.BigInts.multiply(num(r), den(l))),
                com.mezze.interpreter.values.BigInts.multiply(den(l), den(r)));
    }

    @TruffleBoundary
    public static MezzeRecord subtract(MezzeRecord l, MezzeRecord r) {
        if (num(l) instanceof Long ln && den(l) instanceof Long ld && num(r) instanceof Long rn && den(r) instanceof Long rd) {
            try {
                return make((Object) Math.subtractExact(Math.multiplyExact((long) ln, (long) rd), Math.multiplyExact((long) rn, (long) ld)),
                        (Object) Math.multiplyExact((long) ld, (long) rd));
            } catch (ArithmeticException grows) {
                // past 64 bits: the exact form below
            }
        }
        return make(com.mezze.interpreter.values.BigInts.subtract(com.mezze.interpreter.values.BigInts.multiply(num(l), den(r)), com.mezze.interpreter.values.BigInts.multiply(num(r), den(l))),
                com.mezze.interpreter.values.BigInts.multiply(den(l), den(r)));
    }

    @TruffleBoundary
    public static MezzeRecord multiply(MezzeRecord l, MezzeRecord r) {
        if (num(l) instanceof Long ln && den(l) instanceof Long ld && num(r) instanceof Long rn && den(r) instanceof Long rd) {
            try {
                return make((Object) Math.multiplyExact((long) ln, (long) rn), (Object) Math.multiplyExact((long) ld, (long) rd));
            } catch (ArithmeticException grows) {
                // past 64 bits: the exact form below
            }
        }
        return make(com.mezze.interpreter.values.BigInts.multiply(num(l), num(r)), com.mezze.interpreter.values.BigInts.multiply(den(l), den(r)));
    }

    @TruffleBoundary
    public static MezzeRecord divide(MezzeRecord l, MezzeRecord r) {
        if (com.mezze.interpreter.values.BigInts.sign(num(r)).equals(0L)) {
            throw com.mezze.interpreter.values.MezzeGuestException.dividingByZero("Fraction division");
        }
        if (num(l) instanceof Long ln && den(l) instanceof Long ld && num(r) instanceof Long rn && den(r) instanceof Long rd) {
            try {
                return make((Object) Math.multiplyExact((long) ln, (long) rd), (Object) Math.multiplyExact((long) ld, (long) rn));
            } catch (ArithmeticException grows) {
                // past 64 bits: the exact form below
            }
        }
        return make(com.mezze.interpreter.values.BigInts.multiply(num(l), den(r)), com.mezze.interpreter.values.BigInts.multiply(den(l), num(r)));
    }

    @TruffleBoundary
    public static MezzeRecord negate(MezzeRecord frac) {
        if (num(frac) instanceof Long n && n != Long.MIN_VALUE) return MezzeRecord.wrapFrac(-n, den(frac));
        return MezzeRecord.wrapFrac(com.mezze.interpreter.values.BigInts.negate(num(frac)), den(frac));
    }

    @TruffleBoundary
    public static MezzeRecord abs(MezzeRecord frac) {
        if (num(frac) instanceof Long n && n != Long.MIN_VALUE) return MezzeRecord.wrapFrac(Math.abs(n), den(frac));
        return MezzeRecord.wrapFrac(com.mezze.interpreter.values.BigInts.abs(num(frac)), den(frac));
    }

    @TruffleBoundary
    public static MezzeRecord reduce(MezzeRecord frac) {
        return make(num(frac), den(frac));
    }

    // ==================== Comparison ====================

    /** l against r, by cross-multiplying (both denominators are positive). */
    private static int compare(MezzeRecord l, MezzeRecord r) {
        if (num(l) instanceof Long ln && den(l) instanceof Long ld && num(r) instanceof Long rn && den(r) instanceof Long rd) {
            try {
                return Long.compare(Math.multiplyExact((long) ln, (long) rd), Math.multiplyExact((long) rn, (long) ld));
            } catch (ArithmeticException grows) {
                // past 64 bits: the exact form below
            }
        }
        return com.mezze.interpreter.values.BigInts.compare(com.mezze.interpreter.values.BigInts.multiply(num(l), den(r)), com.mezze.interpreter.values.BigInts.multiply(num(r), den(l)));
    }

    @TruffleBoundary
    public static boolean equals(MezzeRecord l, MezzeRecord r) {
        return compare(l, r) == 0;
    }

    @TruffleBoundary
    public static boolean lessThan(MezzeRecord l, MezzeRecord r) {
        return compare(l, r) < 0;
    }

    @TruffleBoundary
    public static boolean greaterThan(MezzeRecord l, MezzeRecord r) {
        return compare(l, r) > 0;
    }

    // ==================== Conversion ====================

    @TruffleBoundary
    public static double toFloat(MezzeRecord frac) {
        Object n = num(frac), d = den(frac);
        if (n instanceof Long a && d instanceof Long b) return (double) a / (double) b;
        // Past 64 bits: the quotient to double precision (Infinity when it is past Float's range).
        return new java.math.BigDecimal(com.mezze.interpreter.values.BigInts.big(n))
                .divide(new java.math.BigDecimal(com.mezze.interpreter.values.BigInts.big(d)), java.math.MathContext.DECIMAL64).doubleValue();
    }

    /**
     * A Float as a reduced Frac — the inverse of {@link #toFloat}.
     *
     * Uses the continued-fraction convergents (the Stern–Brocot walk) to find the
     * best rational approximation whose denominator stays within a bound, so a
     * `Frac -> Float -> Frac` round trip recovers the "nice" fractions a codec
     * cares about (3/4, 1/3, 22/7) instead of the raw binary ratio of the double.
     * NaN / infinity have no rational value, and this throw is UNREACHABLE from
     * guest code: `frac::from_float` returns `Option Frac` and tests
     * `float::is_finite` before calling, so the native only ever sees a finite
     * value. The guard stays as a belt-and-braces check on that stdlib
     * invariant — if it ever fires, the stdlib guard has gone, which is a defect
     * rather than a user's domain error, so it is deliberately NOT routed through
     * {@link com.mezze.interpreter.values.MezzeGuestException} the way
     * {@link #make}'s zero denominator now is.
     *
     * (It previously claimed to "match how the other frac natives surface a domain
     * error", which was never true — {@link #divide} raised a guest error while this
     * raises a host one.)
     */
    @TruffleBoundary
    public static MezzeRecord fromFloat(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            throw new ArithmeticException("Cannot convert " + value + " to a fraction");
        }
        boolean negative = value < 0;
        double x = Math.abs(value);
        final long MAX_DEN = 1_000_000_000L;
        long h0 = 0, h1 = 1;  // numerator convergents (h1 = current)
        long k0 = 1, k1 = 0;  // denominator convergents (k1 = current)
        double frac = x;
        for (int i = 0; i < 64; i++) {
            long a = (long) Math.floor(frac);
            long h2 = a * h1 + h0;
            long k2 = a * k1 + k0;
            if (k2 > MAX_DEN || k2 < 0 || h2 < 0) break;
            h0 = h1; h1 = h2;
            k0 = k1; k1 = k2;
            double rem = frac - a;
            if (rem < 1e-12) break;
            frac = 1.0 / rem;
        }
        long num = negative ? -h1 : h1;
        long den = k1 == 0 ? 1 : k1;
        return make(num, den);
    }

    @TruffleBoundary
    public static String fracToString(MezzeRecord frac) {
        Object n = num(frac), d = den(frac);
        if (n instanceof Long ln && d instanceof Long ld) {   // the long fast path, as before the growing Int
            long a = ln, b = ld;
            return b == 1 ? Long.toString(a) : a + "/" + b;
        }
        if (d.equals(1L)) {
            return n.toString();
        }
        return n + "/" + d;
    }

    // ==================== Typed-handler entry points ====================
    // Registered by FracOps into TypedNativeHandlers (LO / LLO / OL / OO / OOO / OOB / OD), so a
    // call is CallNativeXX -> one boundary call here, instead of CallNativeScalar packing a
    // boxed Object[] and a PositionalArgs behind its own boundary. EACH stays a
    // @TruffleBoundary: the typed ops are runtime-compiled, and the bodies (guest-error
    // factories, String building) must stay out of the native-image blocklist closure.
    // Measured 2026-12-20, `bench/cases/fracops` k7 (from_int then numerator): 18 891 ps a call
    // where Java (bench/java Baseline k35) is 50; a boundary removal alone measured no gain.

    @TruffleBoundary public static Object makeT(long n, long d) { return make(n, d); }
    @TruffleBoundary public static Object fromIntT(long n) { return fromInt(n); }
    @TruffleBoundary public static Object fromNatT(long n) { return fromNat(n); }
    @TruffleBoundary public static long numeratorT(Object f) { return numerator((MezzeRecord) f); }
    @TruffleBoundary public static long denominatorT(Object f) { return denominator((MezzeRecord) f); }
    @TruffleBoundary public static Object numBig(Object f) { return num((MezzeRecord) f); }
    @TruffleBoundary public static Object denBig(Object f) { return den((MezzeRecord) f); }
    @TruffleBoundary public static Object makeBig(Object n, Object d) { return make(n, d); }
    @TruffleBoundary public static Object fromIntBig(Object n) { return fromInt(n); }
    @TruffleBoundary public static Object addT(Object l, Object r) { return add((MezzeRecord) l, (MezzeRecord) r); }
    @TruffleBoundary public static Object subtractT(Object l, Object r) { return subtract((MezzeRecord) l, (MezzeRecord) r); }
    @TruffleBoundary public static Object multiplyT(Object l, Object r) { return multiply((MezzeRecord) l, (MezzeRecord) r); }
    @TruffleBoundary public static Object divideT(Object l, Object r) { return divide((MezzeRecord) l, (MezzeRecord) r); }
    @TruffleBoundary public static Object negateT(Object f) { return negate((MezzeRecord) f); }
    @TruffleBoundary public static Object absT(Object f) { return abs((MezzeRecord) f); }
    @TruffleBoundary public static Object reduceT(Object f) { return reduce((MezzeRecord) f); }
    @TruffleBoundary public static boolean equalsT(Object l, Object r) { return equals((MezzeRecord) l, (MezzeRecord) r); }
    @TruffleBoundary public static boolean lessThanT(Object l, Object r) { return lessThan((MezzeRecord) l, (MezzeRecord) r); }
    @TruffleBoundary public static boolean greaterThanT(Object l, Object r) { return greaterThan((MezzeRecord) l, (MezzeRecord) r); }
    @TruffleBoundary public static double toFloatT(Object f) { return toFloat((MezzeRecord) f); }
    @TruffleBoundary public static Object toStrT(Object f) { return fracToString((MezzeRecord) f); }

    // ==================== Helper ====================

}
