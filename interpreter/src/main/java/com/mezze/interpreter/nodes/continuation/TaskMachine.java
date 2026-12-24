package com.mezze.interpreter.nodes.continuation;

import com.mezze.interpreter.nodes.builtin.effects.AsyncNatives;
import com.mezze.interpreter.nodes.builtin.effects.AsyncNatives.MezzePromise;
import com.mezze.interpreter.values.MezzeFunction;
import com.mezze.interpreter.values.MezzeGuestException;
import com.mezze.interpreter.values.MezzeRecord;
import com.mezze.interpreter.values.MezzeVariant;
import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.TruffleLanguage.Env;
import com.oracle.truffle.api.interop.TruffleObject;
import com.oracle.truffle.api.nodes.IndirectCallNode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.concurrent.locks.LockSupport;

/**
 * The cooperative task machine: one per {@code MezzeContext}, driving the tasks of every
 * cont-capable {@code perform} (a {@link Boundary}) — the body task and the tasks spawned
 * under it.
 *
 * <h2>A suspended task is a parked carrier</h2>
 *
 * Each task runs on its own CARRIER, a plain virtual thread that enters the context itself
 * (see {@link Carrier}: not {@code Env.newTruffleThreadBuilder}, whose per-thread check walks
 * every live thread). Exactly one carrier runs at a time: the DRIVER (the
 * thread that entered the perform) hands a task the baton, parks until the task hands it
 * back — because it parked ({@code cont.park}) or finished — and then picks the next
 * runnable task. {@code cont.park} is therefore a plain blocking call on the carrier, with
 * no continuation capture: a park inside a comparator, inside a Java callback, inside a
 * polyglot frame or anywhere else just blocks that carrier, and the machine keeps running
 * the others. Nothing has to propagate, so nothing can fail to propagate, and the natives
 * run their ordinary loops. Sequential semantics are kept — no two tasks ever run at once
 * — so a scheduler written in Mezze stays deterministic.
 *
 * <p>The earlier design suspended tasks as chains of Bytecode-DSL continuations. It worked,
 * and it hit a floor: boxing elimination and continuation frames disagree about long slots,
 * so the interpreter's compiled helpers were thrown away on every slow path and a park cost
 * 386 ns against 98 with boxing elimination compiled out — and boxing elimination is a 3.8x
 * win on loops that must stay. A baton handoff between virtual threads costs ~0.3 us and has
 * none of those interactions. The Mezze-level design is unchanged: {@code cont.park},
 * performers written in Mezze, {@code drive}, deadlines, cancellation, teardown.
 *
 * <p>Carriers are pooled: a finished task's carrier waits for its next assignment, so a
 * spawn after warm-up does not create a thread. The pool is drained when the context is
 * disposed ({@link #shutdown}).
 */
public final class TaskMachine {

    static final int RUNNABLE = 0, RUNNING = 1, PARKED = 2, DONE = 3, FAILED = 4;
    private static final int TURN_DRIVER = 0, TURN_TASK = 1;
    /**
     * A baton handoff between two virtual threads through park/unpark costs ~400 ns on its own
     * and, measured (JFR on contloop k2), spends 45% of the kernel in ForkJoinPool deactivating
     * and re-signalling workers. A handoff that completes within a few microseconds is caught
     * by SPINNING on the turn flag first — both carriers stay mounted, no scheduler is involved,
     * and the cost is one cache-line transfer. The bound keeps a long wait (I/O) cheap: at most
     * SPIN_NANOS of CPU, then a real park. On one scheduler worker a spin would only delay the
     * other side, so it is off there.
     */
    // Not a static final: `com.mezze.interpreter` is initialised at native-image BUILD time, and
    // this must see the machine the binary RUNS on (its scheduler workers), not the build host.
    private final long spinNanos = spinNanos();
    private static long spinNanos() {
        String env = System.getenv("MEZZE_COOP_SPIN_NANOS");
        if (env != null) return Long.parseLong(env);
        String p = System.getProperty("jdk.virtualThreadScheduler.parallelism");
        int workers = p != null ? Integer.parseInt(p) : Runtime.getRuntime().availableProcessors();
        return workers >= 2 ? 5_000L : 0L;
    }
    /** Spin, then park, until {@code t.turn} is ours. */
    private void awaitTurn(Task t, int wanted, Object blocker) {
        Carrier me = t.carrier;
        long budget = me != null ? me.spinBudget : spinNanos;
        long start = System.nanoTime();
        long deadline = budget > 0 ? start + budget : 0;
        boolean parked = false;
        while (t.turn != wanted) {
            if (closing) throw new MachineClosed();
            if (deadline != 0 && System.nanoTime() < deadline) { Thread.onSpinWait(); continue; }
            parked = true;
            LockSupport.park(blocker);
        }
        if (me != null) me.adapt(System.nanoTime() - start, !parked);
    }
    private static final int TEARDOWN_ROUNDS = 8;

    /** A scheduled task; to a userland scheduler, a `Fiber` (std::effects::async::fiber). */
    public static final class Task implements TruffleObject {
        public final long id;
        MezzeFunction thunk;
        final MezzePromise promise;                // null for a boundary body
        volatile int state = RUNNABLE;
        /** Who holds the baton: the driver or this task's carrier. The ONLY field the two
         *  threads race on; every other field is written before the flip and read after it. */
        volatile int turn = TURN_DRIVER;
        /** Bumped on every park; a {@link WaitQueue} entry from an earlier park is stale. */
        volatile long parkEpoch;
        /** Set by {@link WaitQueue#signal()}: this waiter's `wait_on` test is worth evaluating. */
        volatile boolean signalled;
        /** The park waits on at least one `wait_on` predicate (registered with its queue). */
        boolean waitOn;
        /** Where this task sits in its boundary's lists, for O(1) removal. -1 = not there. */
        int parkedIndex = -1, plainIndex = -1;
        /** The deadline this park wakes at (0 = none); the deadline heap orders by it. */
        long deadlineAt;
        ParkRequest parkedOn;
        Object deliver;
        Object result;
        Throwable failure;
        Boundary owner;
        HandlerChainEntry[] chain;                 // the handlers in effect where it was spawned
        Object scope;                              // the performer scope variable where it was spawned (per thread, like the chain)
        Object asyncScope;                         // the Async `Scope` its body is in (AsyncNatives.currentScope): per TASK, as fibers share threads
        MezzeFunction spawnedFn;                   // for diagnostics, resolved lazily
        Carrier carrier;
        /** Stepped in place, it reached a pinning call and kept the thread while the scheduler's loop
         *  moved to a new one ({@link #handOffScheduler}): it may block here until its step ends. */
        boolean handedOff;
        /** Handed off and waiting on its own thread (a host-level wait): parked like any task, but its
         *  outcome goes to this thread, not to the ready set. */
        volatile Thread blockedThread;
        volatile Object blockedDeliver;
        /** A cancel that arrived while it was not parked (not started yet, running, between waits):
         *  its next wait ends at once with it, as a thread's interrupt flag does for a thread per task.
         *  Written and taken under the boundary lock. */
        Object pendingCancel;
        /** The handlers it pushed itself, taken off the thread when it suspended (detachTaskPushes). */
        Object pushes;
        /** Userland: the thread waiting in `step` for this fiber's carrier, and whether it has handed back. */
        volatile Thread stepper;
        volatile boolean stepDone;
        /** Userland: a step of this fiber has not finished its bookkeeping yet (any thread). A second
         *  step meanwhile is `Busy`, and `requeue` puts the fiber back in the ready set when it ends. */
        boolean inStep, requeue;
        /** Userland: handed to a scheduler by `take_ready` and not stepped since — it sits in that
         *  scheduler's own queue, so it is neither ready nor parked, and not lost. */
        boolean held;
        /** BDSL suspension (the default; off with MEZZE_BDSL_PARK=0): the innermost suspended root, resumed with the
         *  park's outcome, and the suspended roots above it, innermost on top. */
        com.oracle.truffle.api.bytecode.ContinuationResult leaf;
        /** The suspended roots above the leaf, innermost on top (a plain array: ResumeDriver walks it
         *  from compiled code). */
        com.oracle.truffle.api.bytecode.ContinuationResult[] frameStack = new com.oracle.truffle.api.bytecode.ContinuationResult[4];
        int frameCount;
        void pushFrame(com.oracle.truffle.api.bytecode.ContinuationResult cr) {
            if (frameCount == frameStack.length) frameStack = java.util.Arrays.copyOf(frameStack, frameCount * 2);
            frameStack[frameCount++] = cr;
        }
        /** A FOREIGN parker (a Loom task, an HTTP handler, a polyglot callback) that called
         *  `cont.park` under this boundary: no carrier, no baton — the outcome is delivered to
         *  its own thread, which blocks meanwhile. Null for the machine's own tasks. */
        ForeignPark foreign;
        TaskMachine machine;
        Task(long id, MezzeFunction thunk, MezzePromise promise) {
            this.id = id; this.thunk = thunk; this.promise = promise;
        }
        @Override public String toString() {
            if (foreign != null) return "the foreign thread `" + foreign.thread.getName() + "`";
            String site = spawnedFn != null ? siteOf(spawnedFn) : null;
            return site != null ? "the task spawned at " + site : (promise == null ? "the perform body" : "Task#" + id);
        }
    }

    /** A park posted by a thread the machine does not drive. See {@link #park}. */
    static final class ForeignPark {
        final Thread thread = Thread.currentThread();
        final ParkRequest request;
        final HandlerChainEntry[] chain;
        volatile Object deliver;
        /** The parked task the boundary made of it (drainInbox); null while it is still in the inbox. */
        volatile Task task;
        ForeignPark(ParkRequest request, HandlerChainEntry[] chain) { this.request = request; this.chain = chain; }
    }

    /** `file:line` of a function's root, through a trampoline or stub; null when unknown. */
    @TruffleBoundary
    static String siteOf(MezzeFunction f) {
        com.oracle.truffle.api.CallTarget ct = f.getCallTarget();
        for (int hop = 0; hop < 4 && ct instanceof com.oracle.truffle.api.RootCallTarget rct; hop++) {
            com.oracle.truffle.api.nodes.RootNode root = rct.getRootNode();
            com.oracle.truffle.api.source.SourceSection sec = root.getSourceSection();
            if (sec != null && sec.getSource() != null) return sec.getSource().getName() + ":" + sec.getStartLine();
            if (root instanceof com.mezze.interpreter.bytecode.TrampolineRootNode t) { ct = t.peekInnerTarget(); continue; }
            if (root instanceof com.mezze.interpreter.bytecode.LazyStubRootNode st) { ct = st.getInflatedTarget(); continue; }
            break;
        }
        return null;
    }

    /** One cont-capable perform: its body task and the tasks spawned under it. */
    private static final class Boundary {
        final ArrayDeque<Task> ready = new ArrayDeque<>();
        /** Every parked task (the master list); the three indexes below find the ones to look at. */
        final ArrayList<Task> parked = new ArrayList<>();
        /** Tasks a wait queue or a promise signalled since the last step: re-checked, nothing else is. */
        final java.util.concurrent.ConcurrentLinkedQueue<Task> signalled = new java.util.concurrent.ConcurrentLinkedQueue<>();
        /** Tasks whose park is (also) a PLAIN predicate: the only ones the machine must poll. */
        final ArrayList<Task> plain = new ArrayList<>();
        /** Tasks with a deadline, soonest first; stale entries (woken earlier) are skipped when met. */
        final java.util.PriorityQueue<Task> deadlines = new java.util.PriorityQueue<>((a, c) -> Long.compare(a.deadlineAt, c.deadlineAt));
        /** The thread that entered the perform. It parks once, until the boundary FINISHES; it
         *  never drives — the carrier giving up the baton runs the scheduler step, so every
         *  handoff is virtual-to-virtual (a platform park/unpark costs 3.5 us; virtual 0.3). */
        final Thread entryThread;
        Task body;
        volatile boolean finished;
        Throwable failure;
        int teardownRounds;
        /** Set once the boundary has failed with tasks still parked: each is woken with
         *  {@link #ABANDON} and unwinds its carrier, one at a time, before the boundary finishes. */
        boolean abandoning;
        /** Userland: its `run_fibers` has returned. A foreign park can no longer be served. */
        volatile boolean ended;
        /** Parks posted by foreign threads, drained by the scheduler step. */
        final java.util.concurrent.ConcurrentLinkedQueue<Object> inbox = new java.util.concurrent.ConcurrentLinkedQueue<>();   // ForeignPark | Task (a foreign spawn)
        final MezzeRecord handler;
        Boundary prevForHandler;
        /** The carrier idling in {@link #blockOrDeadlock}, to be woken by a settling promise or a
         *  foreign post instead of waiting out the fallback. */
        volatile Thread idler;
        /** Plain-predicate polling: the current backoff, and when the boundary went idle on them. */
        long pollNanos = 50_000L;
        /** Plain predicates are POLLS, so they have a rate: while tasks are runnable they are
         *  re-evaluated at most every {@link #PLAIN_SCAN_NANOS}; when the boundary is idle, every
         *  step. Without this a step was linear in parked plain waiters and a spawn loop quadratic
         *  (100k tasks parking on `is_done(gate)` ran for minutes). */
        long lastPlainScan;
        /** How long the last plain scan took: the next one waits at least ten times that, so polling
         *  plain predicates never takes more than a tenth of the machine's time however many there
         *  are (a time-only limit re-scanned 100k predicates on every step once one scan outlasted it). */
        long lastPlainScanCost;
        long idleSince;
        /** The stall report (`on_stall`): fire `stallHook { waiting }` once the machine has made no
         *  progress for `stallAfterNanos`; -1 = no report. Re-armed on every progress. */
        final long stallAfterNanos;
        final MezzeFunction stallHook;
        boolean stallReported;
        /** Promises of this boundary's tasks that ended FAILED; at the end those nobody read are
         *  the lost failures, handed to `on_lost_failure` when the performer asked for them. */
        final java.util.concurrent.ConcurrentLinkedQueue<AsyncNatives.MezzePromise> failedTasks = new java.util.concurrent.ConcurrentLinkedQueue<>();
        boolean reportLost;
        /** A USERLAND boundary (`run_fibers`): no Java loop. A Mezze scheduler takes the ready
         *  fibers ({@link #takeReady}), steps them one at a time ({@link #step}) and waits for more
         *  ({@link #waitForReady}). A carrier never dispatches here: when its fiber parks or ends it
         *  hands control back to the thread stepping it. */
        final boolean userland;
        /** Userland: fibers made under this boundary that have not ended (the body included). */
        int live;
        /** Userland: fibers being stepped right now, by any scheduler thread. Nothing is a deadlock while one runs. */
        int running;
        /** Userland: fibers `take_ready` handed out that have not been stepped since (in some scheduler's queue). */
        int held;
        /** Userland: several scheduler threads may step this boundary's fibers (`Threads`), so its
         *  bookkeeping is taken under this lock. The Java machine's boundaries are one-baton and never lock. */
        final OwnedLock lock = new OwnedLock();
        /** Userland native loop: threads in the loop beyond those it should have (a thread that handed the
         *  loop off came back to it); a loop thread that may retire, retires. */
        int surplus;
        /** Loop threads started by hand-offs, joined (or abandoned to `Finished`) at the end. */
        final java.util.List<com.mezze.interpreter.nodes.builtin.effects.ThreadNatives.MezzeThread> extraLoops =
            java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        /** Userland native loop: each loop thread's own queue (the fibers it took and has not run).
         *  An idle loop steals half of another's (Go, tokio): a fiber that runs long without yielding
         *  then holds only its own thread, never the fibers queued behind it. Every queue is read and
         *  written ONLY under the boundary lock — the loop takes that lock every turn anyway, so its own
         *  pop costs nothing extra, and no second lock is ever taken inside it. */
        final java.util.concurrent.CopyOnWriteArrayList<ArrayDeque<Task>> loopQueues = new java.util.concurrent.CopyOnWriteArrayList<>();
        /** Userland: scheduler threads idle in `wait_for_ready`, woken when a fiber becomes ready. */
        final java.util.Set<Thread> idlers = java.util.concurrent.ConcurrentHashMap.newKeySet();
        Boundary(MezzeRecord handler, Object[] stall) { this(handler, stall, false); }
        Boundary(MezzeRecord handler, Object[] stall, boolean userland) {
            this.stallAfterNanos = (Long) stall[0]; this.stallHook = (MezzeFunction) stall[1];
            this.userland = userland;
            if (LOCK_WATCH && userland) WATCHED.add(lock);
            this.handler = handler; this.entryThread = Thread.currentThread(); }
    }

