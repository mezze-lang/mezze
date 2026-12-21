package com.mezze.interpreter.nodes.inline;

import com.mezze.interpreter.values.MezzeRecord;

/**
 * Helper for fraction arithmetic in Direct* nodes.
 * Fractions are MezzeRecord with "numerator" and "denominator" fields.
 */
public final class FractionHelper {

    private static final String NUMERATOR = "numerator";
    private static final String DENOMINATOR = "denominator";

    public static boolean isFraction(Object value) {
        if (!(value instanceof MezzeRecord record)) return false;
        return record.getFieldIndex(NUMERATOR) >= 0 && record.getFieldIndex(DENOMINATOR) >= 0;
    }

    // THE GROWING Int (2026-12-21): the inline `+ - * / == <` on two Fracs delegate to FracNatives, the ONE
    // exact implementation. This helper multiplied its long parts unchecked, so `a * b` on Fracs wrapped while
    // `frac::multiply` grew (found by a Frac literal past 64 bits, which expands into exactly that `*`).

    public static long getNumerator(MezzeRecord frac) {
        return com.mezze.interpreter.nodes.builtin.primitives.FracNatives.numerator(frac);
    }

    public static long getDenominator(MezzeRecord frac) {
        return com.mezze.interpreter.nodes.builtin.primitives.FracNatives.denominator(frac);
    }

    public static MezzeRecord makeFraction(long numerator, long denominator) {
        return com.mezze.interpreter.nodes.builtin.primitives.FracNatives.make(numerator, denominator);
    }

    public static MezzeRecord addFractions(MezzeRecord left, MezzeRecord right) {
        return com.mezze.interpreter.nodes.builtin.primitives.FracNatives.add(left, right);
    }

    public static MezzeRecord subtractFractions(MezzeRecord left, MezzeRecord right) {
        return com.mezze.interpreter.nodes.builtin.primitives.FracNatives.subtract(left, right);
    }

    public static MezzeRecord multiplyFractions(MezzeRecord left, MezzeRecord right) {
        return com.mezze.interpreter.nodes.builtin.primitives.FracNatives.multiply(left, right);
    }

    public static MezzeRecord divideFractions(MezzeRecord left, MezzeRecord right) {
        return com.mezze.interpreter.nodes.builtin.primitives.FracNatives.divide(left, right);
    }

    public static MezzeRecord negateFraction(MezzeRecord frac) {
        return com.mezze.interpreter.nodes.builtin.primitives.FracNatives.negate(frac);
    }

    public static boolean equalFractions(MezzeRecord left, MezzeRecord right) {
        return com.mezze.interpreter.nodes.builtin.primitives.FracNatives.equals(left, right);
    }

    public static int compareFractions(MezzeRecord left, MezzeRecord right) {
        return com.mezze.interpreter.nodes.builtin.primitives.FracNatives.lessThan(left, right) ? -1 : com.mezze.interpreter.nodes.builtin.primitives.FracNatives.greaterThan(left, right) ? 1 : 0;
    }
}
