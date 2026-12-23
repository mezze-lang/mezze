package com.mezze.interpreter.nodes.continuation;

import com.mezze.interpreter.values.MezzeRecord;
import com.oracle.truffle.api.Assumption;
import com.oracle.truffle.api.CompilerDirectives.CompilationFinal;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-thread state holder for the effect-handler runtime.
 *
 * <p>All per-thread effect state is consolidated in a single
 * {@link EffectState} struct accessed via one {@link ThreadLocal}. The
 * handler chain and D8 handle stack are merged into a single flat array
 * stack — push/pop touch one structure, not two. Scope hooks
 * (initialize_scope / finalize_scope) are separated into dedicated
 * push/pop methods so the common non-scoped path never probes for
 * scope fields.
 *
 * <p>The struct holds:
 * <ul>
 *   <li>Merged handler+D8 stack — flat arrays indexed by depth.</li>
 *   <li>{@code dispatching} — pointer to the dispatch-only registry
 *       whose op handler is currently running (for EffectBindingNode).</li>
 *   <li>{@code dispatchPool} — 1-slot pool of reusable dispatch
 *       registries.</li>
 * </ul>
 *
 * <p>Matching in chain dispatch is by (effect_hash, op_name) so two
 * in-scope effects with the same simple op name don't collide (#246).
 */
public final class HandlerChainRegistry {

    // Per-op-invocation effect-handler control-flow handles, populated by
    // chain dispatch right before it invokes an op handler. Read by the
    // EffectBindingIR (kind=RESUME/ABORT) lowering inside the op handler
    // body, which calls currentResume() / currentAbort() on the dispatch
    // fiber. Stacked across nested op calls so an inner op's invocation
    // doesn't clobber the outer op's handles.
    private Object[] effectHandleStack = new Object[8]; // [resume0, abort0, resume1, abort1, ...]
    private int effectHandleDepth = 0;

    private static final AtomicLong ID_GEN = new AtomicLong();
    @CompilationFinal final long id = ID_GEN.incrementAndGet();

    // ================================================================
    // Consolidated per-thread effect state — ONE ThreadLocal for all.
    //
    // Handler chain and D8 handle stack are MERGED into flat arrays.
    // Each slot at index i holds: handler record, effect hash, scope
    // value, previous scope, and a BDSL-handle flag.
    //
    // Push = write fields at depth, depth++. Pop = depth--, null fields.
    // Zero heap allocation per push/pop.
    // ================================================================

    /** Initial capacity — effect chains rarely exceed 8. */
    private static final int INITIAL_CAPACITY = 16;

    /** All per-thread effect state in a single struct. */
    static final class EffectState {
        /** How many cont-capable perform boundaries are active on this thread (TaskMachine
         *  bumps it). Zero means NO park can originate here, so natives run their exact
         *  pre-continuation loops and iter consumers never take the cursor route. */
        // Merged handler chain + D8 handle stack — parallel flat arrays.
        MezzeRecord[] handlers = new MezzeRecord[INITIAL_CAPACITY];
        com.mezze.language.typedast.Hash[] effectHashes = new com.mezze.language.typedast.Hash[INITIAL_CAPACITY];
        // Scope hook data — only non-null for scoped effects.
        Object[] scopes = new Object[INITIAL_CAPACITY];
        Object[] prevScopes = new Object[INITIAL_CAPACITY];
        // Whether the slot was pushed by something that catches an abort (a `perform` block, a forced
        // suspend) — not a chain a spawned task merely inherited, which has no catch on this thread.
        boolean[] caught = new boolean[INITIAL_CAPACITY];
        int depth = 0;
        // Separate BDSL Handle depth — counts only pushes from BDSL
        // PushHandlerChain* @Operations (not from installHandlerChainEntries
        // on spawned tasks). Used by insideBdslHandle() to distinguish
        // "inside a BDSL Handle catch boundary" from "chain entries installed
        // for chain dispatch on a spawned task."
        int bdslHandleDepth = 0;

        /** BDSL suspension (the default; off with MEZZE_BDSL_PARK=0): how many native calls with an effectful callback
         *  are on this thread's stack. A park beneath one cannot yield through the native's Java
         *  frames, so it blocks its carrier instead (pinned, as Loom pins a thread). */
        int pins = 0;
        /** A userland scheduler is stepping a fiber IN PLACE on this thread: a call that would pin
         *  the thread (a native that may suspend) first moves the fiber to a carrier. */
        boolean inlineFiber;
        /** The machine task this carrier thread is running (TaskMachine.execute), so a park reads
         *  "on a carrier, not pinned" from the one per-thread lookup. */
        Object currentTask;

        // Current active scope value — the scope returned by the innermost
        // scoped handler's initialize_scope. Read by EffectBindingNode(SCOPE)
        // during op dispatch. Per-thread, so no cross-thread contention.
        Object currentScope;

        // ONE-ELEMENT MEMO FOR THE PER-EFFECT ASSUMPTION, keyed by IDENTITY.
        //
        // `invalidateAssumptions` ran `EFFECT_ASSUMPTIONS.get(effectHash)` on
        // every push AND every pop — a ConcurrentHashMap lookup keyed on a
        // 64-byte Hash, which a CPU profile of the per-iteration install found
        // in 307 of ~700 steady-state samples, the single largest frame. A loop
        // that installs a handler therefore paid two of them per iteration.
        //
        // At any one push site the effect's Hash is the SAME OBJECT every time,
        // so reference equality hits and the lookup disappears; a miss falls
        // back to the map and re-arms the memo, so a chain that alternates
        // between effects is correct, just not memoised. These live here rather
        // than in a static because this state is per-thread by construction —
        // see `currentScope` above — so there is no sharing and no contention.
        /**
         * Whether {@link #noteEffectStateThread()} has already run for the
         * thread this EffectState belongs to.
         *
         * <p>SOUND BY CONSTRUCTION: `EffectState` is per-thread (`STATE` is a
         * ThreadLocal), so once this thread has been recorded, recording it
         * again cannot change any answer — `noteEffectStateThread` compares
         * `Thread.currentThread()` against a recorded thread and returns when
         * they match. What it saves per push and pop is a `Thread.currentThread()`
         * and an `AtomicReference.get()`, on a path taken twice per
         * `perform ... in ...`.
         */
        boolean threadNoted;

        com.mezze.language.typedast.Hash lastAssumptionHash;
        StabilityAssumption lastAssumption;

        HandlerChainRegistry dispatching;
        HandlerChainRegistry dispatchPool;

        // Generation counter for snapshot caching — incremented on every push/pop.
        // Snapshot is reused when depth + generation haven't changed.
        long generation;
        HandlerChainEntry[] cachedSnapshot;
        int cachedSnapshotDepth;
        long cachedSnapshotGen;

        // ONE-ENTRY MEMO for peekHandlerForEffect, which is the hot path of
        // PerformD's verify dispatch tier — the tier every effect op takes
        // once its per-effect assumption has churned past CHURN_LIMIT, which
        // is for the life of the process. Measured: that tier costs 9 768 ps
        // against 815 for a pristine one, and replacing this lookup's BODY
        // with a one-entry memo read 1 723 — so the body, not the boundary
        // crossing, is ~8 of the ~9 ns. Removing the boundary instead was
        // 5.8x WORSE.
        //
        // Keyed on (effect hash IDENTITY, depth, generation). Sound because
        // every site that changes chain CONTENTS also changes depth,
        // generation or both: each slot write is paired with a depth change,
        // and the two depth changes that skip the generation bump
        // (clearHandlerChain, popHandlerChain) both move depth. That is the
        // same invariant the snapshot cache immediately above already relies
        // on. Identity rather than equality on the hash is deliberate: a
        // different-but-equal Hash object MISSES and rescans, which is slower
        // and never wrong.
        //
        // A null result is memoised too — "no handler in scope" is the answer
        // PerformD's guard needs most cheaply when it is about to fall through
        // to the generic path.
        com.mezze.language.typedast.Hash memoHash;
        MezzeRecord memoHandler;
        int memoDepth = -1;
        long memoGeneration = -1;
        /** Phase B: the chain of the TASK running on this thread, captured where it
         *  was spawned. Resolution looks at entries pushed since it was installed
         *  (a `perform` inside the task body), then at this. Null = no task. */
        HandlerChainEntry[] taskChain;
        int taskChainBaseDepth;
        HandlerChainEntry[] memoTaskChain;

