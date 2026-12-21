package com.mezze.interpreter.nodes.continuation;

import com.oracle.truffle.api.Assumption;
import com.oracle.truffle.api.utilities.CyclicAssumption;

/**
 * A {@link CyclicAssumption} that gives up.
 *
 * <p>The handler-chain assumptions guard cached effect dispatch: a perform site
 * caches its handler while no handler for that effect is pushed or popped. A
 * plain CyclicAssumption hands out a fresh assumption after every invalidation,
 * and the DSL re-caches against it — so code that installs a handler on every
 * call ({@code perform Console in …} in a recursive function, a handler inside
 * a loop) invalidated its own compiled code on every call, recompiled, and
 * invalidated again. Anything else compiled into the same root went with it: a
 * fused list fold beside such a function ran at interpreter speed, ~10x slower,
 * for as long as the program ran.
 *
 * <p>So churn is counted, and past {@link #CHURN_LIMIT} this hands out
 * {@link Assumption#NEVER_VALID}: the cached specializations can no longer be
 * instantiated, those sites settle on the uncached dispatch, and nothing
 * invalidates again. A churn is an assumption that was handed out AND then
 * invalidated; invalidating one nobody holds is skipped entirely, which also
 * keeps the common push/pop from allocating a new assumption every time.
 */
final class StabilityAssumption {

    /** Hand-out-then-invalidate cycles tolerated before giving up for good. */
    static final int CHURN_LIMIT = 8;

    /**
     * How many times a given-up effect may be FORGIVEN ({@link #recover}) before it stays on
     * the churned tier for good.
     *
     * <p>WHY A CAP. Forgiveness after a quiet run assumes the churn is over. An effect whose
     * handler is installed once per BATCH of operations — `perform SeededRandom in` around
     * 20 000 draws, a handler per request in a server — runs quiet long enough to be forgiven
     * (`RECOVERY_HITS`), then the next install churns it straight back: invalidate, deopt,
     * recompile, every few batches, forever. MEASURED 2026-12-20 on a draw loop under a
     * per-pass perform: 98 ns a draw, against 5.2 under one outer perform — 30 invalidations
     * of `effect-stable-…` in 300 passes. An effect that re-churned after being forgiven this
     * many times has shown it oscillates; it keeps the churned tier, which has no deopts.
     *
     * <p>Read from {@code -Dmezze.effectRecoveries} (default 3) so an A/B needs no rebuild.
     */
    static final int MAX_RECOVERIES = Integer.getInteger("mezze.effectRecoveries", 3);

    /** Times this effect has been forgiven; survives {@link #recover}, cleared by {@link #reset}. */
    private int recoveries;

    private final CyclicAssumption cyclic;

    /**
     * The assumption the CHURNED dispatch tier caches against. Churn never
     * invalidates this one — that is the whole point, and why dropping
     * {@code effectStable} from that tier was worth 2.6x. Only {@link #reset}
     * invalidates it.
     *
     * <p>WHY A SECOND ASSUMPTION IS WHAT RECOVERY NEEDS. {@link #reset} already
     * existed and already invalidated {@code cyclic} first so that nothing
     * holding it could keep using it — but once the churned tier stopped
     * carrying ANY assumption, there was nothing for a reset to dislodge. It
     * kept matching, so the Truffle DSL never re-entered its slow path, never
     * re-called {@link #get()}, and never discovered that the effect had become
     * stable again. A working cheaper-but-not-cheapest tier was itself the
     * thing blocking recovery. Invalidating this assumption DROPS that tier,
     * which is what forces the re-specialization that re-asks.
     */
    private final CyclicAssumption recoveryGate;

    private boolean handedOut;
    private int churns;
    private boolean unstable;

    /**
     * {@link #unstable}, readable WITHOUT the monitor — and the reason it
     * exists is that {@link #invalidate()} is on the hot path of every handler
     * push and every handler pop, for this object and the process-global one,
     * which is four monitor-enters per iteration of a loop that installs a
     * handler. Past {@link #CHURN_LIMIT} all four are a guaranteed no-op.
     *
     * <p>WHY A LOCK-FREE READ IS SOUND HERE, which is not a general property of
     * mirroring a guarded field. This one is MONOTONIC: {@link #get()} returns
     * {@link Assumption#NEVER_VALID} forever once set, so no caller can be
     * holding a valid assumption for this object, and invalidating is then
     * genuinely nothing. A read that is STALE can only be stale in the safe
     * direction — it sees {@code false}, takes the monitor, and does exactly
     * what it did before. Only {@link #reset}, which is for tests, clears it,
     * and it does so under the monitor.
     */
    private volatile boolean gaveUpFast;

    /**
     * {@link #handedOut}, readable WITHOUT the monitor, for the same reason as
     * {@link #gaveUpFast} and with a different argument. An effect whose
     * assumption nobody currently holds still took the monitor on every push
     * and every pop in order to discover that there was nothing to invalidate;
     * after the churn fix a profile still had 124 of ~2 600 install samples
     * inside {@code invalidateLocked}, and this is that path.
     *
     * <p>WHY A LOCK-FREE READ IS NO WEAKER THAN THE MONITOR HERE, which is the
     * only claim that matters. The monitor never ordered an arbitrary
     * {@link #get()} on one thread against an {@link #invalidate()} on another
     * — it only made the two mutually exclusive. A `get()` that lands first is
     * seen by a later volatile read just as it was seen under the lock; a
     * `get()` that lands concurrently was already missable before. And when
     * the flag reads true the monitor is still taken, so the composite action
     * — test, clear, invalidate, count the churn — stays atomic exactly as it
     * was.
     */
    private volatile boolean handedOutFast;