    /** A pooled virtual thread that runs one task at a time. */
    private final class Carrier implements Runnable {
        final Thread thread;
        volatile Task assigned;
        /** This thread's effect state and the task it runs, read once instead of a thread-local
         *  per operation (ThreadLocal.get was 14–20% of a park, measured). */
        HandlerChainRegistry.EffectState es;
        Task current;
        /** Adaptive to the OBSERVED wait: a wait short enough to have been caught (under the
         *  machine's maximum) grows the budget towards it; a long wait (I/O-like) shrinks it, so a
         *  carrier that waits on the outside world stops burning CPU after a few rounds, while two
         *  tasks trading a baton keep catching each other. (Halving on every miss was tried first
         *  and collapsed to zero in a ping-pong: each turn's real work outlasted a halved budget.) */
        long spinBudget = spinNanos;
        void adapt(long waitedNanos, boolean caught) {
            if (caught) { spinBudget = Math.min(spinNanos, Math.max(spinBudget, waitedNanos * 2 + 500)); return; }
            if (waitedNanos < spinNanos * 4) spinBudget = Math.min(spinNanos, Math.max(waitedNanos * 2, 1_000L));   // a near miss: spin longer next time
            else spinBudget = Math.max(0L, spinBudget / 2);                                                            // a real wait: spin less
        }
        /** The Truffle context this carrier enters on start (see run). */
        private final com.oracle.truffle.api.TruffleContext truffleContext;
        /** The thread that is already running — a userland scheduler stepping fibers in place. */
        Carrier(Thread current) {
            truffleContext = null;
            thread = current;
            es = HandlerChainRegistry.state();
        }
        Carrier(Env env) {
            // NOT env.newTruffleThreadBuilder: building a polyglot thread walks every live thread of the
            // context (PolyglotContextImpl.checkAllThreadAccesses, measured 72% of a spawn), so the
            // n-th carrier cost n steps and 100k parked tasks took minutes. A plain virtual thread that
            // enters the context itself takes the per-thread path once.
            truffleContext = env.getContext();
            synchronized (allCarriers) {
                thread = Thread.ofVirtual().name("mezze-coop-" + (++carriersMinted)).unstarted(this);
                allCarriers.add(this);
            }
        }
        @Override public void run() {
            Object prevContext = truffleContext.enter(null);
            try {
                loop();
            } finally {
                truffleContext.leave(null, prevContext);
            }
        }

        private void loop() {
            es = HandlerChainRegistry.state();
            here().currentCarrier = this;
            while (true) {
                Task t;
                long start = System.nanoTime();
                long deadline = spinBudget > 0 ? start + spinBudget : 0;
                boolean parked = false;
                while ((t = assigned) == null) {
                    if (closing) return;
                    if (deadline != 0 && System.nanoTime() < deadline) { Thread.onSpinWait(); continue; }   // the next fresh task usually arrives within a microsecond
                    parked = true;
                    LockSupport.park(this);
                }
                assigned = null;
                adapt(System.nanoTime() - start, !parked);
                if (t == POISON || closing) return;
                try {
                    execute(t);
                } catch (MachineClosed closed) {
                    return;
                } catch (Throwable e) {
                    // The machine's own step failed (not the task's thunk — execute catches that):
                    // report it as the boundary's failure so the entry thread wakes with it.
                    Boundary b = t.owner;
                    b.failure = e;
                    finish(b);
                }
            }
        }
    }

    private final ArrayDeque<Boundary> boundaries = new ArrayDeque<>();
    private final ArrayDeque<Carrier> idle = new ArrayDeque<>();
    /** Carriers for USERLAND boundaries, which several scheduler threads hand fibers to at once. */
    private final java.util.concurrent.ConcurrentLinkedDeque<Carrier> userlandIdle = new java.util.concurrent.ConcurrentLinkedDeque<>();
    private final ArrayList<Carrier> allCarriers = new ArrayList<>();
    private int carriersMinted;
    private volatile boolean closing;
    private Env env;
    private static final Task POISON = new Task(-1, null, null);
    /** Everything the machine keeps per thread, behind ONE thread-local: a scheduling turn used to read
     *  seven separate ones (carrier, scheduler, loop, loop queue, hand-off, waking), each a hash-map
     *  probe with a weak-reference check — measured at ~12% of a LoomAsync spawn+await on SVM. Hot paths
     *  fetch the holder once and pass it on. */
    static final class Here {
        Carrier currentCarrier;   // the carrier running a machine task on this thread
        Carrier schedCarrier;     // this scheduler thread's own carrier, for fibers stepped in place
        Task waking;              // the parker whose wait this thread is re-checking (tryWake)
        Boundary scheduling;      // the userland boundary whose scheduler runs on this thread
        Boundary inNativeLoop;    // the boundary whose native loop runs on this thread
        boolean handedOff;        // this thread handed its loop off during the step it is finishing
        ArrayDeque<Task> loopQueue;   // the native loop's own queue on this thread
        int inlineDepth;          // inline children nested on this thread's stack right now
    }
    private static final ThreadLocal<Here> HERE = ThreadLocal.withInitial(Here::new);
    static Here here() { return HERE.get(); }
    private static Task currentTask() { return currentTask(here()); }
    private static Task currentTask(Here h) { Carrier c = h.currentCarrier; return c == null ? null : c.current; }

    /** A wait queue signalled this parked task (from any thread): wake the boundary's idler so
     *  the next step re-evaluates it. Nothing to do when a carrier is already stepping. */
    static void poke(Task t) {
        Boundary b = t.owner;
        if (b != null) wakeIdler(b);
    }

    /** A wait queue or a promise says this parked task is worth re-checking. From any thread. */
    static void signalled(Task t) {
        t.signalled = true;
        Boundary b = t.owner;
        if (b == null) return;
        b.signalled.add(t);
        // A scheduler thread of this same boundary woke it (a fiber it is stepping settled a promise):
        // that thread takes it on its next `take_ready`. Waking another would move the fiber to it.
        if (b.userland && here().scheduling == b) return;
        wakeIdler(b);
    }

    static Object callWith(MezzeFunction fn, MezzeRecord arg) { return callWithImpl(fn, arg); }

    private final java.util.concurrent.atomic.AtomicLong nextTaskId = new java.util.concurrent.atomic.AtomicLong(1);   // foreign spawns mint too
    /** Open boundaries by their handler record, for a foreign thread to find the one it runs
     *  under through its own handler chain (identity: the record pushed by the perform IS the
     *  record in every chain snapshot taken beneath it). Read by foreign threads. */
    private final java.util.Map<MezzeRecord, Boundary> openByHandler =
        java.util.Collections.synchronizedMap(new IdentityHashMap<>());
    /** BUG 77: the size of the promise bookkeeping when the last boundary closed (a test's view). */
    public static volatile int LAST_BOOKKEEPING = -1;

    // ---------------------------------------------------------------- spawn / promises

    public MezzePromise spawn(MezzeFunction f) {
        Task cur = currentTask();
        boolean foreign = cur == null;
        Boundary b = cur != null ? cur.owner : boundaryOfForeignThread();
        if (b == null) throw new MezzeGuestException(
            "spawn_task outside a scheduler: a task needs a cont-capable `perform` (one whose "
            + "performer mentions `cont`) to be driven by");
        MezzePromise p = new MezzePromise(null, null);
        p.machineOwned = true;
        Task t = new Task(nextTaskId.getAndIncrement(), f, p);
        t.machine = this;
        t.owner = b;
        t.chain = HandlerChainRegistry.snapshotHandlerChainEntries();
        t.scope = HandlerChainRegistry.lookupScopeVar();
        t.spawnedFn = f;
        p.machineTask = t;                             // cancel reaches the machine through the task (no hook object per spawn)
        if (foreign) { lock(b); if (b.userland) b.live++; unlock(b); b.inbox.add(t); wakeIdler(b); return p; }   // a Loom task / HTTP handler spawning under this boundary: the step queues it
        lock(b);
        boolean more;
        try { if (b.userland) b.live++; b.ready.addLast(t); more = b.ready.size() > 1; } finally { unlock(b); }
        // The thread running the spawner takes the next ready fiber itself; another is woken only for a
        // fiber beyond that one, so a spawn and await stays on one thread. UNLESS the spawner handed the
        // scheduler off (it blocked — `serve_on` in `accept` — and keeps this thread for the rest of its
        // step): then no thread of ours comes back for the new fiber, and it waited out the idle loop's
        // 1 ms poll. netio connect + round trip: 97 us on the Dec 18 runtime, 830 us here (2026-12-24).
        if (b.userland && !b.idlers.isEmpty() && (more || (cur != null && cur.handedOff))) wakeOne(b);
        return p;
    }

    // ---------------------------------------------------------------- host-level waits on a carrier

    /** True on a thread that is a carrier running one of the machine's tasks. */
    public static boolean onCarrier() { Here h = here(); return h.waking != null || currentTask(h) != null; }

    /** A park condition re-checked by the scheduler (or under its lock) would WAIT: a mutex another task
     *  holds, a promise not yet settled, a sleep. A re-check must not wait — the thread may hold the
     *  boundary lock, and the task that would end the wait cannot then be scheduled: every worker stops
     *  (a deadlock seen as two loop threads queued on the lock, its owner a blocked virtual thread). So
     *  the waiting primitive throws this, and the re-check counts the condition as not holding yet; the
     *  task stays parked and is checked again at the next event. Nothing is taken: each primitive tests
     *  without taking first, and throws only when that test fails. */
    static final class ConditionWouldWait extends com.oracle.truffle.api.nodes.ControlFlowException {
        private static final long serialVersionUID = 1L;
        static final ConditionWouldWait INSTANCE = new ConditionWouldWait();
    }

    /** Throw {@link ConditionWouldWait} when this thread is re-checking a park condition. */
    private static void refuseWaitInRecheck(Here h) { if (h.waking != null) throw ConditionWouldWait.INSTANCE; }

    /** Re-check {@code t}'s park condition as the scheduler does: for its length {@code t} is the one
     *  "waking" (a `try_lock` in it takes the lock for {@code t}), and a condition that would wait does
     *  not hold yet. */
    private int recheck(Task t, ParkRequest pr) {
        Here h = here();
        Task prev = h.waking;
        h.waking = t;
        try { return readyIndex(pr); }
        catch (ConditionWouldWait w) { return -1; }
        finally { h.waking = prev; }
    }

    /** The Async {@code Scope} the running task's body is in, or {@code ifNoTask} off the machine (a real
     *  thread keeps its own). Per task, not per thread: fibers interleave on one thread, so a thread-wide
     *  slot would hand one task's scope to another, and cancelling it would cancel unrelated tasks. */
    public static Object taskAsyncScope(Object ifNoTask) { Task t = currentTask(); return t == null ? ifNoTask : t.asyncScope; }

    /** Set the running task's Async scope; false off the machine. */
    public static boolean setTaskAsyncScope(Object scope) {
        Task t = currentTask();
        if (t == null) return false;
        t.asyncScope = scope;
        return true;
    }

    /** Who holds a lock taken here: the running machine task (it may resume on another thread), else the thread. */
    public static Object currentTaskOrThread() {
        Here h = here();
        Task w = h.waking;
        if (w != null) return w.foreign != null ? w.foreign.thread : w;
        Carrier c = h.currentCarrier;
        Task t = c == null ? null : c.current;
        return t != null ? t : Thread.currentThread();
    }
    /** The parked task whose wait is being re-checked on this thread (see tryWake). */

    /**
     * A Java-level wait by code running ON A CARRIER — a Loom-style promise await, a sleep, a
     * backoff loop — must not block the thread: it holds the baton, and every other task of the
     * boundary would stall behind it (measured as a deadlock: a body awaiting a Loom promise while
     * the Loom task parks on the body's boundary). Instead the task parks on the condition; the
     * scheduler step re-checks it like a predicate and the other tasks take their turns. The wait
     * counts as external for the deadlock verdict (the machine cannot know who satisfies it).
     */
    public static void javaWait(java.util.function.BooleanSupplier ready) {
        Here h = here();
        if (h.waking != null) { if (ready.getAsBoolean()) return; throw ConditionWouldWait.INSTANCE; }
        Task t = currentTask(h);
        if (t == null) throw new IllegalStateException("javaWait off a carrier");
        while (!ready.getAsBoolean()) cancelledHostWait(t.machine.park(new ParkRequest(ready)));
    }

    /** A host-level await of a promise on a carrier: the task parks on the PROMISE, so an idle
     *  boundary is woken by its settlement ({@code machineWaiter}) rather than by polling. */
    public static void awaitPromiseOnCarrier(MezzePromise p) {
        Here h = here();
        if (h.waking != null) { if (p.isDone()) return; throw ConditionWouldWait.INSTANCE; }
        Task t = currentTask(h);
        if (t == null) throw new IllegalStateException("awaitPromiseOnCarrier off a carrier");
        while (!p.isDone()) cancelledHostWait(t.machine.park(new ParkRequest(p)));
    }

    /** The task stopped because it was cancelled while it waited: carries why, so its promise settles
     *  as CANCELLED (what `await` reads as `AsyncCancelled`), not as a failure. */
    public static final class TaskCancelled extends java.util.concurrent.CancellationException {
        public final Object reason;
        public TaskCancelled(Object reason) { super("cancelled while waiting"); this.reason = reason; }
    }

    /** A task ended by throwing: cancelled (its promise reads cancelled, nothing is lost) or failed.
     *  Any {@link java.util.concurrent.CancellationException} is a cancel, as on the thread-per-task
     *  runner: `check_cancelled` and the blocking natives end a task that way. */
    private static void settleFailed(Boundary b, MezzePromise p, Throwable failure) {
        if (failure instanceof TaskCancelled tc) { p.cancel(tc.reason); return; }
        if (failure instanceof java.util.concurrent.CancellationException) { p.cancel(null); return; }
        p.fail(failure);
        b.failedTasks.add(p);
    }

    /** A host-level wait (a lock, a latch, a promise) whose task was cancelled stops waiting, as the
     *  thread-per-task path does on interrupt: re-parking would ignore the cancel, and scope teardown
     *  would give up on the task after {@link #TEARDOWN_ROUNDS} rounds. */
    private static void cancelledHostWait(Object outcome) {
        if (outcome instanceof MezzeVariant v && v.getTag() == tagCancelled()) {
            throw new TaskCancelled(v.getPayloadFieldByName("reason"));
        }
    }

    /**
     * `blocking { f }`: run {@code f}, which may block its thread (a socket, a driver, a subprocess),
     * without holding a userland scheduler's thread. The call site is a pinning native, so a fiber
     * stepped in place has already moved to its own carrier; here the carrier gives the scheduler
     * thread back (the step answers `FiberParked`), runs {@code f} alone, then puts the fiber back in
     * the ready set and waits for its next `step`. The fiber counts as running meanwhile, so no
     * verdict (Finished, teardown, deadlock) is taken while it blocks. Anywhere else — no task, the
     * Java machine's one baton, a thread-per-task performer — {@code f} simply runs.
     */
    @TruffleBoundary
    public static Object runBlocking(MezzeFunction f) {
        Task t = currentTask();
        if (t == null || !t.owner.userland || t.carrier == null || t.carrier.truffleContext == null
                || t.stepper == null || t.stepDone) {
            return callWith(f, MezzeRecord.empty());
        }
        return t.machine.offload(t, f);
    }

    private Object offload(Task t, MezzeFunction f) {
        Boundary b = t.owner;
        lock(b);
        try { b.running++; } finally { unlock(b); }
        handBack(t);                                   // the scheduler thread goes back to its loop
        try {
            return callWith(f, MezzeRecord.empty());
        } finally {
            // A park inside `f` handed the fiber to a scheduler again, whose `step` waits on this carrier.
            if (!t.stepDone) handBack(t);
            t.turn = TURN_DRIVER;                      // before it is visible as ready
            lock(b);
            try {
                b.running--;
                t.state = RUNNABLE;
                b.ready.addLast(t);
            } finally { unlock(b); }
            wakeOne(b);
            awaitTurn(t, TURN_TASK, this);             // the next `step` gives this carrier the turn
        }
    }