        // Consecutive hits on the memo above. A hit proves depth and
        // generation have not moved, so a RUN of them is proof the chain has
        // been stable for that many operations — which is exactly the
        // quiescence signal recovery needs, available for the price of one
        // increment on per-thread state already behind the boundary.
        int memoHits;

        // Reusable ScopedPopResult — avoids one allocation per scoped
        // handler pop. Safe because BDSL PopHandlerChainScoped reads the
        // fields immediately and never stores the reference across pops.
        final ScopedPopResult reusablePopResult = new ScopedPopResult();

        /** Grow all parallel arrays when depth reaches capacity. */
        void grow() {
            int newCap = handlers.length * 2;
            MezzeRecord[] h = new MezzeRecord[newCap];
            com.mezze.language.typedast.Hash[] e = new com.mezze.language.typedast.Hash[newCap];
            Object[] s = new Object[newCap];
            Object[] ps = new Object[newCap];
            caught = java.util.Arrays.copyOf(caught, newCap);
            System.arraycopy(handlers, 0, h, 0, handlers.length);
            System.arraycopy(effectHashes, 0, e, 0, effectHashes.length);
            System.arraycopy(scopes, 0, s, 0, scopes.length);
            System.arraycopy(prevScopes, 0, ps, 0, prevScopes.length);
            handlers = h;
            effectHashes = e;
            scopes = s;
            prevScopes = ps;
        }
    }

    private static final ThreadLocal<EffectState> STATE =
        ThreadLocal.withInitial(EffectState::new);

    /** One thread's state, paired with the thread it belongs to. Immutable, so a reader
     *  that sees one sees a consistent pair. */
    private record Owned(Thread thread, EffectState state) {}

    /** The last thread to ask, and its state. */
    private static volatile Owned LAST;

    /**
     * This thread's {@link EffectState}: the last asker's when that is this thread, else
     * the {@link ThreadLocal}'s.
     *
     * <p>WHY: every push, pop and handler lookup on the hot path read {@code STATE.get()},
     * several times per installed handler, and each is a hash probe in the thread's
     * {@code ThreadLocalMap} — with misses ({@code getEntryAfterMiss}), since Truffle keeps
     * many thread-locals of its own. MEASURED 2026-12-19, `bench/cases/effectsurface` k5
     * (a handler installed per iteration, 27 876 ps): {@code ThreadLocal.get} and its map
     * were ~65% of the samples. One thread doing all the work — the common case, and the
     * one {@code SINGLE_THREADED_EFFECTS} already optimises for — now pays a volatile read
     * and a compare. Several threads alternating fall back to the lookup and replace the
     * pair; each pair is immutable and names its thread, so a thread can only ever get
     * its own state.
     */
    /** Also for a caller that will touch it many times (a carrier). */
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    public static void pin(int delta) { state().pins += delta; }

    /** True when a park here would have a native's Java frames between it and its boundary. */
    public static boolean pinned() { return state().pins > 0; }

    /** On one of the task machine's carriers and not pinned: a park here may yield. */
    public static boolean canYieldPark() {
        EffectState s = state();
        return s.currentTask != null && s.pins == 0;
    }

    static EffectState state() {
        Owned o = LAST;
        Thread t = Thread.currentThread();
        if (o != null && o.thread == t) return o.state;
        EffectState s = STATE.get();
        LAST = new Owned(t, s);
        return s;
    }

    /**
     * The fiber whose op handler is currently being dispatched on the
     * driver's stack, or {@code null}. Used by {@code EffectBindingNode} to
     * locate the fiber that owns the resume/abort handle stack.
     */
    @TruffleBoundary
    public static HandlerChainRegistry dispatching() {
        return state().dispatching;
    }

    /**
     * Mark this fiber as the one being dispatched. Returns the previously
     * pinned fiber so the caller can restore it via {@link #exitDispatch}.
     */
    @TruffleBoundary
    public HandlerChainRegistry enterDispatch() {
        EffectState s = state();
        HandlerChainRegistry prev = s.dispatching;
        s.dispatching = this;
        return prev;
    }

    /** Counterpart to {@link #enterDispatch()}. */
    @TruffleBoundary
    public static void exitDispatch(HandlerChainRegistry previous) {
        state().dispatching = previous;
    }

    /**
     * Historical no-op preserved as a call-site hook. See #255.
     */
    public static <T> T runDetached(java.util.function.Supplier<T> body) {
        return body.get();
    }

    // ----------------------------------------------------------------
    // Handler-chain-stable assumptions.
    //
    // Three levels:
    //   1. Per-effect StabilityAssumption — keyed by effect hash. Invalidated
    //      only when a handler for THAT specific effect is pushed/popped.
    //      Used by PerformD and PerformMutMutateAct so that pushing a
    //      Console handler doesn't invalidate cached Mut specializations.
    //   2. Global StabilityAssumption — invalidated on ANY handler push/pop.
    //      Used by EffectBinding (resume/abort singletons depend on the
    //      entire chain being empty, not just one effect's handler).
    //   3. Single-threaded-effects Assumption — see below. Neither (1) nor
    //      (2) says anything about WHICH thread a handler belongs to, and
    //      the caches they guard live on shared nodes.
    // ----------------------------------------------------------------

    // Both give up after repeated churn — see StabilityAssumption.
    private static final StabilityAssumption HANDLER_CHAIN_STABLE =
        new StabilityAssumption("handler-chain-stable");

    private static final java.util.concurrent.ConcurrentHashMap<
            com.mezze.language.typedast.Hash, StabilityAssumption> EFFECT_ASSUMPTIONS =
        new java.util.concurrent.ConcurrentHashMap<>();

    // ----------------------------------------------------------------
    // Single-threaded effects.
    //
    // The handler chain is per-thread ({@link #STATE} is a ThreadLocal),
    // but the dispatch caches that read it hang off Truffle nodes, which
    // are SHARED between threads. So `@Cached("peekHandlerForEffect(h)")`
    // stores ONE thread's handler where every thread will read it, and the
    // assumptions above cannot notice: they are keyed by effect, not by
    // thread, so a push on thread B both invalidates A's cache and lets B
    // re-specialize the shared node with B's handler. A then performs
    // through B's handler with no assumption violated — a silently wrong
    // value, reachable only when two threads handle the same effect.
    //
    // Checking the thread's own chain on every perform fixes that but
    // pays a ThreadLocal probe per operation, which is exactly the cost
    // the cache exists to remove. So instead: this assumption holds while
    // only ONE thread has ever touched handler state, which is the whole
    // of every single-threaded program. While it holds, the cached handler
    // provably belongs to the only thread that can read it and needs no
    // check; once a second thread appears it is invalidated FOREVER (a
    // plain Assumption, not a CyclicAssumption — there is no going back),
    // and dispatch moves to a specialization that verifies the handler.
    //
    // Set once, invalidated at most once, read only off the hot path.
    // ----------------------------------------------------------------

    private static final Assumption SINGLE_THREADED_EFFECTS =
        com.oracle.truffle.api.Truffle.getRuntime()
            .createAssumption("single-threaded-effects");

    private static final java.util.concurrent.atomic.AtomicReference<Thread>
        EFFECT_STATE_THREAD = new java.util.concurrent.atomic.AtomicReference<>();

