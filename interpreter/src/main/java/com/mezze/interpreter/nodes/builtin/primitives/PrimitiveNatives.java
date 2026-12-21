package com.mezze.interpreter.nodes.builtin.primitives;

import com.mezze.interpreter.values.MezzeGuestException;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;

/**
 * Native primitive operations using direct Java implementations.
 *
 * For interpreter dispatch (via NativeDispatch), direct implementations
 * are optimal because:
 * 1. Single-instruction operations (add, mul, etc.) compile identically
 * 2. Truffle nodes with @Specialization(rewriteOn=...) require AST embedding
 * 3. Nodes with @Cached profiles don't work in uncached mode without @GenerateUncached
 *
 * The specialized Truffle nodes in datastructures module are for AST-embedded
 * use cases where node rewriting and profiling provide benefits.
 *
 * <h2>Everything here must be safe to call with any Mezze input</h2>
 *
 * This class is the SHARED implementation the native routes call, so a method
 * here has to carry its own guards — see {@link #intDivide}. It used to also
 * hold unguarded twins of operations that were guarded elsewhere
 * ({@code stringSubstring} raw next to {@code NativeDispatch}'s clamped
 * private copy of the same name, and {@code NativeDispatch} wildcard-imports
 * this package). Nothing called the twins, but deleting a private copy in
 * favour of "the shared helper" would have silently switched to the unguarded
 * one. The 54 uncalled methods are gone; keep it that way — add a method here
 * when a route needs it, not in advance.
 */
public final class PrimitiveNatives {

    private PrimitiveNatives() {}

    // ==================== Int Operations ====================

    // Direct implementations for interpreter dispatch.
    // Note: The specialized Truffle nodes (IntAddNode, etc.) with rewriteOn
    // are optimized for AST-embedded use, not uncached execution.
    // For native dispatch, direct implementations are equally efficient.
    // Guarded for the reason the intDivide comment below states: `a + b` reaches the
    // primitive by four routes, and the same expression must fail the same way
    // whichever one the compiler picks. These used to WRAP silently while the inline
    // node widened to Double — so `+` meant two different things depending on a
    // compilation decision the author cannot see. Both are now the guest-level
    // overflow error. See S-6.
    public static long intAdd(long l, long r) {
        try {
            return Math.addExact(l, r);
        } catch (ArithmeticException overflow) {
            throw MezzeGuestException.arithmeticOverflow("Addition", l, r);
        }
    }

    public static long intSubtract(long l, long r) {
        try {
            return Math.subtractExact(l, r);
        } catch (ArithmeticException overflow) {
            throw MezzeGuestException.arithmeticOverflow("Subtraction", l, r);
        }
    }

    public static long intMultiply(long l, long r) {
        try {
            return Math.multiplyExact(l, r);
        } catch (ArithmeticException overflow) {
            throw MezzeGuestException.arithmeticOverflow("Multiplication", l, r);
        }
    }

    // Guarded here, not just in DirectDivideNode/DirectModuloNode: `a / b`
    // reaches the primitive by four routes (the inline node, the scalar-ABI
    // NativeOp, the typed LLL handler, and the record-ABI NativeDispatch
    // entry), and the same expression must fail the same way whichever route
    // the compiler picks for it.
    public static long intDivide(long l, long r) {
        if (r == 0) throw MezzeGuestException.dividingByZero("Division");
        return l / r;
    }

    public static long intModulo(long l, long r) {
        if (r == 0) throw MezzeGuestException.dividingByZero("Modulo");
        return l % r;
    }

    // Guarded like intMultiply: overflow is the guest error, never a host
    // ArithmeticException. The ONE Int pow — NativeDispatch and the DSL op both call it.
    public static long intPow(long base, long exp) {
        if (exp < 0) return 0;
        long b = base, e = exp, result = 1;
        try {
            while (e > 0) {
                if ((e & 1) == 1) {
                    result = Math.multiplyExact(result, b);
                }
                e >>= 1;
                // Square only while another bit needs it — squaring past the last bit
                // can overflow even though the answer itself fits.
                if (e > 0) b = Math.multiplyExact(b, b);
            }
        } catch (ArithmeticException overflow) {
            throw MezzeGuestException.arithmeticOverflow("Power", base, exp);
        }
        return result;
    }

    public static long intNegate(long n) {
        return -n;
    }

    public static long intAbs(long n) {
        return Math.abs(n);
    }

    // Direct implementations for simple intrinsic operations
    public static long intMin(long l, long r) {
        return Math.min(l, r);
    }

    public static long intMax(long l, long r) {
        return Math.max(l, r);
    }

    public static long intClamp(long n, long min, long max) {
        return Math.max(min, Math.min(max, n));
    }

    public static long intSign(long n) {
        return Long.signum(n);
    }