    /**
     * A blocking native on a carrier (mutex lock, semaphore acquire, latch await, wait-group wait):
     * park the TASK on the primitive's wait queue and re-check {@code test} when the queue is
     * signalled, or at {@code deadlineNanos} (0 = none). Returns whether the test held (false only
     * at a deadline). The thread-per-task performers keep their blocking path.
     */
    public static boolean waitOnQueue(WaitQueue q, java.util.function.BooleanSupplier test, long deadlineNanos) {
        Here h = here();
        if (test.getAsBoolean()) return true;
        refuseWaitInRecheck(h);
        Task t = currentTask(h);
        if (t == null) throw new IllegalStateException("waitOnQueue off a carrier");
        while (true) {
            if (deadlineNanos != 0 && System.nanoTime() - deadlineNanos >= 0) return false;
            QueueWait w = new QueueWait(q, test, deadlineNanos);
            cancelledHostWait(t.machine.park(new ParkRequest(w)));
            // The test may TAKE what it checks (a permit, the lock): once it held for the waker, it is
            // ours. Testing again would take a second one, or fail and park with nothing left to wake it.
            if (w.passed) return true;
        }
    }

    /** The request `waitOnQueue` parks on: registered with {@code queue}, woken by its signal or
     *  the deadline; {@code getAsBoolean} is the re-check. */
    static final class QueueWait implements java.util.function.BooleanSupplier {
        final WaitQueue queue; final java.util.function.BooleanSupplier test; final long at;
        /** The test held once (and may have taken what it tested for): the wait is over. */
        volatile boolean passed;
        QueueWait(WaitQueue queue, java.util.function.BooleanSupplier test, long at) { this.queue = queue; this.test = test; this.at = at; }
        @Override public boolean getAsBoolean() {
            if (passed) return true;
            if (test.getAsBoolean()) { passed = true; return true; }
            return at != 0 && System.nanoTime() - at >= 0;
        }
    }

    /** A time-based host wait: the idle fallback parks only until the nearest deadline. */
    public static final class Deadline implements java.util.function.BooleanSupplier {
        final long at;
        Deadline(long at) { this.at = at; }
        @Override public boolean getAsBoolean() { return System.nanoTime() - at >= 0; }
    }

    /** A condition that is false once, then true: a host-level yield (one turn to the others). */
    public static final class OnceFalse implements java.util.function.BooleanSupplier {
        private boolean asked;
        @Override public boolean getAsBoolean() { if (asked) return true; asked = true; return false; }
    }

    /** {@code LockSupport.parkNanos} that yields the baton when on a carrier. */
    public static void parkNanosCooperatively(long nanos) {
        Here h = here();
        refuseWaitInRecheck(h);
        if (currentTask(h) == null) { LockSupport.parkNanos(nanos); return; }
        javaWait(new Deadline(System.nanoTime() + nanos));
    }


    private void cancelParked(Task t, Object reason) {
        Boundary b = t.owner;
        if (b == null) return;
        lock(b);
        try {
            if (t.state != PARKED) {
                if (t.state != DONE && t.state != FAILED && t.pendingCancel == null) t.pendingCancel = reason;
                return;
            }
            removeParked(b, t);              // by index: a shift here corrupted every later index
            deliver(b, t, parkCancelled(reason));
        } finally { unlock(b); }
        if (b.userland) wakeIdler(b);
    }

    /** A parked task gets its outcome: the machine's own tasks become runnable and receive it on
     *  their next turn; a foreign parker receives it on its own thread at once. */
    private static void deliver(Boundary b, Task t, Object outcome) {
        Thread blocked = t.blockedThread;
        if (blocked != null) {                         // a handed-off fiber waiting on its own thread
            t.state = RUNNING;
            b.running++;                               // running again from this instant (every caller holds the lock)
            t.blockedDeliver = outcome;
            LockSupport.unpark(blocked);
            return;
        }
        if (t.foreign != null) {
            t.state = DONE;
            t.foreign.deliver = outcome;
            LockSupport.unpark(t.foreign.thread);
            return;
        }
        t.deliver = outcome;
        t.state = RUNNABLE;
        b.ready.addLast(t);
    }

    /** Foreign parks become parked tasks of the boundary, evaluated like any other. */
    private void drainInbox(Boundary b) {
        Object m;
        while ((m = b.inbox.poll()) != null) {
            if (m instanceof Task spawned) { b.ready.addLast(spawned); continue; }
            ForeignPark fp = (ForeignPark) m;
            Task t = new Task(nextTaskId.getAndIncrement(), null, null);
            t.machine = this;
            t.owner = b;
            t.foreign = fp;
            t.chain = fp.chain;
            fp.task = t;
            t.parkedOn = fp.request;
            t.state = PARKED;
            t.parkEpoch++;
            addParked(b, t, fp.request);
            int nowReady = recheck(t, fp.request);     // the same registration race, for a foreign parker
            if (nowReady >= 0) { removeParked(b, t); deliver(b, t, parkReady(nowReady)); }
        }
    }

    /** The boundary a foreign thread runs under: the innermost handler of ITS chain that an open
     *  boundary was entered with. Null when none. */
    private Boundary boundaryOfForeignThread() {
        for (MezzeRecord h : HandlerChainRegistry.currentHandlersInnermostFirst()) {
            Boundary b = openByHandler.get(h);
            if (b != null) return b;
        }
        return null;
    }

    /** The cancel that came while {@code t} was not parked, taken: its wait's outcome. */
    private static Object takePendingCancel(Boundary b, Task t) {
        if (t.pendingCancel == null) return null;      // racy read; the registration re-checks under the lock
        lock(b);
        try {
            Object c = t.pendingCancel;
            t.pendingCancel = null;
            return c == null ? null : parkCancelled(c);
        } finally { unlock(b); }
    }

    /** Cancellation of a machine promise, from the promise itself (no per-spawn hook object). */
    public static void cancelFromPromise(MezzePromise p, Object reason) {
        if (p.machineTask instanceof Task t && t.machine != null) t.machine.cancelParked(t, reason);
    }

    /** The promise a `PromiseId` names: the id IS the promise (an opaque reference). */
    private static MezzePromise promiseOf(Object id) {
        if (id instanceof MezzePromise p) return p;
        throw new IllegalStateException("PromiseId is not a promise reference: " + (id == null ? "null" : id.getClass().getName()));
    }

    // ---------------------------------------------------------------- the boundary

    /**
     * Run a cont-capable perform's body as this boundary's body task, drive every task it
     * spawns until the body is done, tear the scope down, and return the body's result (or
     * rethrow its failure — an `abort` included — on the driver, where the handle is).
     */
    @TruffleBoundary
    public Object runBoundary(MezzeFunction bodyThunk, MezzeRecord handler) {
        Object[] stall = PENDING_STALL.get(); PENDING_STALL.remove();   // handed over by initialize_scope on this thread
        if (stall == null) stall = stallHooksOf(handler);                  // or declared impl-only
        Boundary b = new Boundary(handler, stall);
        b.reportLost = PENDING_LOST.get() != null; PENDING_LOST.remove();
        boundaries.push(b);
        if (handler != null) b.prevForHandler = openByHandler.put(handler, b);
        try {
            Task body = new Task(nextTaskId.getAndIncrement(), bodyThunk, null);
            body.machine = this;
            body.owner = b;
            body.chain = HandlerChainRegistry.snapshotHandlerChainEntries();
            body.scope = HandlerChainRegistry.lookupScopeVar();
            b.body = body;
            give(body);                                // the body's carrier takes it from here
            while (!b.finished) {
                if (closing) throw new MachineClosed();
                LockSupport.park(b);
            }
            if (b.reportLost) LOST.set(AsyncNatives.lostOf(b.failedTasks));
            if (b.failure != null) return reperformOrThrow(b.failure);
            return body.result;
        } finally {
            boundaries.pop();
            if (handler != null) { if (b.prevForHandler != null) openByHandler.put(handler, b.prevForHandler); else openByHandler.remove(handler); }
            LAST_BOOKKEEPING = 0;                      // BUG 77: nothing is registered any more — the id is the promise
            // The pool lives as long as some boundary is open. Context close waits for every
            // polyglot thread, so idle carriers must not outlive the last perform.
            if (boundaries.isEmpty()) releaseIdleCarriers();
        }
    }

    /**
     * The perform's body failed. An operation whose handler is OUTSIDE this perform (the body got it
     * from the chain it inherited, and `cont.abort` in it ends a block further out) is performed again
     * here, on the thread that entered the perform, where those blocks are, as the thread-per-task
     * boundary does ({@code AsyncNatives.runOnVirtualThread}). Rethrown as it was, it passed them all
     * by and reached the program as an internal exception. Anything else is rethrown unchanged.
     */
    private static Object reperformOrThrow(Throwable failure) {
        if (failure instanceof com.mezze.interpreter.nodes.builtin.EffectHandlerDriver.TaskUnhandledOpException tue) {
            Object done = com.mezze.interpreter.nodes.effect.OpCallNode.dispatchOpOnChain(
                HandlerChainRegistry.snapshotHandlerChainEntries(), tue.opCall.opName(), tue.opCall.args(),
                tue.opCall.effectHash(), IndirectCallNode.getUncached());
            if (done != com.mezze.interpreter.nodes.effect.OpCallNode.DISPATCH_NO_MATCH) return done;
        }
        sneakyThrow(failure);
        return null;
    }

    private void releaseIdleCarriers() {
        Carrier c;
        while ((c = idle.pollFirst()) != null || (c = userlandIdle.pollFirst()) != null) {
            synchronized (allCarriers) { allCarriers.remove(c); }
            c.assigned = POISON;
            LockSupport.unpark(c.thread);
        }
    }

    /**
     * The scheduler step, run by the carrier that is giving up the baton (it parked or its
     * task ended). Hands the baton to the next runnable task, or wakes parked ones, or — once
     * the body has ended — cancels what is still parked for a bounded number of rounds and
     * finishes the boundary, or reports a deadlock. Returns the task that received the
     * baton, or null when the boundary finished.
     */
    private Task dispatch(Boundary b) {
        return dispatch(b, null, HandlerChainRegistry.state());
    }

    private Task dispatch(Boundary b, Task self, HandlerChainRegistry.EffectState es) {
        while (true) {
            drainInbox(b);
            wakeParked(b, es);                         // first: a task that just yielded is back in the ready set before the next pick
            if (!b.ready.isEmpty()) {
                Task next = b.ready.pollFirst();           // FIFO; another order is a userland scheduler (std::effects::async::fiber)
                give(next);
                return next;
            }
            boolean bodyEnded = b.body.state == DONE || b.body.state == FAILED;
            if (bodyEnded) {
                if (b.parked.isEmpty()) { finish(b); return null; }
                if (!b.abandoning && b.teardownRounds++ < TEARDOWN_ROUNDS) {
                    Object cancelled = parkCancelled(scopeTeardown());
                    for (Task t : new ArrayList<>(b.parked)) { removeParked(b, t); deliver(b, t, cancelled); }
                    continue;
                }
                if (b.failure == null) b.failure = new MezzeGuestException(
                    "scope teardown: " + b.parked.size() + " task(s) kept parking after being cancelled "
                    + TEARDOWN_ROUNDS + " times — a task's cleanup must not wait on the scope it is leaving");
                abandonParked(b);
                continue;
            }
            try {
                blockOrDeadlock(b);                    // waits on an external promise, or throws
            } catch (Throwable deadlock) {
                if (b.failure == null) b.failure = deadlock;
                abandonParked(b);                      // the body is parked too: it unwinds with the rest
                continue;
            }
        }
    }

    /** The boundary has failed. Every parked task (the body included) is woken with
     *  {@link #ABANDON}: its park throws, its carrier unwinds and returns to the pool. They
     *  run one at a time, like any other turn, so nothing executes concurrently even here.
     *  A carrier left parked would outlive the perform — and context close waits for it. */
    private void abandonParked(Boundary b) {
        b.abandoning = true;
        for (Task t : new ArrayList<>(b.parked)) { removeParked(b, t); deliver(b, t, ABANDON); }
    }

    private static final Object ABANDON = new Object();

    /** Unwinds an abandoned task's carrier. Not a guest error: nothing in Mezze observes it. */
    static final class BoundaryAbandoned extends RuntimeException {
        BoundaryAbandoned() { super("the perform this task belongs to has failed", null, false, false); }
    }

    private static void wakeIdler(Boundary b) {
        Thread i = b.idler;
        if (i != null) LockSupport.unpark(i);
        if (b.userland) wakeOne(b);
    }

    /** Userland: ONE idle scheduler thread, for one more fiber to run. Waking them all made each spawn
     *  a stampede that found nothing (spawn+await 4.3 us on four workers, measured). */
    private static void wakeOne(Boundary b) {
        java.util.Iterator<Thread> it = b.idlers.iterator();
        if (it.hasNext()) LockSupport.unpark(it.next());
    }

    /** Native loop, its own queue empty: take the older half (rounded up) of the fullest other loop's
     *  queue. Caller holds the boundary lock (every loop queue is touched only under it). The fibers stay held. */
    private static void stealInto(Boundary b, ArrayDeque<Task> mine) {
        ArrayDeque<Task> victim = null;
        int most = 0;
        for (ArrayDeque<Task> q : b.loopQueues) {
            if (q != mine && q.size() > most) { most = q.size(); victim = q; }
        }
        if (victim == null) return;
        for (int k = (most + 1) / 2; k > 0; k--) mine.addLast(victim.pollFirst());
    }

    /** Another native loop's queue holds a fiber this idle thread could steal. Caller holds the boundary lock. */
    private static boolean stealable(Boundary b) {
        ArrayDeque<Task> mine = here().loopQueue;
        for (ArrayDeque<Task> q : b.loopQueues) {
            if (q != mine && !q.isEmpty()) return true;
        }
        return false;
    }

    /** Userland: every idle scheduler thread — everything has ended, and each must see `Finished`. */
    private static void wakeAll(Boundary b) {
        for (Thread t : b.idlers) LockSupport.unpark(t);
    }

    /** A ReentrantLock that can name its owner (debugging a stuck scheduler: MEZZE_FIBER_LOCK_DEBUG=1
     *  prints the owner's stack when the lock has been held for 5 s). */
    static final class OwnedLock extends java.util.concurrent.locks.ReentrantLock {
        Thread owner() { return getOwner(); }
    }
    private static final boolean LOCK_DEBUG = System.getenv("MEZZE_FIBER_LOCK_DEBUG") != null;
    /** Only the lock-owner report, with none of the other debug output (which changes the timing
     *  enough to hide a race): MEZZE_FIBER_LOCK_WATCH=1. */
    private static final boolean LOCK_WATCH = LOCK_DEBUG || System.getenv("MEZZE_FIBER_LOCK_WATCH") != null;
    private static final java.util.Set<OwnedLock> WATCHED = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final java.util.Set<Thread> WORKERS = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static long EARLY;
    static {
        if (LOCK_WATCH) {
            Thread w = new Thread(() -> {
                java.util.Map<OwnedLock, Long> since = new java.util.HashMap<>();
                int tick = 0;
                while (true) {
                    try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
                    if (LOCK_DEBUG && ++tick % 10 == 0) {
                        StringBuilder sb = new StringBuilder("[fiber-workers] " + WORKERS.size() + " threads\n");
                        for (Thread wt : WORKERS) {
                            sb.append("  ").append(wt).append(' ').append(wt.getState()).append('\n');
                            StackTraceElement[] st = wt.getStackTrace();
                            for (int i = 0; i < Math.min(st.length, 14); i++) sb.append("      at ").append(st[i]).append('\n');
                        }
                        System.err.print(sb);
                    }
                    for (OwnedLock l : WATCHED) {
                        Thread o = l.owner();
                        if (o == null) { since.remove(l); continue; }
                        long t0 = since.computeIfAbsent(l, k -> System.nanoTime());
                        if (System.nanoTime() - t0 > 5_000_000_000L) {
                            StringBuilder sb = new StringBuilder("[fiber-lock] held 5s by " + o + " (" + o.getState() + "), queued=" + l.getQueueLength() + "\n");
                            for (StackTraceElement e : o.getStackTrace()) sb.append("    at ").append(e).append('\n');
                            System.err.print(sb);
                            since.put(l, System.nanoTime());
                        }
                    }
                }
            }, "fiber-lock-watchdog");
            w.setDaemon(true);
            w.start();
        }
    }