    /**
     * Valid while every push, pop, inherited install and cached dispatch of
     * handler state has come from a single thread. Guards the
     * handler-identity-free fast paths in {@code PerformD} and
     * {@code PerformMutMutateAct}.
     *
     * <p>Callers that are about to CACHE something derived from this thread's
     * chain must call {@link #noteEffectStateThread()} first — a thread that
     * only performs, never handles, is otherwise invisible here, and reading a
     * cache built by another thread is exactly the bug this guards. Both
     * dispatch nodes do so in their assumption initializer, which the Truffle
     * DSL evaluates at specialization time, not per call.
     */
    @TruffleBoundary
    public static Assumption getSingleThreadedEffectsAssumption() {
        return SINGLE_THREADED_EFFECTS;
    }

    /**
     * Record that the current thread is touching handler state, and drop the
     * single-threaded assumption the first time that is a second thread.
     * Called from every path that changes a thread's chain — including
     * {@link #installHandlerChainEntries}, which deliberately skips the
     * per-effect invalidation but is precisely how a spawned thread acquires
     * handlers — and from the dispatch nodes when they specialize.
     */
    @TruffleBoundary
    public static void noteEffectStateThread() {
        Thread current = Thread.currentThread();
        Thread known = EFFECT_STATE_THREAD.get();
        if (known == current) return;
        if (known == null && EFFECT_STATE_THREAD.compareAndSet(null, current)) return;
        // Either another thread won the race or one was already recorded.
        // Re-read rather than trusting `known`: with three threads starting
        // at once, the CAS can fail against a thread that IS us.
        if (EFFECT_STATE_THREAD.get() != current && SINGLE_THREADED_EFFECTS.isValid()) {
            SINGLE_THREADED_EFFECTS.invalidate();
        }
    }

    /**
     * Global assumption: valid as long as NO handler push/pop has happened.
     * Used by EffectBinding where resume/abort singletons depend on the
     * entire chain state, not a single effect.
     */
    @TruffleBoundary
    public static Assumption getHandlerChainStableAssumption() {
        return HANDLER_CHAIN_STABLE.get();
    }

    /**
     * Per-effect assumption: valid as long as no handler for THIS specific
     * effect has been pushed or popped. Used by PerformD and
     * PerformMutMutateAct so that unrelated handler changes (e.g. Console)
     * don't invalidate cached Mut or Async dispatch specializations.
     */
    @TruffleBoundary
    public static Assumption getEffectStableAssumption(com.mezze.language.typedast.Hash effectHash) {
        return getOrCreateEffectAssumption(effectHash).get(peekHandlerForEffect(effectHash));
    }

    /**
     * The assumption the churned dispatch tier caches against — see
     * {@link StabilityAssumption#tierAssumption()}. Churn leaves it alone;
     * recovery invalidates it to force a re-specialization.
     */
    @TruffleBoundary
    public static Assumption getChurnedTierAssumption(com.mezze.language.typedast.Hash effectHash) {
        return getOrCreateEffectAssumption(effectHash).tierAssumption();
    }

    /**
     * How many consecutive memo hits prove an effect's handler chain has
     * settled. At a few nanoseconds an operation this is a fraction of a
     * millisecond of steady running, and it is paid once per churn episode.
     */
    private static final int RECOVERY_HITS = 1 << 16;

    /**
     * A run of stable lookups has proved this effect quiescent, so forgive its
     * churn and let dispatch return to the tier that needs no check at all.
     *
     * <p>Self-limiting by construction: a loop that installs a handler every
     * iteration changes the generation every iteration, so the memo never hits,
     * the counter never arms, and there is no tier thrash to pay for. An effect
     * that never gave up is left alone rather than handed a pointless
     * deoptimization.
     */
    @TruffleBoundary
    private static void noteStableRun(com.mezze.language.typedast.Hash effectHash) {
        StabilityAssumption ea = EFFECT_ASSUMPTIONS.get(effectHash);
        if (ea != null && ea.hasGivenUp()) ea.recover();
    }

    /** Whether this effect has churned past its limit. Tests only. */
    public static boolean hasGivenUpForTests(com.mezze.language.typedast.Hash effectHash) {
        StabilityAssumption ea = EFFECT_ASSUMPTIONS.get(effectHash);
        return ea != null && ea.hasGivenUp();
    }

    /**
     * How many effects have currently churned past their limit. Tests only —
     * recovery is invisible from inside the language (it changes which
     * dispatch tier runs, never an answer), so this is the only way a test can
     * assert that a quiescent effect got its free tier back.
     */
    public static int givenUpCountForTests() {
        int n = 0;
        for (StabilityAssumption a : EFFECT_ASSUMPTIONS.values()) if (a.hasGivenUp()) n++;
        return n;
    }

    private static StabilityAssumption getOrCreateEffectAssumption(
            com.mezze.language.typedast.Hash effectHash) {
        StabilityAssumption existing = EFFECT_ASSUMPTIONS.get(effectHash);
        if (existing != null) return existing;
        return EFFECT_ASSUMPTIONS.computeIfAbsent(effectHash,
            h -> new StabilityAssumption("effect-stable-" + h.getHex().substring(0, 8)));
    }

    /**
     * Forget all churn, so cached dispatch is available again. For tests that
     * exercise the cached path: the assumptions are process-global, and earlier
     * tests in the same JVM can have pushed an effect past its churn limit.
     */
    @TruffleBoundary
    public static void resetStabilityForTests() {
        HANDLER_CHAIN_STABLE.reset();
        for (StabilityAssumption a : EFFECT_ASSUMPTIONS.values()) a.reset();
    }

    /** Invalidate both per-effect and global assumptions. */
    private static void invalidateAssumptions(com.mezze.language.typedast.Hash effectHash) {
        invalidateAssumptions(state(), effectHash);
    }

    /**
     * The same thing for a caller that already holds the state, which the hot
     * push/pop pair does — see {@code EffectState.lastAssumptionHash} for why
     * the map lookup is worth memoising.
     */
    /**
     * CEILING PROBE, not an optimisation: {@code MEZZE_SKIP_HANDLER_INVALIDATE=1}
     * makes this a no-op.
     *
     * <p>Installing a handler per iteration costs ~21 000 ps against ~430 for
     * an operation reaching an already-installed one — 50x — and PERF-LOG's
     * reading of that, written without measuring it, is that "it invalidates
     * the chain-stable assumption on every push and pop, so it is paying
     * deoptimisation, not just bookkeeping". Everything else in {@code
     * pushSimple} is four array stores and two counters, so either that reading
     * is right and this call is nearly the whole 21 ns, or it is wrong and the
     * cost is somewhere nobody has looked.
     *
     * <p>THE SWITCH IS UNSOUND ON PURPOSE and must never default on. Skipping
     * invalidation leaves a specialized perform site holding cached dispatch
     * across a handler change — the WRONG HANDLER, not merely a slow one, which
     * is the same soundness hole this method's own memo comment is careful
     * about. It exists to put a number on the ceiling so the real fix (hoisting
     * a loop-invariant install out of the loop, which is a compiler
     * transformation) can be ranked against the work it costs.
     */
    /**
     * `MEZZE_SKIP_HANDLER_INVALIDATE=1` — PROBE ONLY, semantics deliberately
     * broken: a stale cached handler can be used after the chain changed. False
     * in every normal run, written once by {@link #initInvalidationProbe()}.
     *
     * <p>**VOLATILE IS LOAD-BEARING, AND NOT FOR THREAD SAFETY.** It is written
     * once before any guest code runs, so a plain field would be safe enough. It
     * is volatile so the compiler CANNOT FOLD THE BRANCH in
     * `invalidateAssumptions`, and that is worth 1.38x on the handler install.
     * MEASURED on `bench/cases/effectsurface` kernel 5, SVM, three native
     * binaries interleaved twice, tier control steady at 517-525 throughout:
     *
     * <pre>
     *   `static final boolean` (the branch folds) ... 48 490   47 698
     *   the env read cached in the hot path ......... 36 553   36 276
     *   a volatile `false` and nothing else ........ 34 904   34 694
     * </pre>
     *
     * <p>With a foldable constant the branch disappears and this method's whole
     * body INLINES into `pushSimple` and `popSimple`; with an unfoldable one it
     * stays a call and the pair compiles to two small AOT methods rather than
     * two large ones. **So the lever on this row is the SIZE of what inlines
     * into the push/pop pair, not the bookkeeping inside it** — a different
     * answer from every suspect this row has eliminated: not the `ThreadLocal`
     * (21 639 without it), not the `@TruffleBoundary` (removing it is 4.6x
     * worse), not the lookup route (kernel 11 within 1.1% of kernel 5), not the
     * fused tier (gated off on SVM, where kernels 1 and 2 agree).
     *
     * <p>THE ENVIRONMENT IS READ AT CONTEXT CREATION, and both alternatives are
     * worse for reasons that were measured, not guessed. Reading it lazily on
     * first use kept the probe's own bookkeeping in a path taken twice per
     * iteration and cost ~1 600 ps of the win (36 400 against 34 800). Reading
     * it from a `static final` initialiser is how this probe came to be DEAD ON
     * SVM: that runtime initialises classes during the image build and folds
     * what they produce, so the flag froze to whatever the builder's environment
     * said and no runtime variable could move it — which made the decomposition
     * it supports (21 911 against 12 183) a JVM-only result.
     */
    private static volatile boolean SKIP_INVALIDATE = false;

