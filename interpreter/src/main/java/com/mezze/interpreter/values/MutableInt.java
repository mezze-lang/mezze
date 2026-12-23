package com.mezze.interpreter.values;

import com.oracle.truffle.api.Assumption;
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.Truffle;

import java.math.BigInteger;

/**
 * Mutable int wrapper for safe local mutation.
 *
 * This is the runtime representation of MutInt - a mutable integer.
 * Useful for counters, accumulators, etc.
 *
 * <p>THE GROWING Int (2026-12-21): the cell holds a {@code long} while the value fits and switches to
 * {@link #big} once an update leaves 64 bits (and back when a result fits again). Every long update is
 * exact — one jump-on-overflow, the cost `+` already pays — and only an overflowing update takes the
 * boundary. {@link #get} is the long read; it throws ArithmeticException while the cell is big, so a typed
 * read site moves to {@link #getValue} (TypedNativeHandlers.GrowOL). It used to wrap silently.
 *
 * <p>WHY {@link #NONE_GREW}. The cell is scalar-replaced in a compiled loop (the cell ops have no boundary).
 * A slow path that calls a boundary WITH the cell lets it escape, and `incr` measured 631 -> 1 448 ps an
 * iteration (mutabi k4). While no cell anywhere has grown, the slow path is a deopt instead and the `big`
 * field is never read; the first cell to grow invalidates the assumption, and only then does compiled code
 * carry the general path.
 */
public final class MutableInt {
    private static final Assumption NONE_GREW = Truffle.getRuntime().createAssumption("no mutable Int has grown past 64 bits");

    private long value;
    /** Non-null exactly while the value is past 64 bits (and only ever once NONE_GREW is invalid). */
    private BigInteger big;

    /** True while this cell holds a long — folded to `true` in compiled code while no cell has grown. */
    private boolean small() {
        return NONE_GREW.isValid() || big == null;
    }

    /**
     * Leave the long fast path for update {@code op} (0 add, 1 subtract, 2 multiply, 3 divide, 4 mod). While
     * no cell has grown, this is a deopt BEFORE any work, so nothing here is compiled into the fast path and
     * the cell never escapes; after that, the general boundary.
     */
    private void slow(int op, long operand) {
        if (NONE_GREW.isValid()) {
            CompilerDirectives.transferToInterpreterAndInvalidate();
        }
        updateBig(op, operand);
    }

    public MutableInt(long value) {
        this.value = value;
    }

    /** From an Int in either form. */
    public MutableInt(Object value) {
        setValue(value);
    }

    /** The value as a long; ArithmeticException while it is past 64 bits. */
    public long get() {
        if (!small()) throw new ArithmeticException("a mutable Int past 64 bits");
        return value;
    }

    /** The value as an Int in either form. */
    public Object getValue() {
        return small() ? (Object) value : big;
    }

    public void set(long value) {
        this.value = value;
        if (!NONE_GREW.isValid()) this.big = null;
    }

    /** Store an Int in either form. */
    @TruffleBoundary
    public void setValue(Object v) {
        if (v instanceof Long l) { set(l); return; }
        Object n = BigInts.norm(BigInts.big(v));
        if (n instanceof Long l) {
            set(l);
        } else {
            NONE_GREW.invalidate();
            big = (BigInteger) n;
        }
    }

    public void add(long delta) {
        if (small()) {
            try {
                value = Math.addExact(value, delta);
                return;
            } catch (ArithmeticException grows) {
                // fall through
            }
        }
        slow(0, delta);
    }

    public void subtract(long delta) {
        if (small()) {
            try {
                value = Math.subtractExact(value, delta);
                return;
            } catch (ArithmeticException grows) {
                // fall through
            }
        }
        slow(1, delta);
    }

    public long getAndIncrement() {
        long old = get();
        add(1);
        return old;
    }

    public long incrementAndGet() {
        add(1);
        return get();
    }

    public void multiply(long factor) {
        if (small()) {
            try {
                value = Math.multiplyExact(value, factor);
                return;
            } catch (ArithmeticException grows) {
                // fall through
            }
        }
        slow(2, factor);
    }

    public void divide(long divisor) {
        if (small() && divisor != 0 && !(value == Long.MIN_VALUE && divisor == -1)) {
            value /= divisor;
            return;
        }
        slow(3, divisor);   // by zero: the guest error, as `/`
    }

    public void mod(long divisor) {
        if (small() && divisor != 0) {
            value %= divisor;
            return;
        }
        slow(4, divisor);
    }

    /** An update by an Int that itself grew past 64 bits: {@code op} 0 add, 1 subtract, 2 multiply, 3 divide, 4 mod, 5 write. */
    @TruffleBoundary
    public void updateBig(int op, Object operand) {
        Object cur = getValue();
        setValue(switch (op) {
            case 0 -> BigInts.add(cur, operand);
            case 1 -> BigInts.subtract(cur, operand);
            case 2 -> BigInts.multiply(cur, operand);
            case 3 -> BigInts.divide(cur, operand);
            case 4 -> BigInts.remainder(cur, operand);
            default -> operand;
        });
    }

    /**
     * Compare and swap. Returns true if value was equal to expected and was set to newValue.
     */
    public boolean compareAndSwap(long expected, long newValue) {
        if (small() && this.value == expected) {
            this.value = newValue;
            return true;
        }
        return false;
    }

    /** Compare and swap on Int values in either form. */
    @TruffleBoundary
    public boolean compareAndSwapValue(Object expected, Object newValue) {
        if (getValue().equals(expected)) {
            setValue(newValue);
            return true;
        }
        return false;
    }
}