    /** Userland boundaries are stepped by any number of threads: their bookkeeping is locked. */
    private static void lock(Boundary b) { if (b.userland) { if (LOCK_DEBUG) WATCHED.add(b.lock); b.lock.lock(); } }
    private static void unlock(Boundary b) { if (b.userland) b.lock.unlock(); }

    private void finish(Boundary b) {
        b.finished = true;
        LockSupport.unpark(b.entryThread);
    }

    // ---------------------------------------------------------------- userland schedulers (fibers)

    /** The userland boundary whose scheduler runs on this thread (`run_fibers` nesting). */
    private static final Object EMPTY_FIBERS = com.mezze.datastructures.seq.MezzeSeq.fromArray(new Object[0]);

    /** The userland scheduler this thread works for, to hand to a thread it starts (`Threads.start`):
     *  a worker started from a scheduler's loop steps the same scheduler's fibers. */
    public static Object currentScheduling() { return here().scheduling; }
    public static Object installScheduling(Object scheduler) {
        Here h = here();
        Object prev = h.scheduling;
        h.scheduling = (Boundary) scheduler;
        return prev;
    }

    private static Boundary scheduling(String what) {
        Boundary b = here().scheduling;
        if (b == null) throw new MezzeGuestException(what + " outside a userland scheduler: it is for the `schedule` function `run_fibers` calls");
        return b;
    }

    /** A carrier gives control back to the thread stepping its fiber. */
    private static void handBack(Task t) {
        Thread s = t.stepper;
        t.stepDone = true;
        if (s != null) LockSupport.unpark(s);
    }

    /**
     * A perform run by a USERLAND scheduler: {@code body} becomes the first fiber, and
     * {@code schedule} — Mezze code — is called on this thread to run every fiber to its end with
     * {@link #takeReady}, {@link #step} and {@link #waitForReady}. Returns the body's value, or
     * rethrows its failure (an `abort` included) here, where the perform's handlers are.
     */
    @TruffleBoundary
    public Object runFibers(MezzeFunction body, MezzeFunction schedule, MezzeRecord handler) {
        Object[] stall = PENDING_STALL.get(); PENDING_STALL.remove();
        if (stall == null) stall = stallHooksOf(handler);
        Boundary b = new Boundary(handler, stall, true);
        if (LOCK_DEBUG) WATCHED.add(b.lock);
        b.reportLost = PENDING_LOST.get() != null; PENDING_LOST.remove();
        boundaries.push(b);
        if (handler != null) b.prevForHandler = openByHandler.put(handler, b);
        Here here = here();
        Boundary outer = here.scheduling;
        here.scheduling = b;
        try {
            Task main = new Task(nextTaskId.getAndIncrement(), body, null);
            main.machine = this;
            main.owner = b;
            main.chain = HandlerChainRegistry.snapshotHandlerChainEntries();
            main.scope = HandlerChainRegistry.lookupScopeVar();
            b.body = main;
            b.live = 1;
            b.ready.addLast(main);
            callWith(schedule, MezzeRecord.empty());
            if (main.state != DONE && main.state != FAILED) throw new MezzeGuestException(
                "the scheduler returned before the perform's body finished: run fibers until `wait_for_ready` says `Finished`");
            if (b.live > 0) throw new MezzeGuestException(
                "the scheduler returned with " + b.live + " fiber(s) unfinished: run fibers until `wait_for_ready` says `Finished`");
            if (b.reportLost) LOST.set(AsyncNatives.lostOf(b.failedTasks));
            if (b.failure != null) return reperformOrThrow(b.failure);
            return main.result;
        } finally {
            endForeignParks(b);
            here.scheduling = outer;
            boundaries.pop();
            if (handler != null) { if (b.prevForHandler != null) openByHandler.put(handler, b.prevForHandler); else openByHandler.remove(handler); }
            if (boundaries.isEmpty()) releaseIdleCarriers();
        }
    }

    /** Every fiber that became ready since the last call — newly spawned, or woken — in order. */
    @TruffleBoundary
    public Object takeReady() {
        Boundary b = scheduling("take_ready");
        Object[] out;
        lock(b);
        try {
            drainInbox(b);
            wakeParked(b, HandlerChainRegistry.state());
            if (b.ready.isEmpty()) return EMPTY_FIBERS;
            out = b.ready.toArray();
            b.ready.clear();
            for (Object o : out) { Task t = (Task) o; if (!t.held) { t.held = true; b.held++; } }
        } finally { unlock(b); }
        return com.mezze.datastructures.seq.MezzeSeq.fromArray(out);
    }

    /** One ready fiber, or none: for a scheduler that runs on several threads. Taking one at a
     *  time from the shared ready set (Go's and tokio's global queue) means no thread ever holds
     *  fibers it is not about to run, so one that runs long without yielding delays nobody else. */
    @TruffleBoundary
    public Object takeOne() {
        Boundary b = scheduling("take_one");
        lock(b);
        try {
            drainInbox(b);
            wakeParked(b, HandlerChainRegistry.state());
            Task t = b.ready.pollFirst();
            if (t == null) return MezzeVariant.none();
            if (!t.held) { t.held = true; b.held++; }
            if (!b.ready.isEmpty() && !b.idlers.isEmpty()) wakeOne(b);   // more is ready: another scheduler thread may take it
            return MezzeVariant.some(t);
        } finally { unlock(b); }
    }

    /**
     * Run {@code t} until it parks or ends, on a carrier, and report how it stopped. A fiber that is
     * already running is `Busy`; one that is parked and not yet woken, ended, or failed is reported
     * as it is, without running.
     */
    @TruffleBoundary
    public Object step(Task t) {
        Here h = here();
        Boundary b = h.scheduling;
        if (b == null) throw new MezzeGuestException("step outside a userland scheduler: it is for the `schedule` function `run_fibers` calls");
        if (t.owner != b) throw new MezzeGuestException("step: this fiber belongs to another scheduler");
        lock(b);
        try {
            if (t.held) { t.held = false; b.held--; }   // stepped, whatever the answer: no scheduler holds it now
            if (LOCK_DEBUG && (t.state != RUNNABLE || t.inStep) && (++EARLY % 200_000) == 0) {
                System.err.println("[fiber-step] early return #" + EARLY + ": " + t + " id=" + t.id + " state=" + t.state + " inStep=" + t.inStep
                    + " requeue=" + t.requeue + " carrier=" + (t.carrier != null) + " leaf=" + (t.leaf != null) + " | live=" + b.live + " held=" + b.held
                    + " running=" + b.running + " ready=" + b.ready.size() + " parked=" + b.parked.size() + " body=" + b.body.state);
            }
            switch (t.state) {
                case RUNNING: return fiberStep("FiberBusy", null);
                case DONE: return fiberStep("FiberDone", null);
                case FAILED: return fiberStep("FiberFailed", AsyncNatives.failureValue(t.failure));
                case PARKED: return fiberStep("FiberParked", null);
                default: break;
            }
            if (t.inStep) { t.requeue = true; return fiberStep("FiberBusy", null); }   // woken before its last step finished: back in the ready set when it has
            b.ready.remove(t);                         // stepped before `take_ready` handed it over: it runs now
            t.inStep = true;
            t.state = RUNNING;
            b.running++;
        } finally { unlock(b); }
        try {
            // In place only under the native loop, which can move to another thread when the fiber
            // must keep this one (handOffScheduler); a scheduler written in Mezze cannot.
            return FIBER_INLINE && t.carrier == null && h.inNativeLoop == b ? stepInline(b, t, h) : stepOnCarrier(b, t);
        } finally {
            boolean wakeOne = false, finished = false;
            lock(b);
            try {
                t.inStep = false;
                b.running--;
                if (t.requeue) { t.requeue = false; if (t.state == RUNNABLE) { b.ready.addLast(t); wakeOne = true; } }
                finished = b.live == 0;               // every idle scheduler thread must now see `Finished`
            } finally { unlock(b); }
            if (finished) wakeAll(b); else if (wakeOne) wakeOne(b);
        }
    }

    /** The fiber runs on a carrier while this thread waits for it to park or end. */
    private Object stepOnCarrier(Boundary b, Task t) {
        if (LOCK_DEBUG) { WORKERS.add(Thread.currentThread()); if (t.carrier != null) WORKERS.add(t.carrier.thread); }
        t.stepper = Thread.currentThread();
        t.stepDone = false;
        give(t);
        long start = System.nanoTime();
        long deadline = spinNanos > 0 ? start + spinNanos : 0;
        while (!t.stepDone) {
            if (closing) throw new MachineClosed();
            if (deadline != 0 && System.nanoTime() < deadline) { Thread.onSpinWait(); continue; }
            LockSupport.park(t);
        }
        t.stepper = null;
        switch (t.state) {
            case DONE: return fiberStep("FiberDone", null);
            case FAILED: return fiberStep("FiberFailed", AsyncNatives.failureValue(t.failure));
            default: return fiberStep("FiberParked", null);   // parked, or a yield queued behind the others
        }
    }

    /**
     * The stdlib's FIFO scheduling loop, run natively: exactly `fiber::fifo` (take what is ready, step
     * each in order, wait when nothing is) without a Mezze call per turn. A FASTER PATH UNDER THE SAME
     * API — the Mezze loop stays the template (FifoCoop), and the CoopAsync scheduler suite runs
     * under both. Several threads may run it over one boundary (ParallelFibers).
     */
    @TruffleBoundary
    public Object fifoLoop() { return fifoLoop(true); }

    /** The native loop's thread, per boundary: steps fibers in place (see {@link #step}). */
    /** This thread handed its loop off during the step it is finishing. */
    /** The native loop's own queue on this thread (fibers it took from the ready set). */

    /**
     * A fiber stepped in place reached a call that pins its thread (a native with a callback that may
     * park, a blocking call): the FIBER keeps this thread for the rest of its step, and the scheduler's
     * loop continues on a new one. Nothing yields, so no caller has to propagate anything. When this
     * thread comes back to the loop there is one loop thread too many, and one that may retire does.
     */
    @TruffleBoundary
    public static void handOffScheduler() {
        Here h = here();
        Boundary b = h.inNativeLoop;
        Carrier c = h.currentCarrier;
        Task t = c == null ? null : c.current;
        if (b == null || t == null || t.owner != b) return;
        HandlerChainRegistry.EffectState es = HandlerChainRegistry.state();
        es.inlineFiber = false;                        // once per step: this thread is the fiber's now
        t.handedOff = true;
        h.handedOff = true;
        ArrayDeque<Task> mine = h.loopQueue;      // what this loop took and has not run: back to the others
        if (mine != null && !mine.isEmpty()) {
            lock(b);
            try { for (Task q; (q = mine.pollFirst()) != null; ) { if (q.held) { q.held = false; b.held--; } b.ready.addLast(q); } }
            finally { unlock(b); }
        }
        TaskMachine m = t.machine;
        b.extraLoops.add(com.mezze.interpreter.nodes.builtin.effects.ThreadNatives.startWith(() -> {
            try { m.fifoLoop(false); }
            catch (Throwable e) { if (b.failure == null) b.failure = e; wakeAll(b); }
        }, true, b.body.chain, b.body.scope, b));
    }

    /** At the end of a native-loop scheduler: wait for the loop threads hand-offs started. */
    @TruffleBoundary
    public void joinExtraLoops() {
        Boundary b = scheduling("fifo");
        java.util.List<com.mezze.interpreter.nodes.builtin.effects.ThreadNatives.MezzeThread> ts;
        synchronized (b.extraLoops) { ts = new ArrayList<>(b.extraLoops); }
        for (var th : ts) {
            try { com.mezze.interpreter.nodes.builtin.effects.ThreadNatives.joinThread(th); } catch (Throwable ignored) { /* recorded in b.failure */ }
        }
    }

    /** {@code anchor}: a thread whose caller waits for the loop to end (the `schedule` function's own,
     *  one a `Threads` performer started); it never retires. */
    @TruffleBoundary
    public Object fifoLoop(boolean anchor) {
        Boundary b = scheduling("fifo");
        Here h = here();
        Boundary prevLoop = h.inNativeLoop;
        h.inNativeLoop = b;
        try { return fifoLoopIn(b, anchor, h); } finally { h.inNativeLoop = prevLoop; }
    }

    private Object fifoLoopIn(Boundary b, boolean anchor, Here h) {
        if (LOCK_DEBUG) WORKERS.add(Thread.currentThread());
        ArrayDeque<Task> queue = new ArrayDeque<>();
        ArrayDeque<Task> prevQueue = h.loopQueue;
        h.loopQueue = queue;
        b.loopQueues.add(queue);
        try { return fifoLoopRun(b, anchor, queue, h); }
        finally { b.loopQueues.remove(queue); h.loopQueue = prevQueue; }
    }

    private Object fifoLoopRun(Boundary b, boolean anchor, ArrayDeque<Task> queue, Here h) {
        long spins = 0;
        while (true) {
            Task t;
            lock(b);
            try {
                drainInbox(b);
                wakeParked(b, HandlerChainRegistry.state());
                Task r;
                int took = 0;
                while ((r = b.ready.pollFirst()) != null) {
                    if (!r.held) { r.held = true; b.held++; }
                    queue.addLast(r);
                    took++;
                }
                if (queue.isEmpty()) stealInto(b, queue);
                else if (took > 1 && !b.idlers.isEmpty()) wakeOne(b);   // more here than this thread runs next: one idle loop may steal
                t = queue.pollFirst();
            } finally { unlock(b); }
            if (LOCK_DEBUG && (++spins % 100_000) == 0) {
                System.err.println("[fiber-fifo] " + Thread.currentThread() + " turn " + spins + ": next=" + (t == null ? "none" : t + " id=" + t.id + " state=" + t.state + " inStep=" + t.inStep + " requeue=" + t.requeue)
                    + " | live=" + b.live + " held=" + b.held + " running=" + b.running + " ready=" + b.ready.size() + " parked=" + b.parked.size()
                    + " body=" + b.body.state + " teardown=" + b.teardownRounds + " abandoning=" + b.abandoning);
                for (Task pt : b.parked) System.err.println("     parked " + pt + " id=" + pt.id + " state=" + pt.state + " on " + describe(pt.parkedOn));
            }
            if (t != null) {
                step(t);
                if (h.handedOff) {                       // the loop has a new thread: one of us is now surplus
                    h.handedOff = false;
                    lock(b);
                    try { b.surplus++; } finally { unlock(b); }
                }
                if (!anchor && b.surplus > 0) {
                    boolean retire = false;
                    lock(b);
                    try { if (b.surplus > 0) { b.surplus--; retire = true; } } finally { unlock(b); }
                    if (retire) {
                        lock(b);
                        try {
                            for (Task q; (q = queue.pollFirst()) != null; ) { if (q.held) { q.held = false; b.held--; } if (q.state == RUNNABLE && !b.ready.contains(q)) b.ready.addLast(q); }
                        } finally { unlock(b); }
                        wakeOne(b);
                        return MezzeRecord.empty();
                    }
                }
                continue;
            }
            if (awaitReady(b)) {
                if (LOCK_DEBUG) System.err.println("[fiber-fifo] " + Thread.currentThread() + " sees Finished: live=" + b.live + " held=" + b.held + " running=" + b.running + " body=" + b.body.state);
                return MezzeRecord.empty();
            }
        }
    }

    /**
     * Nothing is ready: wait until something is (`Woke`), or report `Finished` once the body and
     * every fiber have ended. After the body ends, fibers still parked are cancelled
     * (`CancelScopeTeardown`, at most {@link #TEARDOWN_ROUNDS} times) so their cleanup runs when
     * stepped. A wait nothing can ever satisfy is the deadlock error.
     */
    @TruffleBoundary
    public Object waitForReady() {
        return awaitReady(scheduling("wait_for_ready")) ? noPayload("FiberFinished") : noPayload("FiberWoke");
    }