    /** Restores the per-push `noteEffectStateThread()` call, for the A/B. */
    private static final boolean NOTE_THREAD_ALWAYS =
        "1".equals(System.getenv("MEZZE_NOTE_THREAD_ALWAYS"));

    /**
     * Reads the probe's environment variable once. Called from
     * `MezzeLanguage.createContext`, which runs at RUNTIME in a native image —
     * unlike a static initialiser.
     */
    public static void initInvalidationProbe() {
        boolean skip = "1".equals(System.getenv("MEZZE_SKIP_HANDLER_INVALIDATE"));
        if (skip) {
            System.err.println("[handler] MEZZE_SKIP_HANDLER_INVALIDATE=1 — "
                + "assumption invalidation SKIPPED; this is a probe and the "
                + "semantics are broken, a stale handler can be reused");
        }
        SKIP_INVALIDATE = skip;
        SKIP_CHAIN_ASSUMPTION = "1".equals(System.getenv("MEZZE_SKIP_CHAIN_ASSUMPTION"));
        SKIP_EFFECT_ASSUMPTION = "1".equals(System.getenv("MEZZE_SKIP_EFFECT_ASSUMPTION"));
        SKIP_EFFECT_CALL = "1".equals(System.getenv("MEZZE_SKIP_EFFECT_CALL"));
    }

    /**
     * PROBES, for attributing `invalidateAssumptions`' 8 468 ps. Both are
     * VOLATILE and written once at context creation, deliberately: a
     * `static final` read of getenv lets C2 fold the dead branch and compile a
     * DIFFERENT shape per setting, which is what invalidated an earlier attempt
     * at this same attribution — it measured inlining, not the parts. A volatile
     * read keeps ONE compiled shape across both settings, which is why
     * `SKIP_INVALIDATE`'s own number held.
     *
     * <p>Both break semantics when set: a stale handler can be reused. Probes
     * only.
     */
    private static volatile boolean SKIP_CHAIN_ASSUMPTION = false;
    private static volatile boolean SKIP_EFFECT_ASSUMPTION = false;
    /**
     * Splits the 7 981 ps the effect branch costs into "resolving `ea`" and
     * "calling `invalidate()` on it": this one DOES the memo lookup and skips
     * only the call.
     */
    private static volatile boolean SKIP_EFFECT_CALL = false;

    private static void invalidateAssumptions(
            EffectState s, com.mezze.language.typedast.Hash effectHash) {
        invalidateAssumptions(s, effectHash, NOT_CHECKED);
    }

    /** {@link #invalidateAssumptions(EffectState, com.mezze.language.typedast.Hash, Object)}: no resolution given. */
    private static final Object NOT_CHECKED = new Object();
    /** The pop's resolution is computed lazily, only when the assumption could be kept. */
    private static final Object AFTER_POP = new Object();

    /**
     * The handler {@code effectHash} resolves to on this thread's pushed stack, for the push / pop check —
     * NOT {@link #peekHandlerForEffect}: no memo write, and the Hash compared by IDENTITY first (one push site
     * hands the same Hash object every time; `equals` on a match is a 128-char String compare). A task chain
     * below the stack is not consulted: then the answer is CONFLICT-like, and the caller invalidates.
     */
    private static Object resolveOnStack(EffectState s, com.mezze.language.typedast.Hash effectHash) {
        for (int i = s.depth - 1; i >= 0; i--) {
            com.mezze.language.typedast.Hash eh = s.effectHashes[i];
            if (eh == effectHash || (eh != null && eh.equals(effectHash))) return s.handlers[i];
        }
        return s.taskChain != null ? NOT_CHECKED : null;
    }

    /**
     * {@code resolution}: the hot push / pop, called AFTER the chain changed — the push passes the handler it
     * pushed (now the innermost, so the effect resolves to it), the pop {@link #AFTER_POP}. The per-effect assumption
     * is kept when the effect still resolves to the handler it was handed out for, or to none — see
     * StabilityAssumption#bound. Every other caller invalidates unconditionally, as before.
     */
    private static void invalidateAssumptions(
            EffectState s, com.mezze.language.typedast.Hash effectHash, Object resolution) {
        if (SKIP_INVALIDATE) return;
        // Thread detection runs ONCE per thread, not once per push: a second
        // thread touching effect state must invalidate SINGLE_THREADED_EFFECTS,
        // but `EffectState` is per-thread, so re-noting the same thread cannot
        // change the answer. `MEZZE_NOTE_THREAD_ALWAYS=1` restores the per-push
        // call for measurement.
        if (!s.threadNoted || NOTE_THREAD_ALWAYS) {
            noteEffectStateThread();
            s.threadNoted = true;
        }
        if (!SKIP_CHAIN_ASSUMPTION) HANDLER_CHAIN_STABLE.invalidate();
        if (SKIP_EFFECT_ASSUMPTION) return;
        if (effectHash == null) return;
        StabilityAssumption ea;
        if (effectHash == s.lastAssumptionHash) {
            ea = s.lastAssumption;
        } else {
            ea = EFFECT_ASSUMPTIONS.get(effectHash);
            // ONLY A NON-NULL RESULT MAY BE MEMOISED, and this is a soundness
            // condition rather than a tuning choice. An effect has no entry
            // until a perform site for it specializes — the assumptions are
            // created lazily by `@Cached("getEffectStableAssumption(...)")` —
            // so a push that happens first legitimately looks up null. Caching
            // that null would make every later push for the same effect take
            // the memo and skip invalidating the assumption created in the
            // meantime, leaving a perform node holding cached dispatch across
            // a handler change: the WRONG HANDLER, not merely a slow one.
            //
            // A non-null entry can never go stale: `getOrCreateEffectAssumption`
            // only ever computeIfAbsent's, nothing removes or replaces an
            // entry, and `resetStabilityForTests` resets the object in place.
            // So once armed, the memo is valid for the life of the process.
            if (ea != null) {
                s.lastAssumptionHash = effectHash;
                s.lastAssumption = ea;
            }
        }
        if (ea != null && !SKIP_EFFECT_CALL) {
            if (resolution != NOT_CHECKED && ea.mayBeBound()) {
                Object r = resolution == AFTER_POP ? resolveOnStack(s, effectHash) : resolution;
                if (r != NOT_CHECKED && ea.unchangedBy(r)) return;
            }
            ea.invalidate();
        }
    }

