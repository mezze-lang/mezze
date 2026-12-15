package com.mezze.interpreter.nodes.continuation;

/**
 * An abort travelling as a VALUE rather than as a thrown exception.
 *
 * <p>WHY. `cont.abort` ends the perform that installed the handler it is written
 * in. Today that is `AbortPerformException`, thrown and caught at every perform
 * boundary on the way out: each `perform X in BODY` compiles to a
 * `beginTryCatchOtherwise` whose catch branch pops the chain and rethrows when it
 * is not the owner. MEASURED (`effectsurface` 18 against its control 19):
 * ~65 372 ps for the throw and ~48 294 ps FOR EVERY HANDLER CROSSED, because each
 * re-throw costs about what the first throw cost.
 *
 * <p>The boundary's OTHERWISE branch already pops the chain on normal exit, so a
 * sentinel returned outward reuses that path and the boundary only adds a branch
 * — "is this the sentinel I own?". The exception buys nothing except the
 * unwinding, and the unwinding is the whole cost.
 *
 * <p>IDENTITY. `owner` is the chain slot of the handler whose operation aborted,
 * exactly as on the exception — the perform that pushed that slot is the one this
 * abort ends. {@link #UNOWNED} until a boundary routes it.
 *
 * <p>THIS TYPE MUST NEVER REACH USER CODE. It is an internal marker, and a site
 * that forgets to check for it hands an opaque object to a program as if it were
 * a result — a wrong ANSWER rather than a crash.
 * `AbortNeverSurfacesAsAValueTest` exists to make that visible: it consumes an
 * aborting value in six positions (after a statement, in a record then
 * field-read, in a comparison, in nested arithmetic, in a string interpolation,
 * as a function argument) and asserts what the program returns.
 *
 * <p>Gated by `MEZZE_ABORT_SENTINEL=1`; the exception remains the default until
 * every propagation site is covered and that whole contract is green with it on.
 */
public final class AbortSignal {

    public static final int UNOWNED = -1;

    /** The value the aborted perform evaluates to. */
    public final Object value;

    /** Chain slot of the handler whose operation aborted; UNOWNED until routed. */
    public int owner = UNOWNED;

    public AbortSignal(Object value) {
        this.value = value;
    }

    /**
     * Whether abort travels as a value. Read per call from a volatile rather
     * than a `static final`, deliberately: a `static final` read of getenv is
     * folded at image build time under SVM, so it would freeze to whatever the
     * BUILDER saw — a trap this project has hit twice.
     */
    private static volatile boolean enabled = false;

    public static boolean enabled() {
        return enabled;
    }

    /** Called from `MezzeLanguage.createContext`, which runs at RUNTIME. */
    public static void initFromEnv() {
        enabled = "1".equals(System.getenv("MEZZE_ABORT_SENTINEL"));
        if (enabled) {
            System.err.println("[abort] MEZZE_ABORT_SENTINEL=1 — abort travels as a "
                + "value; propagation is INCOMPLETE, see AbortSignal");
        }
    }

    @Override
    public String toString() {
        return "AbortSignal(owner=" + owner + ", value=" + value + ")";
    }
}