    /** {@link #waitForReady}'s answer as a boolean — true when everything has ended. The native loop
     *  uses this, never an identity test on the cached variant (two threads may each make one). */
    private boolean awaitReady(Boundary b) {
        HandlerChainRegistry.EffectState es = HandlerChainRegistry.state();
        Thread me = Thread.currentThread();
        long idleSince = LOCK_DEBUG ? System.nanoTime() : 0;
        while (true) {
            long wait;
            if (LOCK_DEBUG && System.nanoTime() - idleSince > 2_000_000_000L) {
                idleSince = System.nanoTime();
                System.err.println("[fiber-wait] " + me + " idle 2s: live=" + b.live + " held=" + b.held + " running=" + b.running
                    + " parked=" + b.parked.size() + " ready=" + b.ready.size() + " inbox=" + b.inbox.size()
                    + " signalled=" + b.signalled.size() + " body=" + b.body.state + " teardown=" + b.teardownRounds);
                for (Task pt : b.parked) System.err.println("   parked " + pt + " state=" + pt.state + " on " + describe(pt.parkedOn) + " held=" + pt.held + " inStep=" + pt.inStep);
            }
            lock(b);
            try {
                drainInbox(b);
                wakeParked(b, es);
                if (!b.ready.isEmpty()) return false;
                boolean bodyEnded = b.body.state == DONE || b.body.state == FAILED;
                if (b.held > 0) {
                    // another scheduler thread holds fibers it has taken and will step: nothing to decide here,
                    // unless this is a native loop and one of those fibers waits in another loop's queue
                    if (here().inNativeLoop == b && stealable(b)) return false;
                } else if (b.running == 0 && b.parked.isEmpty()) {
                    if (b.live == 0) return true;
                    throw new MezzeGuestException("the scheduler dropped " + b.live + " fiber(s): "
                        + (bodyEnded ? "" : "the perform's body included; ")
                        + "none is ready, running or parked, so nothing would ever run them again");
                }
                else if (bodyEnded && b.running == 0 && !b.parked.isEmpty()) {
                    if (!b.abandoning && b.teardownRounds++ < TEARDOWN_ROUNDS) {
                        Object cancelled = parkCancelled(scopeTeardown());
                        for (Task t : new ArrayList<>(b.parked)) { removeParked(b, t); deliver(b, t, cancelled); }
                        continue;
                    }
                    if (b.failure == null) b.failure = new MezzeGuestException(
                        "scope teardown: " + b.parked.size() + " fiber(s) kept parking after being cancelled "
                        + TEARDOWN_ROUNDS + " times — a fiber's cleanup must not wait on the scope it is leaving");
                    abandonParked(b);
                    continue;
                }
                if (b.held == 0 && b.running == 0 && b.inbox.isEmpty()) {
                    // Nothing runs anywhere and nothing is ready: the one provable deadlock is every parked
                    // fiber waiting on an empty set. Anything else waits for an event ("never guess").
                    boolean allUnsatisfiable = true;
                    for (Task t : b.parked) if (!unsatisfiable(t.parkedOn)) { allUnsatisfiable = false; break; }
                    if (allUnsatisfiable) {
                        StringBuilder sb = new StringBuilder("deadlock: ").append(b.parked.size())
                            .append(b.parked.size() == 1 ? " task is parked" : " tasks are parked")
                            .append(" on an empty wait set, which nothing can ever satisfy —");
                        for (Task t : b.parked) sb.append(' ').append(t).append(" on ").append(describe(t.parkedOn));
                        if (b.failure == null) b.failure = new MezzeGuestException(sb.toString());
                        abandonParked(b);
                        continue;
                    }
                }
                // Wait for a signal, a new ready fiber, the nearest deadline, or the plain-predicate poll.
                wait = !b.plain.isEmpty() ? b.pollNanos : 1_000_000L;
                if (!b.plain.isEmpty()) b.pollNanos = Math.min(b.pollNanos * 2, 20_000_000L);
                Task soonest = b.deadlines.peek();
                if (soonest != null) wait = Math.max(1_000L, Math.min(wait, soonest.deadlineAt - System.nanoTime()));
                b.idlers.add(me);
                b.idler = me;
            } finally { unlock(b); }
            try {
                if (b.inbox.isEmpty() && b.signalled.isEmpty()) {
                    Task outer = currentTask();
                    if (outer != null && outer.owner != b && outer.carrier != null && outer.carrier.truffleContext != null) {
                        // This loop runs INSIDE a task of another scheduler (`perform LoomAsync` in a
                        // CoopAsync task): park that task through its own machine, so its siblings take
                        // their turns — one of them may be what a fiber here waits on.
                        long until = System.nanoTime() + wait;
                        outer.machine.park(new ParkRequest((java.util.function.BooleanSupplier) () ->
                            !b.inbox.isEmpty() || !b.signalled.isEmpty() || !b.ready.isEmpty() || System.nanoTime() - until >= 0));
                    } else {
                        LockSupport.parkNanos(this, wait);
                    }
                }
            } finally {
                b.idlers.remove(me);
                if (b.idler == me) b.idler = null;
            }
        }
    }

    /** A fiber is stepped IN PLACE, on the scheduler's own thread — no handoff. Before a call that would
     *  pin the thread it hands the scheduler's loop to a new thread ({@link #handOffScheduler}) and
     *  keeps this one, so a blocking park never holds the scheduler. `MEZZE_FIBER_INLINE=0` steps every fiber on a carrier (A/B only). */
    private static final boolean FIBER_INLINE = com.mezze.interpreter.bytecode.BytecodeCompiler.BDSL_PARK   // stepping in place IS suspending: without BDSL, every park blocks
        && !"0".equals(System.getenv("MEZZE_FIBER_INLINE"));

    private Object stepInline(Boundary b, Task t, Here h) {
        Carrier me = h.schedCarrier;
        if (me == null) { me = new Carrier(Thread.currentThread()); h.schedCarrier = me; }
        Carrier prevCarrier = h.currentCarrier;
        h.currentCarrier = me;
        t.state = RUNNING;
        t.carrier = me;
        HandlerChainRegistry.EffectState es = me.es;
        Task prevCurrent = me.current;
        Object prevTask = es.currentTask;
        // Count from zero, as on a fresh carrier: the scheduler's own frames below (`run_fibers` is a
        // native with callbacks; the perform's Handle) are not the fiber's — its suspension and its
        // aborts unwind only ITS roots, up to this step.
        int prevPins = es.pins;
        int prevHandles = es.bdslHandleDepth;
        boolean prevInline = es.inlineFiber;
        es.pins = 0;
        es.bdslHandleDepth = 0;
        es.inlineFiber = true;
        me.current = t;
        es.currentTask = t;
        Object[] prev = HandlerChainRegistry.installTaskChain(es, t.chain);
        Object prevScope = HandlerChainRegistry.installScopeVar(es, t.scope);
        boolean suspended = false;
        try {
            Object r;
            if (t.leaf != null) {
                com.oracle.truffle.api.bytecode.ContinuationResult leaf = t.leaf;
                Object d = t.deliver;
                t.leaf = null; t.deliver = null; t.parkedOn = null;
                if (d == ABANDON) throw new BoundaryAbandoned();
                if (t.pushes != null) { HandlerChainRegistry.reattachTaskPushes(es, t.pushes); t.pushes = null; }
                r = resumeChain(t, leaf, d);
            } else {
                r = callWith(t.thunk, MezzeRecord.empty());
            }
            suspended = runToParkOrEnd(t, r);
            if (suspended) t.pushes = HandlerChainRegistry.detachTaskPushes(es);
        } catch (MachineClosed closed) {
            throw closed;
        } catch (Throwable e) {
            t.failure = e;
            t.state = FAILED;
        } finally {
            es.currentTask = prevTask;
            es.pins = prevPins;
            es.bdslHandleDepth = prevHandles;
            es.inlineFiber = prevInline;
            t.handedOff = false;
            me.current = prevCurrent;
            HandlerChainRegistry.restoreScopeVar(es, prevScope);
            HandlerChainRegistry.restoreTaskChain(prev);
            h.currentCarrier = prevCarrier;
        }
        t.carrier = null;
        if (!suspended) {
            lock(b);
            try { b.live--; } finally { unlock(b); }
            if (t.promise != null) {
                if (t.state == DONE) t.promise.complete(t.result); else settleFailed(b, t.promise, t.failure);
            } else if (t.state == FAILED && b.failure == null) {
                b.failure = t.failure;
            }
            return t.state == DONE ? fiberStep("FiberDone", null) : fiberStep("FiberFailed", AsyncNatives.failureValue(t.failure));
        }
        return fiberStep("FiberParked", null);
    }

    /** The payload-free results, made once: values are immutable, and a lookup of the tag by name
     *  on every step was a hash-map read per scheduling turn (JFR, ParallelFibers spawn+await). */
    private static final java.util.concurrent.ConcurrentHashMap<String, Object> NO_PAYLOAD = new java.util.concurrent.ConcurrentHashMap<>();

    private static Object fiberStep(String tag, Object err) {
        if (err == null) return noPayload(tag);
        var registry = MezzeVariant.TagRegistry.getGlobal();
        return MezzeVariant.singlePayload(registry, registry.getOrCreateTag(tag), MezzeRecord.fromFields(new String[]{"err"}, new Object[]{err}));
    }

    private static Object fiberWait(String tag) { return noPayload(tag); }

    private static volatile Object FIBER_PARKED, FIBER_DONE, FIBER_BUSY, FIBER_WOKE, FIBER_FINISHED;   // racy init makes equal twins: never compared by identity
    private static Object noPayload(String tag) {
        // The five tags this machine answers with, in plain static fields (no map read at all).
        switch (tag) {
            case "FiberParked": { Object v = FIBER_PARKED; if (v == null) FIBER_PARKED = v = makeNoPayload(tag); return v; }
            case "FiberDone": { Object v = FIBER_DONE; if (v == null) FIBER_DONE = v = makeNoPayload(tag); return v; }
            case "FiberBusy": { Object v = FIBER_BUSY; if (v == null) FIBER_BUSY = v = makeNoPayload(tag); return v; }
            case "FiberWoke": { Object v = FIBER_WOKE; if (v == null) FIBER_WOKE = v = makeNoPayload(tag); return v; }
            case "FiberFinished": { Object v = FIBER_FINISHED; if (v == null) FIBER_FINISHED = v = makeNoPayload(tag); return v; }
            default: return NO_PAYLOAD.computeIfAbsent(tag, TaskMachine::makeNoPayload);
        }
    }
    private static Object makeNoPayload(String tag) {
        var registry = MezzeVariant.TagRegistry.getGlobal();
        return MezzeVariant.noPayload(registry, registry.getOrCreateTag(tag));
    }

    // ---------------------------------------------------------------- the baton

    /** Hand {@code t} the baton: on its carrier (assigned from the pool on its first run). The
     *  caller does not wait; the task's carrier runs until it parks or ends and then dispatches. */
    private void give(Task t) {
        t.state = RUNNING;
        t.owner.pollNanos = 50_000L;
        t.owner.idleSince = 0;
        t.owner.stallReported = false;
        Carrier c = t.carrier;
        if (c == null) {
            c = t.owner.userland ? userlandIdle.pollFirst() : idle.pollFirst();
            if (c == null) { if (env == null) env = com.mezze.interpreter.runtime.MezzeContext.get(null).getEnv(); c = new Carrier(env); c.thread.start(); }
            t.carrier = c;
            if (LOCK_DEBUG) WORKERS.add(c.thread);
            t.turn = TURN_TASK;
            c.assigned = t;
            LockSupport.unpark(c.thread);
        } else {
            t.turn = TURN_TASK;
            LockSupport.unpark(c.thread);
        }
    }

    /** Carrier side: run the task's thunk to completion under the task's handler chain. */
    private void execute(Task t) {
        Carrier me = t.carrier;
        HandlerChainRegistry.EffectState es = me.es;
        me.current = t;
        es.currentTask = t;
        Object[] prev = HandlerChainRegistry.installTaskChain(es, t.chain);
        Object prevScope = HandlerChainRegistry.installScopeVar(es, t.scope);
        boolean suspended = false;
        try {
            Object r;
            if (t.leaf != null) {                      // BDSL: resume the parked chain with its outcome
                com.oracle.truffle.api.bytecode.ContinuationResult leaf = t.leaf;
                Object d = t.deliver;
                t.leaf = null; t.deliver = null; t.parkedOn = null;
                if (d == ABANDON) throw new BoundaryAbandoned();
                if (t.pushes != null) { HandlerChainRegistry.reattachTaskPushes(es, t.pushes); t.pushes = null; }
                r = resumeChain(t, leaf, d);
            } else {
                r = callWith(t.thunk, MezzeRecord.empty());
            }
            suspended = runToParkOrEnd(t, r);
            if (suspended) t.pushes = HandlerChainRegistry.detachTaskPushes(es);
        } catch (MachineClosed closed) {
            throw closed;
        } catch (Throwable e) {
            t.failure = e;
            t.state = FAILED;
        } finally {
            es.currentTask = null;
            HandlerChainRegistry.restoreScopeVar(es, prevScope);
            HandlerChainRegistry.restoreTaskChain(prev);
        }
        Boundary b = t.owner;
        Carrier mine = t.carrier;
        t.carrier = null;
        if (suspended) {
            // parked (or re-queued by a yield) holding its continuation, not this thread
        } else if (t.promise != null) {
            if (t.state == DONE) t.promise.complete(t.result); else settleFailed(b, t.promise, t.failure);
        } else if (t.state == FAILED && b.failure == null) {
            b.failure = t.failure;                     // the body's failure is the perform's, rethrown on the entry thread
        }
        if (b.userland) {
            lock(b);
            try { if (!suspended) b.live--; } finally { unlock(b); }
            userlandIdle.addFirst(mine);
        } else {
            idle.addFirst(mine);                       // LIFO, so dispatch hands THIS carrier the next fresh task: no thread switch at all
        }
        if (b.userland) { me.current = null; handBack(t); return; }
        Object[] bodyChain = HandlerChainRegistry.installTaskChain(es, b.body.chain);   // the step's Mezze calls (predicates, the stall report) see the boundary's handlers
        try {
            dispatch(b, null, es);
        } finally {
            HandlerChainRegistry.restoreTaskChain(bodyChain);
            me.current = null;
        }
    }

    /**
     * {@code cont.park} on the running task's carrier: hand the baton back with the request
     * and block until the driver delivers the outcome. Called from the `cont-park` root.
     */
    /** `cont.park`: under BDSL suspension, on one of the machine's own carriers, the request is
     *  RETURNED, and the op body's root and every propagating call site above it yield it to
     *  {@link #execute}, which parks the task without holding a thread. Otherwise the carrier
     *  blocks ({@link #park}). */
    @TruffleBoundary
    public Object parkOrSuspend(ParkRequest request) {
        if (com.mezze.interpreter.bytecode.BytecodeCompiler.BDSL_PARK && HandlerChainRegistry.canYieldPark()) {
            // A predicate that already holds: nothing to wait for and nothing to suspend, as the
            // carrier path's own pre-check. `yield_now` must always give the others a turn.
            if (!isYield(request) && request.on instanceof MezzeVariant on0 && on0.getTag() == tagOnPredicates()) {
                int now = readyIndex(request);
                if (now >= 0) return parkReady(now);
            }
            HandlerChainRegistry.EffectState es = HandlerChainRegistry.state();
            Task t = (Task) es.currentTask;
            Task child = inlineChild(t.owner, request);
            if (child != null) {
                // The carrier machine's inline child, without the handoff: the awaited task runs here,
                // nested on this carrier; if it ends, the parent's wait already holds.
                boolean userland = t.owner.userland;
                Here h = userland ? here() : null;
                if (userland) h.inlineDepth++;
                boolean childSuspended;
                try { childSuspended = runInlineBdsl(t, child, es); }
                finally { if (userland) h.inlineDepth--; }
                if (userland) finishInlineChild(t.owner, child, childSuspended);
                if (!childSuspended) {
                    int which = readyIndex(request);
                    if (which >= 0) return parkReady(which);
                }
            }
            if (BDSL_DEBUG) debugYield();
            return request;
        }
        return park(request);
    }