    // ----------------------------------------------------------------
    // Merged push/pop — handler chain + D8 handle in one flat array.
    //
    // Two variants: simple (no scope hooks — the common case for 13 of
    // 19 stdlib effects) and scoped (with initialize_scope/finalize_scope).
    // The simple path does NO scope work — zero overhead from scope hooks.
    // ----------------------------------------------------------------

    /**
     * Simple push (non-scoped effects): handler + effectHash only.
     * No scope hook check, no scope allocation. Used by BDSL
     * PushHandlerChainSimple @Operation.
     */
    @TruffleBoundary
    public static void pushSimple(
            MezzeRecord handler,
            com.mezze.language.typedast.Hash effectHash) {
        EffectState s = state();
        int d = s.depth;
        if (d >= s.handlers.length) s.grow();
        s.handlers[d] = handler;
        s.effectHashes[d] = effectHash;
        s.caught[d] = true;
        // scopes[d] and prevScopes[d] stay null — no scope hooks.
        s.depth = d + 1;
        s.generation++;
        s.bdslHandleDepth++;
        invalidateAssumptions(s, effectHash, handler);
    }

    /**
     * Simple pop (non-scoped effects): just decrement depth and null
     * the slot. No scope cleanup, no return value. Used by BDSL
     * PopHandlerChainSimple @Operation.
     */
    /** The innermost handler record on this thread's chain, or null. The perform
     *  boundary reads its performer's `drive` from it. */
    @TruffleBoundary
    /** Every handler in effect on THIS thread, innermost first: the pushed stack, then the task
     *  chain installed under it (a Loom task's or a carrier's). For a foreign thread looking for
     *  the cont-capable boundary it is running under. */
    public static MezzeRecord[] currentHandlersInnermostFirst() {
        EffectState s = state();
        int n = s.depth + (s.taskChain != null ? s.taskChain.length : 0);
        MezzeRecord[] out = new MezzeRecord[n];
        int k = 0;
        for (int i = s.depth - 1; i >= 0; i--) out[k++] = s.handlers[i];
        if (s.taskChain != null) for (HandlerChainEntry e : s.taskChain) out[k++] = e.handler();
        return out;
    }

    /** The innermost installed handler of [effectHash] on this thread's own stack, or null. */
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    public static MezzeRecord innermostHandlerOf(com.mezze.language.typedast.Hash effectHash) {
        EffectState s = state();
        for (int i = s.depth - 1; i >= 0; i--) if (effectHash.equals(s.effectHashes[i])) return s.handlers[i];
        return null;
    }

    /** The fiber running here, stepped in place, must move to a carrier before a pinning call.
     *  A boundary: the thread-local read is blocklisted for runtime compilation (native image). */
    @TruffleBoundary
    public static boolean mustMigrate() {
        EffectState s = state();
        return s.inlineFiber && s.pins == 0;
    }

    public static MezzeRecord topHandler() {
        EffectState s = state();
        return s.depth == 0 ? null : s.handlers[s.depth - 1];
    }

    @TruffleBoundary
    public static void popSimple() {
        EffectState s = state();
        int d = s.depth - 1;
        com.mezze.language.typedast.Hash effectHash = s.effectHashes[d];
        s.handlers[d] = null;
        s.effectHashes[d] = null;
        s.depth = d;
        s.generation++;
        s.bdslHandleDepth--;
        invalidateAssumptions(s, effectHash, AFTER_POP);
    }

    /**
     * Scoped push: handler + effectHash + scope hooks. Stores scope
     * and prevScope for the paired popScoped() to run finalize_scope.
     * Used by BDSL PushHandlerChainScoped @Operation.
     */
    @TruffleBoundary
    public static void pushScoped(
            MezzeRecord handler,
            com.mezze.language.typedast.Hash effectHash,
            Object scope, Object prevScope) {
        EffectState s = state();
        int d = s.depth;
        if (d >= s.handlers.length) s.grow();
        s.handlers[d] = handler;
        s.effectHashes[d] = effectHash;
        s.scopes[d] = scope;
        s.prevScopes[d] = prevScope;
        s.caught[d] = true;
        s.depth = d + 1;
        s.generation++;
        s.bdslHandleDepth++;
        // As pushSimple (2026-12-22): a scoped handler re-installed per use — `OptimisticSTM` per `atomically`,
        // the same constant record each time — invalidated unconditionally and churned every perform site
        // of its effect. Its SCOPE value differs per install, but dispatch caches the handler record, never the
        // scope (operations read it through lookupScopeVar at run time), so the same rule holds.
        invalidateAssumptions(s, effectHash, handler);
    }

    /**
     * Result of {@link #popScoped()} — carries the handler record, scope
     * value, and previous scope that PopHandlerChainScoped needs.
     * Only allocated for scoped effects (6 of 19 stdlib effects).
     *
     * <p>Fields are mutable so the per-thread instance on EffectState can
     * be reused across pops. Safe because BDSL PopHandlerChainScoped
     * reads the fields immediately in the same @TruffleBoundary turn.
     */
    public static final class ScopedPopResult {
        public MezzeRecord handler;
        public Object scope;
        public Object prevScope;
        ScopedPopResult() {} // Per-thread reuse
        ScopedPopResult(MezzeRecord handler, Object scope, Object prevScope) {
            this.handler = handler;
            this.scope = scope;
            this.prevScope = prevScope;
        }
    }

    /**
     * Scoped pop: returns handler + scope data for finalize_scope
     * invocation. Used by BDSL PopHandlerChainScoped @Operation.
     * Returns the per-thread reusable ScopedPopResult — callers must
     * read fields before the next popScoped call.
     */
    @TruffleBoundary
    public static ScopedPopResult popScoped() {
        EffectState s = state();
        int d = s.depth - 1;
        com.mezze.language.typedast.Hash effectHash = s.effectHashes[d];
        ScopedPopResult result = s.reusablePopResult;
        result.handler = s.handlers[d];
        result.scope = s.scopes[d];
        result.prevScope = s.prevScopes[d];
        s.handlers[d] = null;
        s.effectHashes[d] = null;
        s.scopes[d] = null;
        s.prevScopes[d] = null;
        s.depth = d;
        s.generation++;
        s.bdslHandleDepth--;
        invalidateAssumptions(s, effectHash, AFTER_POP);
        return result;
    }

    // ----------------------------------------------------------------
    // Chain-only push/pop — for non-BDSL callers (MezzeSuspend.force,
    // installHandlerChainEntries, tests, YieldDispatchTest).
    // Does NOT increment bdslHandleDepth because there is no BDSL
    // Handle catch boundary on these call paths.
    // ----------------------------------------------------------------

    @TruffleBoundary
    public static void pushHandlerOnChain(
            MezzeRecord handler,
            com.mezze.language.typedast.Hash effectHash) {
        pushChainOnly(handler, effectHash);
        // Its one caller, a forced suspend, catches the aborts of what it pushes.
        EffectState s = state();
        s.caught[s.depth - 1] = true;
    }

    @TruffleBoundary
    public static void popHandlerOffChain() {
        popChainOnly();
    }

    /** Push handler on chain WITHOUT marking a BDSL Handle boundary. */
    private static void pushChainOnly(
            MezzeRecord handler,
            com.mezze.language.typedast.Hash effectHash) {
        EffectState s = state();
        int d = s.depth;
        if (d >= s.handlers.length) s.grow();
        s.handlers[d] = handler;
        s.effectHashes[d] = effectHash;
        s.caught[d] = false;
        s.depth = d + 1;
        s.generation++;
        invalidateAssumptions(effectHash);
    }