    // Comparisons - direct implementations
    public static boolean intLt(long l, long r) {
        return l < r;
    }

    public static boolean intLte(long l, long r) {
        return l <= r;
    }

    public static boolean intGt(long l, long r) {
        return l > r;
    }

    public static boolean intGte(long l, long r) {
        return l >= r;
    }

    public static boolean intEq(long l, long r) {
        return l == r;
    }

    public static boolean intNeq(long l, long r) {
        return l != r;
    }

    // ==================== Float Operations ====================

    // Direct implementations for interpreter dispatch.
    public static double floatAdd(double l, double r) {
        return l + r;
    }

    public static double floatSubtract(double l, double r) {
        return l - r;
    }

    public static double floatMultiply(double l, double r) {
        return l * r;
    }

    public static double floatDivide(double l, double r) {
        return l / r;
    }

    public static double floatNegate(double n) {
        return -n;
    }

    public static double floatAbs(double n) {
        return Math.abs(n);
    }

    public static double floatMin(double l, double r) {
        return Math.min(l, r);
    }

    public static double floatMax(double l, double r) {
        return Math.max(l, r);
    }

    public static double floatClamp(double n, double min, double max) {
        return Math.max(min, Math.min(max, n));
    }

    public static double floatSqrt(double n) {
        return Math.sqrt(n);
    }

    // Math functions - direct intrinsic calls
    public static double floatFloor(double n) {
        return Math.floor(n);
    }

    public static double floatCeil(double n) {
        return Math.ceil(n);
    }

    public static long floatRound(double n) {
        return Math.round(n);
    }

    public static double floatSin(double n) {
        return Math.sin(n);
    }

    public static double floatCos(double n) {
        return Math.cos(n);
    }

    public static double floatTan(double n) {
        return Math.tan(n);
    }

    public static double floatAsin(double n) {
        return Math.asin(n);
    }

    public static double floatAcos(double n) {
        return Math.acos(n);
    }

    public static double floatAtan(double n) {
        return Math.atan(n);
    }

    public static double floatAtan2(double y, double x) {
        return Math.atan2(y, x);
    }

    public static double floatExp(double n) {
        return Math.exp(n);
    }

    public static double floatLog(double n) {
        return Math.log(n);
    }

    public static double floatLog10(double n) {
        return Math.log10(n);
    }

    public static double floatPow(double base, double exp) {
        return Math.pow(base, exp);
    }

    public static double floatSignum(double n) {
        return Math.signum(n);
    }

    // Comparisons - direct implementations
    public static boolean floatLt(double l, double r) {
        return l < r;
    }

    public static boolean floatLte(double l, double r) {
        return l <= r;
    }

    public static boolean floatGt(double l, double r) {
        return l > r;
    }

    public static boolean floatGte(double l, double r) {
        return l >= r;
    }

    public static boolean floatEq(double l, double r) {
        return l == r;
    }

    public static boolean floatNeq(double l, double r) {
        return l != r;
    }

    public static boolean floatIsNaN(double n) {
        return Double.isNaN(n);
    }

    public static boolean floatIsInfinite(double n) {
        return Double.isInfinite(n);
    }

    public static boolean floatIsFinite(double n) {
        return Double.isFinite(n);
    }

    // ==================== Bool Operations ====================

    // Bool comparisons
    public static boolean boolEq(boolean l, boolean r) {
        return l == r;
    }

    public static boolean boolNeq(boolean l, boolean r) {
        return l != r;
    }

    // Direct implementations - boolean operations are single instructions
    public static boolean boolAnd(boolean l, boolean r) {
        return l && r;
    }

    public static boolean boolOr(boolean l, boolean r) {
        return l || r;
    }

    public static boolean boolNot(boolean v) {
        return !v;
    }

    public static boolean boolXor(boolean l, boolean r) {
        return l ^ r;
    }

    // ==================== String Operations ====================

    // String comparisons
    public static boolean strEq(String l, String r) {
        return l.equals(r);
    }

    public static boolean strNeq(String l, String r) {
        return !l.equals(r);
    }

    public static boolean strLt(String l, String r) {
        return l.compareTo(r) < 0;
    }

    public static boolean strLte(String l, String r) {
        return l.compareTo(r) <= 0;
    }

    public static boolean strGt(String l, String r) {
        return l.compareTo(r) > 0;
    }

    public static boolean strGte(String l, String r) {
        return l.compareTo(r) >= 0;
    }

    public static int stringLength(String s) {
        return s.length();
    }