    @TruffleBoundary
    public Object park(ParkRequest request) {
        Task t = currentTask();
        if (t == null) return parkForeign(request);
        Boundary b = t.owner;
        if (b.abandoning) throw new BoundaryAbandoned();   // a task that swallowed its abandonment and parked again
        Task child = b.userland ? null : inlineChild(b, request);   // userland: only the BDSL path, which keeps its books
        if (child != null) {
            // Zero handoffs: the awaited task runs on THIS carrier, nested above the awaiter. The
            // awaiter could not have run before it anyway (it waits for exactly this task), and a
            // sole runnable is the only pick FIFO could make, so nothing observable changes.
            runInline(t, child);
            if (b.abandoning) throw new BoundaryAbandoned();
            int which = readyIndex(request);
            if (which >= 0) return parkReady(which);
            // (the child settled its promise, so this is unreachable; fall through to a real park)
        }
        boolean yield = isYield(request);
        if (!yield) { Object c = takePendingCancel(b, t); if (c != null) return c; }
        HandlerChainRegistry.EffectState es = t.carrier.es;
        if (t.carrier.truffleContext == null) return parkInPlace(t, request);   // a fiber stepped on its scheduler's thread
        if (!yield && request.on instanceof MezzeVariant on0 && on0.getTag() == tagOnPredicates()) {
            // A predicate that already holds: nothing to wait for, return without a dispatch, the way
            // a thread-per-task performer's park does. (A promise wait is not re-checked here: the
            // stdlib's `await` inspects the promise before it parks.) `yield_now` is the one park that
            // must always give the others a turn; it is handled below.
            int now = readyIndex(request);
            if (now >= 0) return parkReady(now);
        }
        t.parkedOn = request;
        t.turn = TURN_DRIVER;
        t.parkEpoch++;
        t.signalled = false;
        t.waitOn = false;
        if (yield) {                                   // ready by construction: straight behind the others, no parked-list round trip
            t.deliver = parkReady(0);
            lock(b);
            try { t.state = RUNNABLE; b.ready.addLast(t); } finally { unlock(b); }
        } else {
            lock(b);
            try {
                Object c = t.pendingCancel;            // a cancel that came after the check above, before PARKED
                if (c != null) { t.pendingCancel = null; t.parkedOn = null; return parkCancelled(c); }
                t.state = PARKED; addParked(b, t, request);
            } finally { unlock(b); }
            // The event may have landed between the pre-check and the registration (a foreign thread
            // settling the promise, a signal on the queue): nobody will signal again, so look once more.
            // UNDER THE LOCK and only while still parked: once registered, a scheduler thread may be
            // re-checking this same wait (tryWake), and a check can TAKE what it tests for (`recv`
            // takes the item into its slot, `try_lock` the lock). Two checks at once took two items
            // and the slot kept one: the other was lost and a later `recv` waited for ever.
            lock(b);
            try {
                if (t.state == PARKED) {                   // not woken by another thread meanwhile
                    int nowReady = recheck(t, request);
                    if (nowReady >= 0) {
                        removeParked(b, t);
                        t.state = RUNNING;
                        t.parkedOn = null;
                        return parkReady(nowReady);
                    }
                }
            } finally { unlock(b); }
        }
        if (b.userland) {
            // A fiber that cannot suspend (a pinned native between the park and its boundary) keeps
            // its carrier: control goes back to the scheduler, and its next `step` hands it the turn.
            handBack(t);
            awaitTurn(t, TURN_TASK, this);
        } else {
            boolean sameChain = HandlerChainRegistry.installedTaskChain(es) == b.body.chain;
            Object[] prev = sameChain ? null : HandlerChainRegistry.installTaskChain(es, b.body.chain);
            Task next;
            try { next = dispatch(b, t, es); } finally { if (prev != null) HandlerChainRegistry.restoreTaskChain(prev); }
            if (next != t) awaitTurn(t, TURN_TASK, this);   // someone else holds the baton: wait for it to come back
        }
        // next == t: woken at once (yield_now, a settled promise) — no park, no handoff
        Object d = t.deliver;
        t.deliver = null;
        t.parkedOn = null;
        if (d == ABANDON) throw new BoundaryAbandoned();
        return d;
    }

    /**
     * A Java-level wait reached by a fiber stepped IN PLACE (a native not marked as a suspension
     * point, so the fiber did not move to a carrier first). The scheduler's thread cannot be handed
     * to anyone, so: a wait another thread or the clock ends is waited for here; a wait only a
     * sibling fiber could end would never end, and is reported instead of hanging.
     */
    private Object parkInPlace(Task t, ParkRequest request) {
        // A fiber stepped in place reached a wait under a pin (a host-level wait: a sleep, a lock, a
        // latch, a promise, a park in a native's callback). The scheduler's loop moves to another
        // thread, and the fiber waits on this one AS A PARKED TASK: wakeups, cancels, teardown and the
        // deadlock verdict all see it; its outcome comes straight back here.
        if (!t.handedOff) handOffScheduler();
        Boundary b = t.owner;
        t.parkedOn = request;
        t.parkEpoch++;
        t.signalled = false;
        t.waitOn = false;
        t.blockedDeliver = null;
        t.blockedThread = Thread.currentThread();
        lock(b);
        try {
            Object c = t.pendingCancel;                // a cancel that came before this wait
            if (c != null) { t.pendingCancel = null; t.blockedThread = null; t.parkedOn = null; return parkCancelled(c); }
            b.running--;                               // waiting, not running: a verdict may now be taken
            t.state = PARKED;
            addParked(b, t, request);
            int now = recheck(t, request);             // the registration race, as in park()
            if (now >= 0 && t.state == PARKED) { removeParked(b, t); deliver(b, t, parkReady(now)); }
        } finally { unlock(b); }
        wakeOne(b);                                    // the verdict may have changed
        Object d;
        try {
            while ((d = t.blockedDeliver) == null) {
                if (closing) throw new MachineClosed();
                LockSupport.parkNanos(this, 1_000_000L);
            }
        } finally {
            lock(b);
            try {
                if (t.state == PARKED) { removeParked(b, t); b.running++; t.state = RUNNING; }   // left without an outcome (closing)
                t.blockedThread = null;
            } finally { unlock(b); }
            t.blockedDeliver = null;
            t.parkedOn = null;
        }
        if (d == ABANDON) throw new BoundaryAbandoned();
        return d;
    }

    /**
     * `cont.park` on a thread the machine does not drive — a Loom task, an HTTP handler, a
     * polyglot callback — that is running under a cont-capable perform (the handler is in its
     * chain). The park is posted to that boundary's inbox and this thread blocks until the
     * machine delivers the outcome; the boundary's own tasks keep taking turns meanwhile, and the
     * scheduler step evaluates this park's wait set like any other (under this thread's chain).
     * The foreign thread is concurrent with the carriers by nature — it already was.
     */
    private Object parkForeign(ParkRequest request) {
        Boundary b = boundaryOfForeignThread();
        if (b == null) throw new MezzeGuestException(
            "cont.park outside a cooperative task: a park needs a cont-capable `perform` (one whose "
            + "performer mentions `cont`) somewhere above it on this thread");
        if (b.ended) throw new BoundaryAbandoned();
        ForeignPark fp = new ForeignPark(request, HandlerChainRegistry.snapshotHandlerChainEntries());
        b.inbox.add(fp);
        if (b.ended && b.inbox.remove(fp)) throw new BoundaryAbandoned();   // ended meanwhile, before it drained us
        wakeIdler(b);
        long deadline = 0;
        Object d;
        while ((d = fp.deliver) == null) {
            if (closing) throw new MachineClosed();
            if (spinNanos > 0) {
                long now = System.nanoTime();
                if (deadline == 0) deadline = now + spinNanos;
                if (now < deadline) { Thread.onSpinWait(); continue; }
            }
            LockSupport.park(fp);
            if (Thread.interrupted()) {
                // This thread was cancelled (a thread-per-task promise's cancel, a context close): stop
                // waiting, as a blocked thread-per-task wait does. Spinning on the flag would never end.
                withdrawForeign(b, fp);
                Thread.currentThread().interrupt();
                throw new java.util.concurrent.CancellationException("cancelled while parked");
            }
        }
        if (d == ABANDON) throw new BoundaryAbandoned();
        return d;
    }

    /** A foreign park that stops waiting takes itself out of the boundary: from the inbox, or (userland,
     *  under the lock) from the parked tasks. The Java machine's parked list is the baton holder's alone;
     *  there a drained park stays until the boundary wakes or abandons it, which reaches no thread. */
    private static void withdrawForeign(Boundary b, ForeignPark fp) {
        if (b.inbox.remove(fp) || !b.userland) return;
        lock(b);
        try {
            Task t = fp.task;
            if (t != null && t.state == PARKED && t.parkedIndex >= 0) removeParked(b, t);
        } finally { unlock(b); }
    }

    /** Userland: the boundary's `run_fibers` has returned. A foreign thread still parked on it (or
     *  about to be) would wait for ever, and a context close would wait for that thread: each gets
     *  {@link #ABANDON}. */
    private static void endForeignParks(Boundary b) {
        b.ended = true;
        lock(b);
        try {
            for (Task t : new ArrayList<>(b.parked)) if (t.foreign != null) { removeParked(b, t); deliver(b, t, ABANDON); }
            for (java.util.Iterator<Object> it = b.inbox.iterator(); it.hasNext(); ) {
                if (it.next() instanceof ForeignPark fp) { it.remove(); fp.deliver = ABANDON; LockSupport.unpark(fp.thread); }
            }
        } finally { unlock(b); }
    }

    /**
     * The inline-child fast path's precondition: the request waits on exactly one promise, that
     * promise is settled by a task of this boundary that has not started (no thunk run yet, no
     * suspended leaf: a task that yielded keeps its thunk, and re-running it would run it twice), that task is the ONLY
     * runnable one, and nothing is waiting in the inbox ahead of it.
     */
    private Task inlineChild(Boundary b, ParkRequest request) {
        if (b.userland) return inlineChildUnderNativeLoop(b, request);
        if (!(request.on instanceof MezzeVariant on) || on.getTag() != tagOnPromises()) return null;
        if (b.ready.size() != 1 || !b.inbox.isEmpty()) return null;
        Object payload = on.getPayloadFieldByName("ids");
        if (seqSize(payload) != 1) return null;
        MezzePromise p = promiseOf(seqAt(payload, 0));
        if (p.isDone() || !(p.machineTask instanceof Task c)) return null;
        if (c.state != RUNNABLE || c.carrier != null || c.thunk == null || c.leaf != null || b.ready.peekFirst() != c) return null;
        b.ready.pollFirst();
        return c;
    }

    /**
     * The inline child for a userland boundary, ONLY under the native FIFO loop (a scheduler written in
     * Mezze picks its own order; the machine never runs a fiber behind its back): a fiber stepped in
     * place awaits exactly one promise, of a fiber that has not started and is the FIRST ready one, with
     * nothing left in this loop thread's own queue. FIFO would pick that fiber next on this thread, so
     * running it here, nested in the awaiter's step, changes nothing observable — and saves the
     * awaiter's park, its re-queue and its resume. Marked in-step so another loop thread's `step` of
     * it is `Busy` meanwhile. Returns null when any condition fails.
     */
    /** Inline children nest on the Java stack (a child awaiting its own fresh child runs inside it); past
     *  this depth the awaiter parks the ordinary way, so a deep spawn-await chain cannot overflow it. */
    private static final int MAX_INLINE_DEPTH = 64;

    private Task inlineChildUnderNativeLoop(Boundary b, ParkRequest request) {
        Here h = here();
        if (!FIBER_INLINE || h.inNativeLoop != b || h.inlineDepth >= MAX_INLINE_DEPTH) return null;
        if (!(request.on instanceof MezzeVariant on) || on.getTag() != tagOnPromises()) return null;
        Object payload = on.getPayloadFieldByName("ids");
        if (seqSize(payload) != 1) return null;
        MezzePromise p = promiseOf(seqAt(payload, 0));
        if (p.isDone() || !(p.machineTask instanceof Task c) || c.owner != b) return null;
        ArrayDeque<Task> mine = h.loopQueue;
        lock(b);
        try {
            if (mine != null && !mine.isEmpty()) return null;
            // FRONT of the ready queue, not its only entry (2026-12-23): `join` spawns two tasks and awaits the first,
            // so two were ready and the await parked — the work-stealing loop then woke a second worker for a task
            // that costs less than the wake (asyncsurface row 3: join of two tasks 1.85 us against spawn+await
            // 0.19). FIFO runs the front task next either way; what moves is only whether the awaiter resumes
            // before or after the tasks queued behind it, which another loop thread may take at any moment anyway
            // (the native loop is multi-worker and steals). The Java CoopAsync machine keeps the sole-ready rule.
            if (b.ready.peekFirst() != c || !b.inbox.isEmpty()) return null;
            if (c.state != RUNNABLE || c.carrier != null || c.thunk == null || c.leaf != null || c.inStep || c.held) return null;
            b.ready.pollFirst();
            c.inStep = true;
            return c;
        } finally { unlock(b); }
    }

    /** Run {@code child} to completion (or until it parks and is later resumed on this same
     *  carrier) nested on {@code parent}'s carrier; settle its promise. No dispatch afterwards:
     *  the parent continues at once. */
    private void runInline(Task parent, Task child) {
        child.state = RUNNING;
        Carrier me = parent.carrier;
        child.carrier = me;                            // a nested park/resume uses this carrier's thread
        HandlerChainRegistry.EffectState es = me.es;
        me.current = child;
        Object[] prev = HandlerChainRegistry.installTaskChain(es, child.chain);
        Object prevScope = HandlerChainRegistry.installScopeVar(es, child.scope);
        try {
            child.result = callWith(child.thunk, MezzeRecord.empty());
            child.state = DONE;
        } catch (MachineClosed closed) {
            throw closed;
        } catch (Throwable e) {
            child.failure = e;
            child.state = FAILED;
        } finally {
            HandlerChainRegistry.restoreScopeVar(es, prevScope);
            HandlerChainRegistry.restoreTaskChain(prev);
            me.current = parent;
        }
        child.carrier = null;
        if (child.state == DONE) child.promise.complete(child.result); else settleFailed(child.owner, child.promise, child.failure);
    }

    /** Thrown through a parked carrier when its context is disposed, so the thread exits. */
    static final class MachineClosed extends RuntimeException {
        MachineClosed() { super("the task machine was shut down", null, false, false); }
    }