    /** Pop handler from chain WITHOUT decrementing bdslHandleDepth. */
    private static void popChainOnly() {
        EffectState s = state();
        int d = s.depth - 1;
        com.mezze.language.typedast.Hash effectHash = s.effectHashes[d];
        s.handlers[d] = null;
        s.effectHashes[d] = null;
        s.depth = d;
        s.generation++;
        invalidateAssumptions(effectHash);
    }

    @TruffleBoundary
    public static int handlerChainDepth() {
        return state().depth;
    }

    // ----------------------------------------------------------------
    // Combined push/pop — backwards compat for any callers that used
    // the old pushHandlerAndEnterHandle / popHandlerAndExitHandle API.
    // Now simply delegates to pushScoped/popScoped (or pushSimple for
    // the non-scoped case).
    // ----------------------------------------------------------------

    /**
     * Combined push (legacy API — used by legacy PushHandlerChain).
     * Delegates to pushScoped or pushSimple. Both increment bdslHandleDepth.
     */
    @TruffleBoundary
    public static void pushHandlerAndEnterHandle(
            MezzeRecord handler,
            com.mezze.language.typedast.Hash effectHash,
            Object scope, Object prevScope) {
        if (scope != null || prevScope != null) {
            pushScoped(handler, effectHash, scope, prevScope);
        } else {
            pushSimple(handler, effectHash);
        }
    }

    /**
     * Legacy PopResult — kept for any callers using the old API.
     */
    public static final class PopResult {
        public final MezzeRecord handler;
        public final BdslHandleFrame scopeFrame;
        PopResult(MezzeRecord handler, BdslHandleFrame scopeFrame) {
            this.handler = handler;
            this.scopeFrame = scopeFrame;
        }
    }

    /** Per-Handle scope-hook frame. Kept as legacy type for PopResult. */
    public static final class BdslHandleFrame {
        public final Object scope;
        public final Object prevScope;
        public BdslHandleFrame(Object scope, Object prevScope) {
            this.scope = scope;
            this.prevScope = prevScope;
        }
    }

    /**
     * Combined pop (legacy API). Translates to new stack format.
     */
    @TruffleBoundary
    public static PopResult popHandlerAndExitHandle() {
        EffectState s = state();
        int d = s.depth - 1;
        MezzeRecord handler = s.handlers[d];
        com.mezze.language.typedast.Hash effectHash = s.effectHashes[d];
        Object scope = s.scopes[d];
        Object prevScope = s.prevScopes[d];
        s.handlers[d] = null;
        s.effectHashes[d] = null;
        s.scopes[d] = null;
        s.prevScopes[d] = null;
        s.depth = d;
        s.generation++;
        s.bdslHandleDepth--;
        invalidateAssumptions(effectHash);
        BdslHandleFrame frame = (scope != null || prevScope != null)
            ? new BdslHandleFrame(scope, prevScope) : null;
        return new PopResult(handler, frame);
    }

    /**
     * Whether the current thread is inside a BDSL Handle boundary
     * (i.e. a TryCatchOtherwise catch site exists on the call stack
     * that will catch AbortPerformException). Distinguished from chain
     * entries installed via installHandlerChainEntries on spawned tasks
     * which have no catch site.
     */
    @TruffleBoundary
    public static boolean insideBdslHandle() {
        return state().bdslHandleDepth > 0;
    }

    /**
     * An abort thrown out of the operation {@code opName} of the handler for {@code effectHash}, at the
     * operation's call: what the call throws on.
     *
     * <p>The abort ends the `perform` block that installed that handler — the block whose slot the call
     * found — and no other: blocks between the call and that one are passed ({@link #ownsAbort}). The
     * first call the abort passes is the aborting operation's own, so that call names the owner.
     *
     * <p>With no block on this thread to end — none at all, or a handler the task inherited — the
     * operation is handed to whoever runs the task, as before.
     */
    @TruffleBoundary
    public static RuntimeException routeAbort(
            com.mezze.interpreter.nodes.builtin.EffectHandlerDriver.AbortPerformException abort,
            com.mezze.language.typedast.Hash effectHash, String opName, Object args) {
        EffectState s = state();
        if (s.bdslHandleDepth > 0) {
            if (abort.owner != com.mezze.interpreter.nodes.builtin.EffectHandlerDriver.AbortPerformException.UNOWNED) return abort;
            int floor = s.taskChain != null ? s.taskChainBaseDepth : 0;
            int slot = -1;
            if (effectHash != null) {
                for (int i = s.depth - 1; i >= floor; i--) {
                    com.mezze.language.typedast.Hash eh = s.effectHashes[i];
                    if (eh != null && eh.equals(effectHash)) { slot = i; break; }
                }
            }
            // A handler found nowhere on the stack was reached some other way: the nearest block takes it, as it always did.
            if (slot < 0) {
                boolean inherited = false;
                if (effectHash != null && s.taskChain != null) {
                    for (HandlerChainEntry e : s.taskChain) {
                        if (e.effectHash() != null && e.effectHash().equals(effectHash)) { inherited = true; break; }
                    }
                }
                if (!inherited) return abort;
            } else if (s.caught[slot]) {
                abort.owner = slot;
                return abort;
            }
        }
        return new com.mezze.interpreter.nodes.builtin.EffectHandlerDriver.TaskUnhandledOpException(
            new OpCall(opName, args, effectHash));
    }

    /**
     * Whether the `perform` block that has just popped its slot is the one {@code abort} ends: the
     * chain is back at the depth the block pushed at, which is the owner's slot.
     */
    @TruffleBoundary
    /**
     * The sentinel twin of {@link #ownsAbort}, same rule and same timing: called
     * AFTER this boundary has popped its slot, so `depth` is this boundary's.
     */
    public static boolean ownsAbortSignal(AbortSignal signal) {
        return signal.owner == AbortSignal.UNOWNED
            || signal.owner == state().depth;
    }

    public static boolean ownsAbort(com.mezze.interpreter.nodes.builtin.EffectHandlerDriver.AbortPerformException abort) {
        return abort.owner == com.mezze.interpreter.nodes.builtin.EffectHandlerDriver.AbortPerformException.UNOWNED
            || abort.owner == state().depth;
    }

    // ----------------------------------------------------------------
    // Scope variable — direct field on EffectState (replaces the old
    // ConcurrentHashMap<String,Object> on MezzeContext). Only one key
    // ("scope") was ever used; a plain field is zero-cost.
    // ----------------------------------------------------------------

    /**
     * Install a new scope value, returning the previous one so the
     * caller can restore it on pop. Called by PushHandlerChainScoped
     * and EffectHandlerDriver.installScope.
     */
    @TruffleBoundary
    public static Object installScopeVar(Object scope) {
        if (scope == null) return null;
        EffectState s = state();
        Object prev = s.currentScope;
        s.currentScope = scope;
        return prev;
    }

    /**
     * Restore a previous scope value. Called by PopHandlerChainScoped
     * and EffectHandlerDriver.restoreScope.
     */
    @TruffleBoundary
    public static void restoreScopeVar(Object prev) {
        state().currentScope = prev;
    }

    /**
     * Read the current scope value. Called by EffectBindingNode(SCOPE)
     * during op dispatch.
     */
    @TruffleBoundary
    public static Object lookupScopeVar() {
        return state().currentScope;
    }

    // ----------------------------------------------------------------
    // Chain lookup, truncation, snapshot, install.
    // ----------------------------------------------------------------

