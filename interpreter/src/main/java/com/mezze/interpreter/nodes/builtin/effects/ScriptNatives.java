package com.mezze.interpreter.nodes.builtin.effects;

import com.mezze.datastructures.seq.MezzeSeq;
import com.mezze.interpreter.runtime.NativeTypeMismatchException;
import com.mezze.interpreter.values.MezzeRecord;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * SAMPLE-5: a scripted operation's values, handed out in CALL order.
 *
 * `mez sample` runs a function whose effects nothing handles by drawing each
 * operation's results up front, like an argument, and generating a performer that
 * hands them back. Handler config is immutable, so the position in the sequence
 * lives here — one cursor per (row key, operation), so rows never share one and
 * neither do two operations of the same row.
 *
 * Past the end the sequence repeats from the start: the row's column shows the
 * whole sequence, so what a later call returned is still on the table.
 */
public final class ScriptNatives {

    private ScriptNatives() {}

    /**
     * Read cursors PER CONTEXT. Static, they were shared by key across every
     * program on the Engine: one program's reads advanced another's position.
     */
    private static final class State {
        final ConcurrentHashMap<Cursor, AtomicLong> cursors = new ConcurrentHashMap<>();
    }

    /** (row key, operation): a record key, not the `key + "/" + op` string it replaced. */
    private record Cursor(long key, long op) {}

    @TruffleBoundary
    private static ConcurrentHashMap<Cursor, AtomicLong> cursors() {
        return com.mezze.interpreter.runtime.MezzeContext.get(null)
            .nativeState(State.class, State::new).cursors;
    }

    @TruffleBoundary
    public static Object next(MezzeRecord args) {
        return nextT(seq(args, "values"), integer(args, "key"), integer(args, "op"));
    }

    /** The scalar-ABI form (OLLO, RandomOps); the record form above delegates here. */
    @TruffleBoundary
    public static Object nextT(Object v, long key, long op) {
        if (!(v instanceof MezzeSeq values)) {
            throw new NativeTypeMismatchException("'values' must be a sequence, got " + (v == null ? "null" : v.getClass().getSimpleName()));
        }
        int n = values.size();
        if (n == 0) {
            throw new NativeTypeMismatchException("a scripted operation was given no values to hand out");
        }
        long call = cursors().computeIfAbsent(new Cursor(key, op), k -> new AtomicLong()).getAndIncrement();
        return values.get((int) (call % n));
    }

    private static Object field(MezzeRecord r, String name) {
        int i = r.getFieldIndex(name);
        if (i < 0) throw new NativeTypeMismatchException("Missing field '" + name + "'");
        return r.getField(i);
    }

    private static long integer(MezzeRecord r, String name) {
        Object v = field(r, name);
        if (v instanceof Long l) return l;
        throw new NativeTypeMismatchException("'" + name + "' must be an Int, got " + (v == null ? "null" : v.getClass().getSimpleName()));
    }

    private static MezzeSeq seq(MezzeRecord r, String name) {
        Object v = field(r, name);
        if (v instanceof MezzeSeq s) return s;
        throw new NativeTypeMismatchException("'" + name + "' must be a sequence, got " + (v == null ? "null" : v.getClass().getSimpleName()));
    }
}