    /**
     * WHAT THE CURRENT ASSUMPTION WAS HANDED OUT FOR: the handler this effect resolved to at that moment
     * (2026-12-21). While the assumption is valid, every holder cached that same handler — any change of
     * resolution invalidated it first — so a push or pop after which the effect STILL resolves to it, or to
     * no handler at all, changes nothing a holder can observe, and {@link #unchangedBy} lets the hot push / pop
     * skip the invalidation. "No handler" is safe because a well-typed program cannot perform an effect with no
     * handler installed on its thread, and the tier that caches without checking is single-threaded only.
     *
     * <p>WHY: a function that installs a handler and then loops, called repeatedly, re-installed the SAME
     * handler record each call, churned past {@link #CHURN_LIMIT}, and every later perform paid the churned
     * tier: bench/cases/itereffect k2 3 044 ps a perform against 533 with the handler installed once; the
     * MEZZE_SKIP_EFFECT_ASSUMPTION ceiling probe gave 558. {@link #UNBOUND} while nothing is handed out;
     * {@link #CONFLICT} if two hand-outs of one assumption ever saw different handlers (then never skip).
     */
    private Object bound = UNBOUND;
    private volatile Object boundFast = UNBOUND;
    private static final Object UNBOUND = new Object();
    private static final Object CONFLICT = new Object();

    StabilityAssumption(String name) {
        this.cyclic = new CyclicAssumption(name);
        this.recoveryGate = new CyclicAssumption(name + "-tier");
    }

    /** The assumption for the churned tier. See {@link #recoveryGate}. */
    Assumption tierAssumption() {
        return recoveryGate.getAssumption();
    }

    /**
     * True once churn has made {@link #get()} permanently {@code NEVER_VALID}.
     * Read before resetting, so a quiescent effect that never churned is not
     * handed a pointless deoptimization.
     */
    synchronized boolean hasGivenUp() {
        return unstable;
    }

    /** {@link #get()}, recording the handler the effect resolves to now — see {@link #bound}. */
    synchronized Assumption get(Object resolution) {
        if (unstable) return Assumption.NEVER_VALID;
        if (!handedOut) bound = resolution;
        else if (bound != resolution) bound = CONFLICT;
        boundFast = bound;
        return get();
    }

    /**
     * True when a push or pop that leaves the effect resolving to {@code resolution} changes nothing a holder of
     * the current assumption could observe — see {@link #bound}. Lock-free: a stale read sees UNBOUND or the
     * previous binding, and the caller then invalidates, which is the old behaviour.
     */
    boolean unchangedBy(Object resolution) {
        Object b = boundFast;
        return b != UNBOUND && b != CONFLICT && (resolution == b || resolution == null);
    }

    /** Whether {@link #unchangedBy} could answer true — lets the caller skip resolving when it cannot. */
    boolean mayBeBound() {
        Object b = boundFast;
        return b != UNBOUND && b != CONFLICT;
    }

    /** The assumption to cache against; never valid once this has given up. */
    synchronized Assumption get() {
        if (unstable) return Assumption.NEVER_VALID;
        handedOut = true;
        handedOutFast = true;
        return cyclic.getAssumption();
    }

    /**
     * The state this assumption guards has changed.
     *
     * <p>The lock-free early return is the point — see {@link #gaveUpFast}.
     */
    void invalidate() {
        if (gaveUpFast || !handedOutFast) return;
        invalidateLocked();
    }

    private synchronized void invalidateLocked() {
        if (!handedOut) return;
        handedOut = false;
        handedOutFast = false;
        bound = UNBOUND;
        boundFast = UNBOUND;
        cyclic.invalidate();
        if (++churns >= CHURN_LIMIT) {
            unstable = true;
            gaveUpFast = true;
        }
    }

    /**
     * Forgive a given-up effect after a quiet run — unless it has already been forgiven
     * {@link #MAX_RECOVERIES} times and churned back each time, in which case it stays on the
     * churned tier (see {@link #MAX_RECOVERIES}).
     */
    synchronized void recover() {
        if (!unstable || recoveries >= MAX_RECOVERIES) return;
        int forgiven = recoveries + 1;
        reset();
        recoveries = forgiven;
    }

    /** Start over, as if never churned. Invalidates first, so nothing still
     *  holding the current assumption can keep using it. */
    synchronized void reset() {
        recoveries = 0;
        cyclic.invalidate();
        // Drop the churned tier, so the DSL re-specializes and re-asks get().
        recoveryGate.invalidate();
        handedOut = false;
        handedOutFast = false;
        bound = UNBOUND;
        boundFast = UNBOUND;
        churns = 0;
        unstable = false;
        gaveUpFast = false;
    }
}