    /**
     * Allocation-free lookup of the innermost handler whose effect-hash
     * matches {@code effectHash}, or {@code null} if none in scope.
     */
    @TruffleBoundary
    public static MezzeRecord peekHandlerForEffect(
            com.mezze.language.typedast.Hash effectHash) {
        EffectState s = state();
        // The memo, and why the scan below is worth skipping: `Hash.equals`
        // fast-rejects on a precomputed int, but on a MATCH — the case this
        // method's hot caller always takes — it falls through to a 128-char
        // String.equals. See EffectState.memoHash for the key's soundness.
        if (effectHash == s.memoHash
                && s.depth == s.memoDepth
                && s.generation == s.memoGeneration
                && s.taskChain == s.memoTaskChain) {
            if (++s.memoHits == RECOVERY_HITS) noteStableRun(effectHash);
            return s.memoHandler;
        }
        MezzeRecord found = null;
        // Walk from top of stack (innermost handler) outward — down to where the
        // running task's chain was installed (Phase B), then through that chain.
        int floor = s.taskChain != null ? s.taskChainBaseDepth : 0;
        for (int i = s.depth - 1; i >= floor; i--) {
            com.mezze.language.typedast.Hash eh = s.effectHashes[i];
            if (eh != null && eh.equals(effectHash)) {
                found = s.handlers[i];
                break;
            }
        }
        if (found == null && s.taskChain != null) {
            for (HandlerChainEntry e : s.taskChain) {          // innermost first
                if (e.effectHash() != null && e.effectHash().equals(effectHash)) { found = e.handler(); break; }
            }
        }
        s.memoHash = effectHash;
        s.memoDepth = s.depth;
        s.memoGeneration = s.generation;
        s.memoTaskChain = s.taskChain;
        s.memoHandler = found;
        s.memoHits = 0;
        return found;
    }

    @TruffleBoundary
    public static MezzeRecord peekTopHandlerRecord() {
        EffectState s = state();
        if (s.depth == 0) return null;
        return s.handlers[s.depth - 1];
    }

    @TruffleBoundary
    public static void truncateHandlerChainTo(int depth) {
        EffectState s = state();
        if (s.depth > depth) s.generation++;
        while (s.depth > depth) {
            int d = s.depth - 1;
            s.handlers[d] = null;
            s.effectHashes[d] = null;
            s.scopes[d] = null;
            s.prevScopes[d] = null;
            s.depth = d;
        }
    }

    private static final HandlerChainEntry[] EMPTY_ENTRY_CHAIN = new HandlerChainEntry[0];

    @TruffleBoundary
    public static HandlerChainEntry[] snapshotHandlerChainEntries() {
        EffectState s = state();
        if (s.taskChain != null) {
            // Phase B: the EFFECTIVE chain — what this task pushed since it started,
            // innermost first, then the chain it was spawned under.
            int above = s.depth - s.taskChainBaseDepth;
            if (above == 0) return s.taskChain;        // BUG 77: a task that pushed nothing shares its chain (no copy per spawn)
            HandlerChainEntry[] snapshot = new HandlerChainEntry[above + s.taskChain.length];
            for (int i = 0; i < above; i++) {
                snapshot[i] = new HandlerChainEntry(s.handlers[s.depth - 1 - i], s.effectHashes[s.depth - 1 - i]);
            }
            System.arraycopy(s.taskChain, 0, snapshot, above, s.taskChain.length);
            return snapshot;
        }
        int size = s.depth;
        if (size == 0) return EMPTY_ENTRY_CHAIN;
        if (s.cachedSnapshot != null && s.cachedSnapshotDepth == size && s.cachedSnapshotGen == s.generation) {
            return s.cachedSnapshot;
        }
        HandlerChainEntry[] snapshot = new HandlerChainEntry[size];
        for (int i = 0; i < size; i++) {
            snapshot[i] = new HandlerChainEntry(
                s.handlers[size - 1 - i], s.effectHashes[size - 1 - i]);
        }
        s.cachedSnapshot = snapshot;
        s.cachedSnapshotDepth = size;
        s.cachedSnapshotGen = s.generation;
        return snapshot;
    }

    /**
     * Phase B: make {@code chain} the running TASK's chain on this thread; returns what
     * to hand to {@link #restoreTaskChain}. Dispatch caches that assumed one thread and
     * no acquired chains fall back to re-resolving (the guarded tier) the first time any
     * task chain is installed — a program without tasks never pays this.
     */
    /** The design's rule, read at runtime: the capability tax is paid only where a handler
     *  that mentions `cont` is active — i.e. inside a cont-capable perform boundary. */


    /** {@link #installTaskChain(HandlerChainEntry[])} on a known state: no thread-local read. */
    static Object[] installTaskChain(EffectState s, HandlerChainEntry[] chain) {
        Object[] prev = new Object[]{s.taskChain, s.taskChainBaseDepth, s};
        s.taskChain = chain;
        s.taskChainBaseDepth = s.depth;
        if (SINGLE_THREADED_EFFECTS.isValid()) SINGLE_THREADED_EFFECTS.invalidate();
        return prev;
    }
    static Object installScopeVar(EffectState s, Object scope) {
        if (scope == null) return null;
        Object prev = s.currentScope;
        s.currentScope = scope;
        return prev;
    }
    static void restoreScopeVar(EffectState s, Object prev) { s.currentScope = prev; }
    static HandlerChainEntry[] installedTaskChain(EffectState s) { return s.taskChain; }

    public static Object[] installTaskChain(HandlerChainEntry[] chain) {
        EffectState s = state();
        Object[] prev = new Object[]{s.taskChain, s.taskChainBaseDepth, s};   // [2]: the state, so restore skips the thread-local read
        s.taskChain = chain;
        s.taskChainBaseDepth = s.depth;
        // BUG 77: no generation bump. The one-entry memo compares the task chain's IDENTITY
        // (memoTaskChain) and the snapshot cache is not consulted while a task chain is
        // installed; bumping here made every perform after every task switch rescan the chain.
        if (SINGLE_THREADED_EFFECTS.isValid()) SINGLE_THREADED_EFFECTS.invalidate();
        return prev;
    }

    /**
     * A task SUSPENDING (BDSL, holding no thread): the handlers it pushed itself since it started —
     * the slots above its chain's floor, from `perform … in` blocks it is inside — leave this thread
     * with it. Left behind they would be another task's handlers on this thread, and missing on the
     * thread it resumes on. Returns what {@link #reattachTaskPushes} puts back, or null for none.
     */
    /** A suspended task's ONE push (the common case: the performer whose op body suspended), kept
     *  as fields — the general path copies five arrays on every suspend and back on every resume,
     *  ~14% of a CoopAsync yield on SVM. */
    private static final class OnePush {
        final MezzeRecord handler; final com.mezze.language.typedast.Hash effectHash;
        final Object scope, prevScope, currentScope; final boolean caught;
        OnePush(MezzeRecord h, com.mezze.language.typedast.Hash e, Object sc, Object psc, boolean c, Object cur) {
            handler = h; effectHash = e; scope = sc; prevScope = psc; caught = c; currentScope = cur;
        }
    }

    static Object detachTaskPushes(EffectState s) {
        int base = s.taskChain != null ? s.taskChainBaseDepth : 0;
        int n = s.depth - base;
        if (n <= 0) return null;
        if (n == 1) {
            OnePush one = new OnePush(s.handlers[base], s.effectHashes[base], s.scopes[base], s.prevScopes[base], s.caught[base], s.currentScope);
            if (one.caught) s.bdslHandleDepth--;
            s.handlers[base] = null; s.effectHashes[base] = null; s.scopes[base] = null; s.prevScopes[base] = null; s.caught[base] = false;
            s.depth = base;
            s.generation++;
            return one;
        }
        MezzeRecord[] h = java.util.Arrays.copyOfRange(s.handlers, base, s.depth);
        com.mezze.language.typedast.Hash[] e = java.util.Arrays.copyOfRange(s.effectHashes, base, s.depth);
        Object[] sc = java.util.Arrays.copyOfRange(s.scopes, base, s.depth);
        Object[] psc = java.util.Arrays.copyOfRange(s.prevScopes, base, s.depth);
        boolean[] c = java.util.Arrays.copyOfRange(s.caught, base, s.depth);
        int handles = 0;
        for (int i = base; i < s.depth; i++) {
            if (s.caught[i]) handles++;
            s.handlers[i] = null; s.effectHashes[i] = null; s.scopes[i] = null; s.prevScopes[i] = null; s.caught[i] = false;
        }
        s.depth = base;
        s.bdslHandleDepth -= handles;
        s.generation++;
        return new Object[]{h, e, sc, psc, c, handles, s.currentScope};
    }

