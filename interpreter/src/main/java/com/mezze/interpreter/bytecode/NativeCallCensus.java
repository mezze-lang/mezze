package com.mezze.interpreter.bytecode;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * MEZZE_LOG_SCALAR_NATIVE=1: COUNTS the calls that reach the GENERIC scalar-native call
 * ({@link MezzeBytecodeRootNode.CallNativeScalar}: a boundary over a boxed {@code Object[]}, ~5-30 ns
 * a call — perf/areas/per-op-sweep.md "frac") and prints them, busiest first, at exit.
 *
 * <p>Also the RECORD-ABI natives ({@link MezzeBytecodeRootNode.CallNativeRecord}, named
 * {@code rec:<name>}): a boundary that builds a {@code MezzeRecord} for the arguments on every
 * call. The first census counted only the scalar call and so could not see them at all —
 * `atom::deref`, 7.7 ns a call, was one.
 *
 * <p>WHY CALLS AND NOT EMISSIONS: a stdlib module is lowered whole when it is imported, so logging
 * at emission names every native of every imported module for every program — it cannot tell a
 * hot native from one that is never called. The counter sits INSIDE the existing boundary, so
 * with the switch off it costs one static-final read there and nothing in compiled code.
 * JVM diagnostic only: the switch is folded at image build time in a native image.
 */
public final class NativeCallCensus {
    private NativeCallCensus() {}

    static final boolean ON = System.getenv("MEZZE_LOG_SCALAR_NATIVE") != null;

    /**
     * TESTS ONLY: when set, every RECORD-ABI handler invoked is added to it, so a test can assert
     * a native did NOT take the record path (ZeroParamNativeScalarAbiTest, B-24). Read inside the
     * record call's existing boundary — one volatile read on a path that builds a record anyway.
     */
    public static volatile java.util.Set<Object> TEST_RECORD_HITS;
    private static final Map<Object, String> NAMES = new ConcurrentHashMap<>();
    private static final Map<String, LongAdder> COUNTS = new ConcurrentHashMap<>();

    static {
        if (ON) {
            Runtime.getRuntime().addShutdownHook(new Thread(NativeCallCensus::print));
        }
    }

    /** Called at emission, so a call can be named by its handler. */
    static void name(Object handler, String name) {
        NAMES.putIfAbsent(handler, name);
    }

    @TruffleBoundary
    static void hit(Object handler) {
        COUNTS.computeIfAbsent(NAMES.getOrDefault(handler, "?" + handler), k -> new LongAdder()).increment();
    }

    private static void print() {
        COUNTS.entrySet().stream()
            .sorted((a, b) -> Long.compare(b.getValue().sum(), a.getValue().sum()))
            .forEach(e -> System.err.println("[scalar-native] " + e.getValue().sum() + " " + e.getKey()));
    }
}
