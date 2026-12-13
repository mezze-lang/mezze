package com.mezze.interpreter;

import com.mezze.interpreter.nodes.continuation.HandlerChainRegistry;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * `HandlerChainRegistry.SKIP_INVALIDATE` must stay a NON-FINAL VOLATILE field.
 *
 * <p>THIS GUARDS A PERFORMANCE PROPERTY THAT LOOKS LIKE A STYLE MISTAKE, which
 * is exactly why it needs a test. The field is written once before any guest
 * code runs and never again, so every reviewer's instinct — and every static
 * analyser — says to make it `static final` or drop the `volatile`. Doing either
 * costs 1.38x on the handler install.
 *
 * <p>MEASURED on `bench/cases/effectsurface` kernel 5, SVM, native binaries
 * interleaved twice with the tier control steady at 510-525:
 *
 * <pre>
 *   `static final boolean` (the branch folds) ... 48 490   47 698
 *   the env read cached in the hot path ......... 36 553   36 276
 *   a volatile `false` and nothing else ........ 34 904   34 694
 * </pre>
 *
 * <p>With a foldable constant the branch disappears and `invalidateAssumptions`
 * inlines wholesale into `pushSimple`/`popSimple`; unfoldable, it stays a call
 * and the pair compiles to two small AOT methods. The abort row moves with it
 * (167 507 → 140 817), and the JVM is unaffected either way — verified by an
 * interleaved A/B of both launchers, where install and abort were identical.
 *
 * <p>MAKING IT `final` ALSO BREAKS THE PROBE ON SVM, which is how it was broken
 * before: that runtime initialises classes during the image build and folds what
 * they produce, so a `static final` read of `MEZZE_SKIP_HANDLER_INVALIDATE`
 * freezes to the BUILDER's environment and no runtime variable can move it. The
 * decomposition it supports was a JVM-only result until this was fixed.
 *
 * <p>This test cannot prove the inlining; it pins the one property the
 * measurement rests on, so the regression is a failing test rather than a silent
 * 1.38x.
 */
class HandlerInvalidationFlagShapeTest {

    private static Field theFlag() throws NoSuchFieldException {
        Field f = HandlerChainRegistry.class.getDeclaredField("SKIP_INVALIDATE");
        f.setAccessible(true);
        return f;
    }

    @Test
    void theFlagIsVolatile() throws Exception {
        assertTrue(Modifier.isVolatile(theFlag().getModifiers()),
                "SKIP_INVALIDATE lost `volatile`: the branch in "
                        + "invalidateAssumptions can now fold, it inlines into "
                        + "pushSimple/popSimple, and the handler install is "
                        + "1.38x slower on SVM (34 800 -> 48 100 ps/iter)");
    }

    @Test
    void theFlagIsNotFinal() throws Exception {
        assertFalse(Modifier.isFinal(theFlag().getModifiers()),
                "SKIP_INVALIDATE became final: that both restores the 1.38x "
                        + "regression and freezes the probe at image build time "
                        + "on SVM, where class initialisers run during the build");
    }

    /** And it must be OFF in a normal run, or every install reuses stale state. */
    @Test
    void theProbeIsOffByDefault() throws Exception {
        assertFalse((Boolean) theFlag().get(null),
                "the invalidation probe is ON in a normal run — handler "
                        + "invalidation is being skipped and a stale handler "
                        + "can be reused");
    }
}