    /**
     * AN ASCII FAST PATH HERE HAS NOW FAILED TWICE, for two different reasons,
     * and the second attempt is what eliminated the first one's suspect. Do not
     * try a third without reading both.
     *
     * <p>ATTEMPT ONE (PERF-LOG, "An ASCII fast path for case conversion: tried,
     * measured, REVERTED") won the per-character term, 790 -> 520 ps, and lost
     * anyway: {@code toCharArray} inflates a Latin1 string to UTF-16 and
     * {@code new String(char[])} compresses it back, which took the FIXED cost
     * from 4567 to 11396 ps and made 15-character strings 0.86x. Its verdict
     * named the blocker as the loop's data-dependent bail on the first
     * non-ASCII character: "neither is vectorised, and neither CAN be while the
     * loop carries" it.
     *
     * <p>ATTEMPT TWO (2026-12-10) removed exactly that. It accumulated every
     * code unit into an {@code int} and tested it ONCE after the loop, so there
     * was no data-dependent exit and the per-character work was a compare and a
     * blend. A/B on ONE binary, two environments, controls flat:
     *
     * <pre>
     *   to_upper  15 chars   16 578 -> 19 068   0.87x   a REGRESSION again
     *   to_upper  64 chars   55 034 -> 49 157   1.12x
     *   to_upper 131 chars  108 412 -> 98 915   1.10x
     *   per character           792 ->    688   1.15x
     * </pre>
     *
     * <p>SO THE BAIL WAS NOT THE BLOCKER. A branch-free loop over a char[] does
     * not vectorise here either — 688 ps a character is still about two cycles
     * EACH — and it is slower per character than attempt one's branching loop
     * was, because the reductions it carries are themselves a dependency. Two
     * loop shapes, one with the bail and one without, both scalar.
     *
     * <p>WHAT IS LEFT TO TRY, and the only thing left: stop hoping the host
     * compiler vectorises this and write the vectors. The Vector API is already
     * loaded in this build for {@code SeqSumLongSIMDNode}, and the shape wants
     * to run over LATIN1 BYTES rather than inflated chars, which also deletes
     * the inflate/compress fixed cost that sank both attempts. Note that the
     * ceiling is NOT {@code str::concat}'s 26 ps/char: that is a bulk
     * arraycopy with no per-character operation at all, so it bounds the copy
     * component and nothing more.
     *
     * <p>Both routes to this primitive — {@link
     * com.mezze.interpreter.bytecode.MezzeBytecodeRootNode.InlineStringUnary}
     * and NativeDispatch's handler — delegate here, which is the one thing
     * attempt two left behind: the {@code Locale.ROOT} rule is BUG 37's
     * invariant and belongs in ONE place.
     */
    @TruffleBoundary
    public static String stringToLowerCase(String s) {
        // Locale.ROOT: a language primitive must not vary by host locale.
        // See MezzeBytecodeRootNode's TO_UPPER case for the Turkish-locale
        // demonstration.
        return s.toLowerCase(java.util.Locale.ROOT);
    }

    @TruffleBoundary
    public static String stringToUpperCase(String s) {
        // Locale.ROOT — same reason as stringToLowerCase above.
        return s.toUpperCase(java.util.Locale.ROOT);
    }

    @TruffleBoundary
    public static String stringTrim(String s) {
        return s.trim();
    }

    @TruffleBoundary
    public static String stringReplace(String s, String target, String replacement) {
        return s.replace(target, replacement);
    }

    /**
     * Replace the FIRST occurrence of {@code target}, literally.
     *
     * Both sides are literal, exactly as in {@link #stringReplace}: the two
     * are the same operation differing only in how many occurrences they
     * take, so they must not disagree about what their arguments mean.
     *
     * This deliberately does not go through {@code String.replaceFirst}.
     * That takes a regex for the search AND a replacement TEMPLATE, in which
     * {@code $} and {@code \} are metacharacters — so quoting only the search
     * side (the previous implementation) left the replacement live: replacing
     * with a price like {@code "$5"} threw IndexOutOfBoundsException out of
     * the regex engine, {@code "c$"} threw IllegalArgumentException, and
     * {@code "$0"} silently substituted the matched text instead of itself.
     */
    @TruffleBoundary
    public static String stringReplaceFirst(String s, String target, String replacement) {
        int at = s.indexOf(target);
        if (at < 0) return s;
        return s.substring(0, at) + replacement + s.substring(at + target.length());
    }

    public static String stringConcat(String s, String other) {
        return s.concat(other);
    }