    /** The task RESUMING: its own pushes back on this thread, above its chain's floor. */
    static void reattachTaskPushes(EffectState s, Object pushes) {
        if (pushes instanceof OnePush one) {
            if (s.depth + 1 > s.handlers.length) s.grow();
            int d = s.depth;
            s.handlers[d] = one.handler; s.effectHashes[d] = one.effectHash; s.scopes[d] = one.scope;
            s.prevScopes[d] = one.prevScope; s.caught[d] = one.caught;
            s.depth = d + 1;
            if (one.caught) s.bdslHandleDepth++;
            s.currentScope = one.currentScope;
            s.generation++;
            if (one.effectHash != null) invalidateAssumptions(s, one.effectHash);
            return;
        }
        Object[] saved = (Object[]) pushes;
        MezzeRecord[] h = (MezzeRecord[]) saved[0];
        com.mezze.language.typedast.Hash[] e = (com.mezze.language.typedast.Hash[]) saved[1];
        int n = h.length;
        while (s.depth + n > s.handlers.length) s.grow();
        System.arraycopy(h, 0, s.handlers, s.depth, n);
        System.arraycopy(e, 0, s.effectHashes, s.depth, n);
        System.arraycopy((Object[]) saved[2], 0, s.scopes, s.depth, n);
        System.arraycopy((Object[]) saved[3], 0, s.prevScopes, s.depth, n);
        System.arraycopy((boolean[]) saved[4], 0, s.caught, s.depth, n);
        s.depth += n;
        s.bdslHandleDepth += (Integer) saved[5];
        s.currentScope = saved[6];
        s.generation++;
        for (com.mezze.language.typedast.Hash eh : e) if (eh != null) invalidateAssumptions(s, eh);
    }

    @TruffleBoundary
    public static void restoreTaskChain(Object[] prev) {
        EffectState s = (EffectState) prev[2];
        s.taskChain = (HandlerChainEntry[]) prev[0];
        s.taskChainBaseDepth = (Integer) prev[1];
    }

    @TruffleBoundary
    public static void installHandlerChainEntries(HandlerChainEntry[] chain) {
        if (chain.length == 0) return;
        // A spawned thread acquiring handlers is the one event the per-effect
        // assumptions cannot see (below: they are deliberately not
        // invalidated here) and the exact event that makes a shared node's
        // cached handler ambiguous. Note it before installing.
        noteEffectStateThread();
        EffectState s = state();
        // Ensure capacity for all entries at once.
        while (s.depth + chain.length > s.handlers.length) s.grow();
        // Bulk install: outermost first (chain is innermost-first, iterate
        // backwards). Inlined from pushChainOnly to avoid per-entry
        // generation++ and invalidateAssumptions — these are inherited
        // chain entries from the parent thread, NOT new handler registrations,
        // so they change no OTHER thread's chain and the per-effect
        // assumptions need not fall. No bdslHandleDepth increment since there
        // is no BDSL Handle catch boundary on this call path.
        //
        // What this used to claim — that compiled dispatch on other threads
        // therefore stays valid — was false, and was the bug: dispatch caches
        // live on nodes SHARED between threads, so a second thread acquiring
        // handlers here is exactly what makes a cached handler ambiguous.
        // Hence the noteEffectStateThread() above; the per-effect assumptions
        // still legitimately survive.
        for (int i = chain.length - 1; i >= 0; i--) {
            int d = s.depth;
            s.handlers[d] = chain[i].handler();
            s.effectHashes[d] = chain[i].effectHash();
            s.caught[d] = false;
            s.depth = d + 1;
        }
        // Single generation bump for snapshot cache invalidation.
        s.generation++;
    }

    @TruffleBoundary
    public static void clearHandlerChain() {
        EffectState s = state();
        for (int i = 0; i < s.depth; i++) {
            s.handlers[i] = null;
            s.effectHashes[i] = null;
            s.scopes[i] = null;
            s.prevScopes[i] = null;
        }
        s.depth = 0;
        s.bdslHandleDepth = 0;
        s.currentScope = null;
    }

    @TruffleBoundary
    public static void popHandlerChain(int count) {
        if (count <= 0) return;
        EffectState s = state();
        for (int i = 0; i < count && s.depth > 0; i++) {
            int d = s.depth - 1;
            s.handlers[d] = null;
            s.effectHashes[d] = null;
            s.scopes[d] = null;
            s.prevScopes[d] = null;
            s.depth = d;
        }
    }

    public static void runWithHandlerChain(HandlerChainEntry[] chain, Runnable body) {
        runWithHandlerChain(chain, null, body);
    }

    /**
     * Install handler chain and optional scope for the duration of {@code body}.
     * The scope is set before the body runs and restored after.
     */
    public static void runWithHandlerChain(HandlerChainEntry[] chain, Object scope, Runnable body) {
        if (chain.length == 0 && scope == null) {
            body.run();
            return;
        }
        EffectState s = state();
        Object prevScope = s.currentScope;
        if (scope != null) s.currentScope = scope;
        if (chain.length > 0) installHandlerChainEntries(chain);
        try {
            body.run();
        } finally {
            if (chain.length > 0) popHandlerChain(chain.length);
            s.currentScope = prevScope;
        }
    }

    private HandlerChainRegistry() {}

    // ----------------------------------------------------------------
    // Dispatch-only fiber pool.
    // ----------------------------------------------------------------

    @TruffleBoundary
    public static HandlerChainRegistry acquireDispatchOnly() {
        EffectState s = state();
        HandlerChainRegistry cached = s.dispatchPool;
        if (cached != null) {
            s.dispatchPool = null;
            return cached;
        }
        return new HandlerChainRegistry();
    }

    @TruffleBoundary
    public static void releaseDispatchOnly(HandlerChainRegistry fiber) {
        if (fiber.effectHandleDepth != 0) {
            return;
        }
        state().dispatchPool = fiber;
    }

    @TruffleBoundary
    public static HandlerChainRegistry createDispatchOnly() {
        return acquireDispatchOnly();
    }

    public long getId() { return id; }

    // ----------------------------------------------------------------
    // Per-op-invocation effect-handler control-flow handles.
    // ----------------------------------------------------------------

    public void pushEffectHandles(Object resume, Object abort) {
        int needed = (effectHandleDepth + 1) * 2;
        if (needed > effectHandleStack.length) {
            Object[] grown = new Object[effectHandleStack.length * 2];
            System.arraycopy(effectHandleStack, 0, grown, 0, effectHandleStack.length);
            effectHandleStack = grown;
        }
        effectHandleStack[effectHandleDepth * 2] = resume;
        effectHandleStack[effectHandleDepth * 2 + 1] = abort;
        effectHandleDepth++;
    }

    public void popEffectHandles() {
        if (effectHandleDepth == 0) {
            throw new IllegalStateException(
                "HandlerChainRegistry@" + id + ": effect-handle stack underflow");
        }
        effectHandleDepth--;
        effectHandleStack[effectHandleDepth * 2] = null;
        effectHandleStack[effectHandleDepth * 2 + 1] = null;
    }

    public Object currentResume() {
        if (effectHandleDepth == 0) return null;
        return effectHandleStack[(effectHandleDepth - 1) * 2];
    }

    public Object currentAbort() {
        if (effectHandleDepth == 0) return null;
        return effectHandleStack[(effectHandleDepth - 1) * 2 + 1];
    }

    @Override
    public String toString() {
        return "HandlerChainRegistry@" + id + "[dispatch]";
    }
}