    /** Context disposal: wake every carrier so the pooled threads exit. */
    public void shutdown() {
        closing = true;
        for (Carrier c : allCarriers) {
            c.assigned = POISON;
            LockSupport.unpark(c.thread);
        }
        for (Carrier c : allCarriers) {
            try { c.thread.join(200); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }
    }

    // ---------------------------------------------------------------- wakes

    static final long PLAIN_SCAN_NANOS = 100_000L;

    /**
     * Wake what can be woken, in time proportional to what HAPPENED, not to what is parked: the
     * tasks a wait queue or a promise signalled, the deadlines that have passed, and — on the
     * amortised schedule — the plain predicates, which are polls.
     */
    private boolean wakeParked(Boundary b, HandlerChainRegistry.EffectState es) {
        boolean any = false;
        Task t;
        while ((t = b.signalled.poll()) != null) {
            if (t.state != PARKED || t.owner != b) continue;   // woke or re-parked since: stale
            t.signalled = false;
            if (tryWake(b, t, es)) any = true;
        }
        if (b.deadlines.isEmpty() && b.plain.isEmpty()) return any;   // nothing timed or polled: no clock read (a vDSO call per turn on SVM)
        long now = System.nanoTime();
        while ((t = b.deadlines.peek()) != null && t.deadlineAt - now <= 0) {
            b.deadlines.poll();
            if (t.state != PARKED || t.owner != b || t.deadlineAt == 0) continue;   // stale entry
            if (tryWake(b, t, es)) any = true;
        }
        if (!b.plain.isEmpty() && (b.ready.isEmpty() || now - b.lastPlainScan >= Math.max(PLAIN_SCAN_NANOS, 10 * b.lastPlainScanCost))) {
            long scanStart = now;
            for (int i = 0; i < b.plain.size(); ) {
                Task pt = b.plain.get(i);
                if (tryWake(b, pt, es)) any = true; else i++;   // a wake swap-removes pt from the plain list
            }
            long end = System.nanoTime(); b.lastPlainScan = end; b.lastPlainScanCost = end - scanStart;
        }
        return any;
    }

    /** Re-check one parked task; deliver and unindex it when its wait holds. */
    private boolean tryWake(Boundary b, Task t, HandlerChainRegistry.EffectState es) {
        // The parker's wait is re-checked HERE, on whatever thread runs this; a check that takes what
        // it tests for (`try_lock`) takes it for the parker, so for its length the parker is "current".
        Here h = here();
        Task prevWaking = h.waking;
        h.waking = t;
        int which;
        try { which = needsChain(t.parkedOn) ? readyIndexUnderChain(t, es) : readyIndex(t.parkedOn); }
        catch (ConditionWouldWait w) { which = -1; }      // it would wait: not yet (see ConditionWouldWait)
        finally { h.waking = prevWaking; }
        if (which < 0) return false;
        removeParked(b, t);
        deliver(b, t, parkReady(which));
        return true;
    }

    private int readyIndex(ParkRequest pr) {
        if (pr.on instanceof MezzePromise p) return p.isDone() ? 0 : -1;                                     // awaitPromiseOnCarrier
        if (pr.on instanceof java.util.function.BooleanSupplier host) return host.getAsBoolean() ? 0 : -1;   // javaWait
        if (!(pr.on instanceof MezzeVariant on)) throw new IllegalStateException("ParkOn is not a variant: " + pr.on);
        int tag = on.getTag();
        if (tag == tagImmediately()) return 0;          // yield_now: ready on the next turn, nothing to evaluate
        boolean onPromises = tag == tagOnPromises();
        Object payload = on.getPayloadFieldByName(onPromises ? "ids" : "fs");
        int n = seqSize(payload);
        if (onPromises) {
            for (int i = 0; i < n; i++) {
                if (promiseOf(seqAt(payload, i)).isDone()) return i;
            }
            return -1;
        }
        for (int i = 0; i < n; i++) {
            Object f = seqAt(payload, i);
            if (f == ContBinding.readyPredicate()) return i;    // `yield_now`: true by identity, no call
            Object r = callWith((MezzeFunction) f, MezzeRecord.empty());   // a wait_on predicate runs its test
            if (r instanceof Boolean b && b) return i;
        }
        return -1;
    }

    /** Only predicates run Mezze code and need the parker's handlers installed. */
    private static boolean needsChain(ParkRequest pr) {
        return pr.on instanceof MezzeVariant on && on.getTag() != tagImmediately() && on.getTag() != tagOnPromises() && !isYield(pr);
    }

    /** Index a parked task so every later event finds it without a scan: the master list, the plain
     *  list when it must be polled, the deadline heap when it has one, and the wait queues (a
     *  primitive's, or a promise's) that will signal it. */
    private static void addParked(Boundary b, Task t, ParkRequest pr) {
        t.parkedIndex = b.parked.size();
        b.parked.add(t);
        t.deadlineAt = deadlineOf(pr);
        if (t.deadlineAt != 0) b.deadlines.add(t);
        registerWaitQueues(t, pr);
        boolean opaqueHost = pr.on instanceof java.util.function.BooleanSupplier && !(pr.on instanceof QueueWait) && !(pr.on instanceof Deadline) && !(pr.on instanceof PromiseOrDeadline);
        if (hasPlainPredicate(pr) || opaqueHost) {
            t.plainIndex = b.plain.size();
            b.plain.add(t);
        }
    }

    private static long deadlineOf(ParkRequest pr) {
        if (pr.on instanceof Deadline d) return d.at;
        if (pr.on instanceof PromiseOrDeadline pd) return pd.at;
        if (pr.on instanceof QueueWait qw) return qw.at;
        if (pr.on instanceof MezzeVariant v && v.getTag() == tagOnPredicates()) {   // the soonest `deadline_after` among them
            Object payload = v.getPayloadFieldByName("fs");
            long at = 0;
            for (int i = 0, n = seqSize(payload); i < n; i++) {
                long d = ContBinding.deadlineOf(seqAt(payload, i));
                if (d != 0 && (at == 0 || d - at < 0)) at = d;
            }
            return at;
        }
        return 0;
    }

    /** Take a task out of every index (O(1) each; its deadline-heap entry is skipped when met). */
    private static void removeParked(Boundary b, Task t) {
        int i = t.parkedIndex;
        if (i >= 0) {
            int last = b.parked.size() - 1;
            Task moved = b.parked.get(last);
            b.parked.set(i, moved); moved.parkedIndex = i;
            b.parked.remove(last);
            t.parkedIndex = -1;
        }
        int j = t.plainIndex;
        if (j >= 0) {
            int last = b.plain.size() - 1;
            Task moved = b.plain.get(last);
            b.plain.set(j, moved); moved.plainIndex = j;
            b.plain.remove(last);
            t.plainIndex = -1;
        }
        t.deadlineAt = 0;
    }

    /** Register the task with every wait queue (a primitive's or a promise's) that will signal it. */
    private static void registerWaitQueues(Task t, ParkRequest pr) {
        Object on = pr.on;
        if (on instanceof QueueWait qw) { qw.queue.register(t); t.waitOn = true; return; }
        if (on instanceof MezzePromise p) { p.taskWaiters().register(t); return; }
        if (on instanceof PromiseOrDeadline pd) { pd.promise.taskWaiters().register(t); return; }
        if (!(on instanceof MezzeVariant v)) return;
        if (v.getTag() == tagOnPromises()) {
            Object payload = v.getPayloadFieldByName("ids");
            int n = seqSize(payload);
            for (int i = 0; i < n; i++) promiseOf(seqAt(payload, i)).taskWaiters().register(t);
            return;
        }
        if (v.getTag() != tagOnPredicates()) return;
        Object payload = v.getPayloadFieldByName("fs");
        int n = seqSize(payload);
        for (int i = 0; i < n; i++) {
            WaitQueue q = ContBinding.queueOf(seqAt(payload, i));
            if (q != null) { q.register(t); t.waitOn = true; }
        }
    }

    /** True when the wait set can never be satisfied: no promise, no predicate, no deadline. */
    private static boolean unsatisfiable(ParkRequest pr) {
        if (!(pr.on instanceof MezzeVariant on)) return false;
        if (on.getTag() == tagOnPromises()) return seqSize(on.getPayloadFieldByName("ids")) == 0;
        if (on.getTag() == tagOnPredicates()) return seqSize(on.getPayloadFieldByName("fs")) == 0;
        return false;
    }

    /** A plain predicate park: a Mezze function the machine can only poll (no queue, not READY). */
    private static boolean hasPlainPredicate(ParkRequest pr) {
        if (!(pr.on instanceof MezzeVariant on) || on.getTag() != tagOnPredicates()) return false;
        Object payload = on.getPayloadFieldByName("fs");
        int n = seqSize(payload);
        for (int i = 0; i < n; i++) {
            Object f = seqAt(payload, i);
            if (f != ContBinding.readyPredicate() && ContBinding.queueOf(f) == null && ContBinding.deadlineOf(f) == 0) return true;
        }
        return false;
    }

    /** A park that is ready at once by construction: `Immediately`, or the READY predicate alone. */
    private static boolean isYield(ParkRequest pr) {
        byte known = pr.yieldState;
        if (known != 0) return known == 1;
        boolean y = computeIsYield(pr);
        pr.yieldState = y ? (byte) 1 : (byte) 2;
        return y;
    }

    private static boolean computeIsYield(ParkRequest pr) {
        if (!(pr.on instanceof MezzeVariant on)) return false;
        if (on.getTag() == tagImmediately()) return true;
        if (on.getTag() != tagOnPredicates()) return false;
        Object payload = on.getPayloadFieldByName("fs");
        return seqSize(payload) == 1 && seqAt(payload, 0) == ContBinding.readyPredicate();
    }

    private int readyIndexUnderChain(Task t, HandlerChainRegistry.EffectState es) {
        if (HandlerChainRegistry.installedTaskChain(es) == t.chain) return readyIndex(t.parkedOn);   // already in place
        Object[] prev = HandlerChainRegistry.installTaskChain(es, t.chain);
        try { return readyIndex(t.parkedOn); } finally { HandlerChainRegistry.restoreTaskChain(prev); }
    }

    /**
     * Nothing is runnable. The ONLY state the machine reports as an error is a wait set that can
     * never be satisfied (no promise, no predicate, no deadline): that is provable. Everything
     * else is waited for, because in an open system a foreign thread, a signal or a settlement
     * can always arrive: promise waits and `wait_on` waits are woken by their event, deadlines by
     * time, and a PLAIN predicate — a Mezze function over state the machine cannot see — is
     * re-evaluated with exponential backoff (50 us .. 20 ms). The machine PRINTS NOTHING of its
     * own: a boundary that has made no progress for the performer's `on_stall.after` calls the
     * performer's `on_stall.f` with the parked tasks, under the perform site's handlers, so a
     * stuck program is visible through an effect the site declared, never guessed at.
     */
    private void blockOrDeadlock(Boundary b) {
        // Every wait but a plain predicate is event-driven: a promise settling signals its task waiters,
        // a primitive signals its queue, a deadline sits in the heap. The idle park below ends on any
        // signal (it wakes the idler), at the nearest deadline, or on the plain-predicate backoff. An
        // empty wait set is the one provable deadlock.
        boolean allUnsatisfiable = !b.parked.isEmpty();
        for (Task t : b.parked) if (!unsatisfiable(t.parkedOn)) { allUnsatisfiable = false; break; }
        boolean plain = !b.plain.isEmpty();
        Task soonest = b.deadlines.peek();
        long nearest = soonest != null ? soonest.deadlineAt : Long.MAX_VALUE;
        Thread me = Thread.currentThread();
        if (allUnsatisfiable) {
            StringBuilder sb = new StringBuilder("deadlock: ").append(b.parked.size())
                .append(b.parked.size() == 1 ? " task is parked" : " tasks are parked")
                .append(" on an empty wait set, which nothing can ever satisfy —");
            for (Task t : b.parked) sb.append(' ').append(t).append(" on ").append(describe(t.parkedOn));
            throw new MezzeGuestException(sb.toString());
        }
        b.idler = me;
        try {
            if (b.inbox.isEmpty() && !anySignalled(b)) {
                long wait;
                if (plain) {
                    wait = b.pollNanos;
                    b.pollNanos = Math.min(b.pollNanos * 2, 20_000_000L);
                } else {
                    wait = 1_000_000L;                 // the fallback for anything the hooks above missed
                }
                long now = System.nanoTime();
                if (b.idleSince == 0) b.idleSince = now;
                if (b.stallHook != null && !b.stallReported) {
                    // The stall report: no progress for `after`. The machine never prints; it calls
                    // the performer's `on_stall` function under the perform site's handlers, so what
                    // the report does — log, fail, complete a promise — is an effect the site declared.
                    // Once per stall; re-armed when any task runs again.
                    long stallAt = b.idleSince + b.stallAfterNanos;
                    if (now >= stallAt) { b.stallReported = true; fireStall(b); return; }
                    wait = Math.min(wait, stallAt - now);
                }
                if (nearest != Long.MAX_VALUE) wait = Math.max(1_000L, Math.min(wait, nearest - System.nanoTime()));
                LockSupport.parkNanos(this, wait);
            }
        } finally {
            b.idler = null;
        }
    }

    private static boolean anySignalled(Boundary b) {
        return !b.signalled.isEmpty();
    }

    /** The handler chain and scope in effect HERE, for a callback that a guest will run later on
     *  its own thread (`*_fn_task`): installed around the call by {@link #installCaptured}. A
     *  `perform` inside the callback then resolves through these handlers exactly as a spawned
     *  task's would — `Async.spawn` reaches this scheduler (or LoomAsync) from a Java thread. */
    public static Object[] captureHandlers() {
        return new Object[]{HandlerChainRegistry.snapshotHandlerChainEntries(), HandlerChainRegistry.lookupScopeVar()};
    }

    public static Object[] installCaptured(Object[] captured) {
        HandlerChainRegistry.EffectState es = HandlerChainRegistry.state();
        Object[] prev = HandlerChainRegistry.installTaskChain(es, (HandlerChainEntry[]) captured[0]);
        Object prevScope = HandlerChainRegistry.installScopeVar(es, captured[1]);
        return new Object[]{prev, prevScope, es};
    }

    public static void restoreCaptured(Object[] saved) {
        HandlerChainRegistry.installScopeVar((HandlerChainRegistry.EffectState) saved[2], saved[1]);
        HandlerChainRegistry.restoreTaskChain((Object[]) saved[0]);
    }

    private static final Object[] NO_STALL = {-1L, null};
    /** A performer's impl-only `stall_after = {} -> Duration` and `on_stall = { waiting } -> {}`,
     *  read from the handler record by constant name exactly as `drive` is. */
    private static Object[] stallHooksOf(MezzeRecord handler) {
        if (handler == null) return NO_STALL;
        Object hook = handler.getField(com.mezze.language.ast.ScopedEffectConstants.ON_STALL);
        Object after = handler.getField(com.mezze.language.ast.ScopedEffectConstants.STALL_AFTER_HOOK);
        if (!(hook instanceof MezzeFunction h) || !(after instanceof MezzeFunction a)) return NO_STALL;
        Object d = callWith(a, MezzeRecord.empty());
        if (!(d instanceof com.mezze.interpreter.nodes.builtin.io.DateTimeNatives.MezzeDuration md)) {
            throw new IllegalStateException("stall_after must return a Duration, got " + d);
        }
        return new Object[]{Math.max(0L, md.duration.toNanos()), h};
    }
    /** `CoopAsyncWith`'s `initialize_scope` hands its `on_stall` config here, on the thread about
     *  to open the boundary; `runBoundary` takes it. The handler record itself carries only the
     *  ops (config lives in their closures), so the performer, not the machine, reads the field. */
    private static final ThreadLocal<Object[]> PENDING_STALL = new ThreadLocal<>();

    /** `CoopAsyncWith { on_lost_failure = Some … }`'s `initialize_scope` asks, on the opening
     *  thread, for the boundary about to open to keep its lost failures; `runBoundary` leaves them
     *  in {@link #LOST} for the same perform's `finalize_scope` to take. */
    private static final ThreadLocal<Boolean> PENDING_LOST = new ThreadLocal<>();
    private static final ThreadLocal<Object> LOST = new ThreadLocal<>();

    @TruffleBoundary
    public static void requestLostFailures() { PENDING_LOST.set(Boolean.TRUE); }

    /** What a perform's `initialize_scope` asked of the boundary its body will open (a stall report,
     *  lost failures), taken off this thread to hand to the thread the body runs on. */
    @TruffleBoundary
    public static Object[] takePendingRequests() {
        Object[] r = { PENDING_STALL.get(), PENDING_LOST.get() };
        PENDING_STALL.remove(); PENDING_LOST.remove();
        return r;
    }

    @TruffleBoundary
    public static void installPendingRequests(Object[] r) {
        if (r[0] != null) PENDING_STALL.set((Object[]) r[0]);
        if (r[1] != null) PENDING_LOST.set((Boolean) r[1]);
    }

    /** The lost failures the body's boundary left on ITS thread, moved to the perform's (`finalize_scope` reads them there). */
    @TruffleBoundary
    public static Object takeLostRaw() { Object l = LOST.get(); LOST.remove(); return l; }

    @TruffleBoundary
    public static void putLostRaw(Object l) { if (l != null) LOST.set(l); }

    /** The lost failures of the boundary that just finished on this thread (an empty list if none). */
    @TruffleBoundary
    public static Object takeLostFailures() {
        Object l = LOST.get(); LOST.remove();
        return l != null ? l : com.mezze.datastructures.seq.MezzeSeq.fromArray(new Object[0]);
    }

    /** `__native_coop_on_stall { on_stall }`: `None` → no report; `Some { val = { after, f } }` → the
     *  report `f { waiting }` after `after` of no progress. Anything else is a stdlib bug. */
    @TruffleBoundary
    public static void registerPendingStall(Object onStall) {
        if (!(onStall instanceof MezzeVariant v)) {
            throw new IllegalStateException("on_stall must be an Option, got " + (onStall == null ? "null" : onStall.getClass().getName()));
        }
        if (!"Some".equals(v.getConstructorName())) { PENDING_STALL.remove(); return; }
        Object payload = v.getPayloadFieldByName(com.mezze.language.ast.ScopedEffectConstants.VAL_FIELD);
        if (!(payload instanceof MezzeRecord r)) throw new IllegalStateException("on_stall payload is not a record: " + payload);
        Object after = r.getField(com.mezze.language.ast.ScopedEffectConstants.STALL_AFTER);
        Object f = r.getField(com.mezze.language.ast.ScopedEffectConstants.STALL_F);
        if (!(after instanceof com.mezze.interpreter.nodes.builtin.io.DateTimeNatives.MezzeDuration d) || !(f instanceof MezzeFunction fn)) {
            throw new IllegalStateException("on_stall needs { after: Duration, f }, got after=" + after + " f=" + f);
        }
        PENDING_STALL.set(new Object[]{Math.max(0L, d.duration.toNanos()), fn});
    }

    /** Call the stall report with every parked task, under the boundary's own handlers. A throw
     *  (a `fail` in the report) is the machine step failing: the boundary's failure, like a deadlock. */
    @TruffleBoundary
    private void fireStall(Boundary b) {
        Object[] waiting = new Object[b.parked.size()];
        String[] names = {com.mezze.language.ast.ScopedEffectConstants.STALL_TASK_ID, com.mezze.language.ast.ScopedEffectConstants.STALL_TASK_ON};
        for (int i = 0; i < waiting.length; i++) {
            Task t = b.parked.get(i);
            waiting[i] = MezzeRecord.fromFields(names, new Object[]{t.id, t + " on " + describe(t.parkedOn)});
        }
        HandlerChainRegistry.EffectState es = HandlerChainRegistry.state();
        var prev = HandlerChainRegistry.installTaskChain(es, b.body.chain);
        var prevScope = HandlerChainRegistry.installScopeVar(es, b.body.scope);
        try {
            callWith(b.stallHook, MezzeRecord.fromFields(
                new String[]{com.mezze.language.ast.ScopedEffectConstants.STALL_WAITING},
                new Object[]{com.mezze.datastructures.seq.MezzeSeq.fromArray(waiting)}));
        } finally {
            HandlerChainRegistry.installScopeVar(es, prevScope);
            HandlerChainRegistry.restoreTaskChain(prev);
        }
    }

    /** A host-level promise await WITH a deadline: woken by the settlement or at the deadline. */
    public static final class PromiseOrDeadline implements java.util.function.BooleanSupplier {
        final MezzePromise promise; final long at;
        public PromiseOrDeadline(MezzePromise promise, long at) { this.promise = promise; this.at = at; }
        @Override public boolean getAsBoolean() { return promise.isDone() || System.nanoTime() - at >= 0; }
    }

    private static String describe(ParkRequest pr) {
        if (pr.on instanceof MezzePromise) return "a promise (host-level await)";
        if (pr.on instanceof PromiseOrDeadline) return "a promise with a deadline (host-level await)";
        if (pr.on instanceof QueueWait) return "a synchronisation primitive (host-level wait)";
        if (pr.on instanceof java.util.function.BooleanSupplier) return "a host-level wait";
        if (pr.on instanceof MezzeVariant on) {
            String c = on.getConstructorName();
            if (c.equals("Immediately")) return c;
            Object payload = on.getPayloadFieldByName(c.equals("OnPromises") ? "ids" : "fs");
            return c + "(" + seqSize(payload) + ")";
        }
        return String.valueOf(pr.on);
    }

    // ---------------------------------------------------------------- helpers

    // ---------------------------------------------------------------- BDSL suspension

    private static final Object SUSPENDED = new Object();
    private static final boolean BDSL_DEBUG = System.getenv("MEZZE_BDSL_DEBUG") != null;
    private static int debugCount;

    /** MEZZE_BDSL_DEBUG: the guest frames a yielding park will suspend, the first few times. */
    @TruffleBoundary
    private static void debugYield() {
        boolean[] odd = {false};
        int[] i = {0};
        com.oracle.truffle.api.Truffle.getRuntime().iterateFrames(fi -> {
            com.oracle.truffle.api.nodes.Node call = fi.getCallNode();
            if (i[0]++ > 0 && !(call instanceof com.oracle.truffle.api.nodes.DirectCallNode)) odd[0] = true;
            return null;
        });
        int n = debugCount++;
        if (n > 8) return;
        StringBuilder sb = new StringBuilder("[bdsl] park yields under a non-direct call, pins=" + HandlerChainRegistry.pinned() + ", frames (innermost first):");
        com.oracle.truffle.api.Truffle.getRuntime().iterateFrames(fi -> {
            com.oracle.truffle.api.nodes.Node call = fi.getCallNode();
            com.oracle.truffle.api.nodes.RootNode r = ((com.oracle.truffle.api.RootCallTarget) fi.getCallTarget()).getRootNode();
            sb.append("\n  ").append(r.getName()).append(" ").append(r.getSourceSection() == null ? "" : r.getSourceSection().getSource().getName() + ":" + r.getSourceSection().getStartLine()).append(" [").append(r.getClass().getSimpleName()).append("]")
              .append(" called from ").append(call == null ? "null" : call.getClass().getName())
              .append(call != null && call.getRootNode() != null ? " in " + call.getRootNode().getName() : "");
            return null;
        });
        System.err.println(sb);
    }

    /** Walk a run's result: descend nested continuations to the leaf (a park), or hand completed
     *  values outward through the suspended roots until the task's own result comes back. */
    private static Object absorb(Task t, Object cur) {
        while (true) {
            if (cur instanceof com.oracle.truffle.api.bytecode.ContinuationResult cr) {
                Object yielded = cr.getResult();
                if (yielded instanceof com.oracle.truffle.api.bytecode.ContinuationResult) {
                    t.pushFrame(cr);
                    cur = yielded;
                    continue;
                }
                if (yielded instanceof ParkRequest pr) {
                    t.leaf = cr;
                    t.parkedOn = pr;
                    return SUSPENDED;
                }
                throw new IllegalStateException("a root yielded neither a continuation nor a park request: " + yielded);
            }
            if (cur instanceof ParkRequest) {
                throw new IllegalStateException("a park request reached a task's top without a suspended root");
            }
            if (t.frameCount != 0) throw new IllegalStateException("a task's value came back with " + t.frameCount + " roots still suspended");
            return cur;
        }
    }

    /** Resume {@code t}'s parked leaf with {@code value} and the suspended roots above it, from the
     *  compiled resume driver, until a new suspension or the task's result. */
    private Object resumeChain(Task t, com.oracle.truffle.api.bytecode.ContinuationResult leaf, Object value) {
        CallTarget d = resumeDriver;
        if (d == null) {
            d = new ResumeDriver(com.mezze.interpreter.runtime.MezzeLanguage.get(null)).getCallTarget();
            resumeDriver = d;
        }
        try {
            return d.call(t, leaf, value);
        } catch (com.mezze.interpreter.nodes.function.TailCallException tce) {
            return bounce(tce);
        }
    }

    private CallTarget resumeDriver;

    static Object bounceTail(com.mezze.interpreter.nodes.function.TailCallException tce) { return bounce(tce); }

    /** Drive {@code t} from the value its last run returned until it parks holding no thread (true)
     *  or ends (false, with {@code t.result} set). Throws what the task throws. */
    private boolean runToParkOrEnd(Task t, Object r) {
        while (true) {
            r = absorb(t, r);
            if (r != SUSPENDED) { t.result = r; t.state = DONE; return false; }
            Object now = suspendWithoutCarrier(t);
            if (now == null) return true;
            com.oracle.truffle.api.bytecode.ContinuationResult leaf = t.leaf;   // ready at once: no dispatch
            t.leaf = null; t.parkedOn = null;
            r = resumeChain(t, leaf, now);
        }
    }

    /** BDSL inline child: run {@code child} nested on {@code parent}'s carrier until it ends or
     *  parks (then it is an ordinary parked task). Settles its promise when it ends. Returns
     *  whether it parked. */
    private boolean runInlineBdsl(Task parent, Task child, HandlerChainRegistry.EffectState es) {
        Carrier me = parent.carrier;
        child.state = RUNNING;
        child.carrier = me;
        me.current = child;
        es.currentTask = child;
        Object[] prev = HandlerChainRegistry.installTaskChain(es, child.chain);
        Object prevScope = HandlerChainRegistry.installScopeVar(es, child.scope);
        boolean suspended = false;
        try {
            suspended = runToParkOrEnd(child, callWith(child.thunk, MezzeRecord.empty()));
            if (suspended) child.pushes = HandlerChainRegistry.detachTaskPushes(es);
        } catch (MachineClosed closed) {
            throw closed;
        } catch (Throwable e) {
            child.failure = e;
            child.state = FAILED;
        } finally {
            HandlerChainRegistry.restoreScopeVar(es, prevScope);
            HandlerChainRegistry.restoreTaskChain(prev);
            es.currentTask = parent;
            me.current = parent;
        }
        child.carrier = null;
        if (!suspended) {
            if (child.state == DONE) child.promise.complete(child.result); else settleFailed(child.owner, child.promise, child.failure);
        }
        return suspended;
    }

    /** A userland inline child's bookkeeping, as {@link #step}'s and {@link #stepInline}'s end would do
     *  it: no longer in a step (a wake that came meanwhile re-queues it), and one fiber fewer alive when
     *  it ended. */
    private static void finishInlineChild(Boundary b, Task child, boolean suspended) {
        boolean wake = false, finished = false;
        lock(b);
        try {
            child.inStep = false;
            if (!suspended) b.live--;
            if (child.requeue) { child.requeue = false; if (child.state == RUNNABLE) { b.ready.addLast(child); wake = true; } }
            finished = b.live == 0;
        } finally { unlock(b); }
        if (finished) wakeAll(b); else if (wake) wakeOne(b);
    }

    /** Park {@code t} on {@code t.parkedOn} holding no thread. Returns the outcome when the wait
     *  already holds (resume at once, no dispatch), else null: the task is queued or parked. */
    private Object suspendWithoutCarrier(Task t) {
        Boundary b = t.owner;
        ParkRequest request = t.parkedOn;
        boolean yield = isYield(request);
        if (!yield) {
            int now = readyIndex(request);
            if (now >= 0) return parkReady(now);
        }
        t.turn = TURN_DRIVER;
        t.parkEpoch++;
        t.signalled = false;
        t.waitOn = false;
        if (yield) {
            // The carrier machine's "woken at once": when nothing else can run, a yield is a no-op
            // turn, and the only pick FIFO could make is this task. Wake whatever became ready
            // first, so the others still get their turn.
            if (!b.userland && b.inbox.isEmpty()) {
                wakeParked(b, t.carrier.es);
                if (b.ready.isEmpty()) return parkReady(0);
            }
            t.deliver = parkReady(0);
            lock(b);
            try { t.state = RUNNABLE; b.ready.addLast(t); } finally { unlock(b); }
            return null;
        }
        lock(b);
        try {
            t.state = PARKED; addParked(b, t, request);
            int nowReady = recheck(t, request);            // the registration race, under the lock as in park()
            if (nowReady >= 0) {
                removeParked(b, t);
                t.state = RUNNING;
                return parkReady(nowReady);
            }
        } finally { unlock(b); }
        return null;
    }

    private static Object callWithImpl(MezzeFunction fn, MezzeRecord arg) {
        Object[] cv = fn.getClosureValues();
        Object[] args = new Object[cv.length + 1];
        System.arraycopy(cv, 0, args, 0, cv.length);
        args[cv.length] = arg;
        try {
            return IndirectCallNode.getUncached().call(fn.getCallTarget(), args);
        } catch (com.mezze.interpreter.nodes.function.TailCallException tce) {
            return bounce(tce);
        }
    }

    /** The machine is the caller of thunks and predicates it invokes uncached; a tail call the
     *  root could not fuse surfaces as a control-flow exception, which a trampoline would catch
     *  and bounce — so the machine bounces. */
    private static Object bounce(com.mezze.interpreter.nodes.function.TailCallException tce) {
        com.oracle.truffle.api.CallTarget target = tce.getCallTarget();
        Object[] args = tce.getArguments();
        while (true) {
            try {
                return IndirectCallNode.getUncached().call(target, args);
            } catch (com.mezze.interpreter.nodes.function.TailCallException again) {
                target = again.getCallTarget();
                args = again.getArguments();
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void sneakyThrow(Throwable t) throws T { throw (T) t; }

    private static int seqSize(Object v) {
        if (v instanceof com.mezze.datastructures.seq.MezzeSeq seq) return seq.size();
        if (v instanceof Object[] arr) return arr.length;
        throw new IllegalStateException("expected a sequence, got " + (v == null ? "null" : v.getClass().getName()));
    }
    private static Object seqAt(Object v, int i) {
        if (v instanceof com.mezze.datastructures.seq.MezzeSeq seq) return seq.get(i);
        return ((Object[]) v)[i];
    }
    private static long asLong(Object o) {
        if (o instanceof Long l) return l;
        if (o instanceof Integer i) return i;
        throw new IllegalStateException("expected an Int id, got " + (o == null ? "null" : o.getClass().getName()));
    }

    private static final String[] WHICH = {"which"}, REASON = {"reason"};
    private static volatile int TAG_READY = -1, TAG_CANCELLED = -1, TAG_IMMEDIATELY = -1, TAG_ON_PROMISES = -1;
    private static int tagCancelled() { int t = TAG_CANCELLED; if (t < 0) TAG_CANCELLED = t = MezzeVariant.TagRegistry.getGlobal().getOrCreateTag("ParkCancelled"); return t; }
    private static int tagImmediately() { int t = TAG_IMMEDIATELY; if (t < 0) TAG_IMMEDIATELY = t = MezzeVariant.TagRegistry.getGlobal().getOrCreateTag("Immediately"); return t; }
    private static volatile int TAG_ON_PREDICATES = -1;
    private static int tagOnPredicates() { int t = TAG_ON_PREDICATES; if (t < 0) TAG_ON_PREDICATES = t = MezzeVariant.TagRegistry.getGlobal().getOrCreateTag("OnPredicates"); return t; }
    private static int tagOnPromises() { int t = TAG_ON_PROMISES; if (t < 0) TAG_ON_PROMISES = t = MezzeVariant.TagRegistry.getGlobal().getOrCreateTag("OnPromises"); return t; }

    static Object parkCancelled(Object reason) {
        var registry = MezzeVariant.TagRegistry.getGlobal();
        int tag = TAG_CANCELLED;
        if (tag < 0) TAG_CANCELLED = tag = registry.getOrCreateTag("ParkCancelled");
        var rec = MezzeRecord.fromFields(REASON, new Object[]{reason});
        return MezzeVariant.singlePayload(registry, tag, rec);
    }

    static Object scopeTeardown() {
        var registry = MezzeVariant.TagRegistry.getGlobal();
        return MezzeVariant.noPayload(registry, registry.getOrCreateTag("CancelScopeTeardown"));
    }

    private static volatile Object READY_0;
    static Object parkReady(long which) {
        if (which == 0) {                              // the common outcome, shared (values are immutable)
            Object r = READY_0;
            if (r == null) READY_0 = r = parkReadyFresh(0);
            return r;
        }
        return parkReadyFresh(which);
    }
    private static Object parkReadyFresh(long which) {
        var registry = MezzeVariant.TagRegistry.getGlobal();
        int tag = TAG_READY;
        if (tag < 0) TAG_READY = tag = registry.getOrCreateTag("ParkReady");
        var rec = MezzeRecord.fromFields(WHICH, new Object[]{which});
        return MezzeVariant.singlePayload(registry, tag, rec);
    }
}