    /**
     * `s` repeated `n` times, or empty for n <= 0.
     *
     * A native because the Mezze version recursed once per copy and overflowed
     * the stack at a couple of thousand — well before a string is big enough to
     * be interesting. String.repeat allocates the result once.
     */
    @TruffleBoundary
    public static String stringRepeat(String s, long n) {
        if (n <= 0 || s.isEmpty()) return "";
        if (n > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                "Cannot repeat a string " + n + " times: the count exceeds the maximum string length");
        }
        return s.repeat((int) n);
    }

    // ==================== Conversion Operations ====================

    public static double intToFloat(long n) {
        return (double) n;
    }

    public static long floatToInt(double n) {
        return (long) n;
    }

    @TruffleBoundary
    public static String intToString(long n) {
        return Long.toString(n);
    }

    // ==================== Nat Operations ====================
    // Nat is represented as long, same as Int but non-negative

    // Guarded like the Int twins above, and for the same reason. `Nat` is erased to
    // a long, so an unguarded `+` WRAPPED a large Nat to a negative one — a natural
    // number below zero, the one thing the type rules out. Sum and product of two
    // non-negative longs can only leave range upward, so the exact ops suffice.
    public static long natAdd(long l, long r) {
        try {
            return Math.addExact(l, r);
        } catch (ArithmeticException overflow) {
            throw MezzeGuestException.natOverflow("Addition", l, r);
        }
    }

    public static long natMultiply(long l, long r) {
        try {
            return Math.multiplyExact(l, r);
        } catch (ArithmeticException overflow) {
            throw MezzeGuestException.natOverflow("Multiplication", l, r);
        }
    }

    public static long natDivide(long l, long r) {
        if (r == 0) throw MezzeGuestException.dividingByZero("Division");
        return l / r;
    }

    public static long natModulo(long l, long r) {
        if (r == 0) throw MezzeGuestException.dividingByZero("Modulo");
        return l % r;
    }

    // Nat comparisons (same as int since both are long)
    public static boolean natEq(long l, long r) {
        return l == r;
    }

    public static boolean natNeq(long l, long r) {
        return l != r;
    }

    public static boolean natLt(long l, long r) {
        return l < r;
    }

    public static boolean natLte(long l, long r) {
        return l <= r;
    }

    public static boolean natGt(long l, long r) {
        return l > r;
    }

    public static boolean natGte(long l, long r) {
        return l >= r;
    }

    /**
     * The STRUCTURAL hash of a value — what a derived {@code Hash} instance means.
     *
     * This is already what every hash container computes for its keys
     * (the hash containers call {@code elem.hashCode()}), so a type whose
     * {@code Hash} is derived hashes exactly as it does today: adding the ability
     * changes no behaviour and costs no performance for the common case. A type
     * that writes its own {@code Hash} overrides this, which is the point — a
     * hand-written {@code Eq} and a structural hash disagree, and a hash container
     * that buckets by one and compares by the other silently holds both of two
     * equal values.
     *
     * {@code MezzeRecord} and the variant/seq values define {@code hashCode} over
     * their contents, so this is stable for compound values and not identity-based.
     */
    @TruffleBoundary
    public static long structuralHash(Object value) {
        return value == null ? 0L : (long) value.hashCode();
    }

    // ==================== Parsing without exceptions ====================

    /**
     * `Long.parseLong` of the trimmed string, or null when it is not one — WITHOUT throwing for the
     * common invalid inputs. An invalid `int::from_str` threw NumberFormatException, and filling its
     * stack trace under the interpreter's deep stack cost 2.9 us against ~70 ns for a valid parse
     * (2026-12-21). A syntax check first (an optional sign, then ASCII digits) refuses what cannot
     * parse; anything that passes goes to `Long.parseLong` exactly as before (it still throws, rarely,
     * on overflow), and a non-ASCII character is left to it too (it accepts any Unicode digit).
     */
    public static Long parseLongOrNull(String raw) {
        String s = raw.trim();
        if (!looksLikeLong(s)) return null;
        try { return Long.parseLong(s); } catch (NumberFormatException e) { return null; }
    }

    private static boolean looksLikeLong(String s) {
        int n = s.length();
        if (n == 0) return false;
        int i = (s.charAt(0) == '-' || s.charAt(0) == '+') ? 1 : 0;
        if (i == n) return false;
        for (; i < n; i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') continue;
            if (c >= 128) return true;   // let Long.parseLong judge a Unicode digit
            return false;
        }
        return true;
    }

    /**
     * `Double.parseDouble` of the trimmed string, or null. A string whose first character (after a
     * sign) cannot start any form `parseDouble` accepts — a digit, `.`, `Infinity`, `NaN` — is refused
     * without the parse and its exception (3.1 us for `"x12"`); anything else is parsed as before.
     */
    public static Double parseDoubleOrNull(String raw) {
        String s = raw.trim();
        int n = s.length();
        if (n == 0) return null;
        int i = (s.charAt(0) == '-' || s.charAt(0) == '+') ? 1 : 0;
        if (i == n) return null;
        char c = s.charAt(i);
        if (!((c >= '0' && c <= '9') || c == '.' || c == 'I' || c == 'N')) return null;
        try { return Double.parseDouble(s); } catch (NumberFormatException e) { return null; }
    }
}
