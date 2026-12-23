package com.mezze.interpreter.nodes.builtin.effects;

import com.mezze.interpreter.nodes.continuation.TaskMachine;
import com.mezze.interpreter.runtime.MezzeContext;
import com.mezze.interpreter.values.MezzeFunction;
import com.mezze.interpreter.values.MezzeGuestException;
import com.mezze.interpreter.values.MezzeRecord;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;

/**
 * Natives of the task machine (continuations-and-swappable-async). Stdlib-only
 * (#109): `std::effects::async` wraps them as the `CoopAsync` performer's `spawn` and
 * `promise_id`; `std::effects::async::fiber` as a userland scheduler's primitives.
 */
public final class TaskNatives {
    private TaskNatives() {}

    private static TaskMachine machine() {
        return MezzeContext.get(null).taskMachine();
    }

    @TruffleBoundary
    public static Object spawn(MezzeRecord args) { return spawnT(args.getField("f")); }

    // Typed shapes (ConcurrencyOps): the scheduler's per-operation natives — a spawn, the id an await
    // parks on, and a userland scheduler's step / take — were record-ABI only, a MezzeRecord built per
    // call for one field read (getField/findFieldIndex ~10% of a CoopAsync spawn+await on SVM).
    @TruffleBoundary
    public static Object spawnT(Object f) {
        if (!(f instanceof MezzeFunction fn)) throw new MezzeGuestException("__native_task_spawn: `f` must be a function");
        return machine().spawn(fn);
    }
    @TruffleBoundary public static Object promiseIdT(Object p) {
        if (!(p instanceof com.mezze.interpreter.nodes.builtin.effects.AsyncNatives.MezzePromise)) throw new MezzeGuestException("promise_id: expected a Promise, got " + p);
        return p;
    }
    @TruffleBoundary public static Object fiberStepT(Object fiber) {
        if (!(fiber instanceof TaskMachine.Task t)) throw new MezzeGuestException("step: expected a Fiber, got " + fiber);
        return machine().step(t);
    }
    @TruffleBoundary public static Object takeReadyT() { return machine().takeReady(); }
    @TruffleBoundary public static Object takeOneT() { return machine().takeOne(); }
    @TruffleBoundary public static Object waitForReadyT() { return machine().waitForReady(); }

    @TruffleBoundary
    /** `PromiseId` IS the promise: an opaque reference, no registration, no map, nothing to forget. */
    public static Object promiseId(MezzeRecord args) { return promiseIdT(args.getField("p")); }

    // ---- userland schedulers: std::effects::async::fiber

    @TruffleBoundary
    public static Object runFibers(MezzeRecord args) {
        if (!(args.getField("body") instanceof MezzeFunction body)) throw new MezzeGuestException("run_fibers: `body` must be a function");
        if (!(args.getField("schedule") instanceof MezzeFunction schedule)) throw new MezzeGuestException("run_fibers: `schedule` must be a function");
        return machine().runFibers(body, schedule, com.mezze.interpreter.nodes.continuation.HandlerChainRegistry.topHandler());
    }

    @TruffleBoundary
    public static Object fiberStep(MezzeRecord args) { return fiberStepT(args.getField("fiber")); }

    @TruffleBoundary public static Object takeReady(MezzeRecord args) { return machine().takeReady(); }
    @TruffleBoundary public static Object takeOne(MezzeRecord args) { return machine().takeOne(); }
    @TruffleBoundary public static Object fifoLoop(MezzeRecord args) { return machine().fifoLoop(); }

    /**
     * `LoomAsync`'s scheduler: the FIFO loop on `workers` virtual threads at once (this one and
     * `workers - 1` started here), `0` meaning one per thread the JVM schedules virtual threads on.
     * The same loop `ParallelFibers` runs, its threads made by the runtime instead of a `Threads`
     * performer: LoomAsync IS virtual threads.
     */
    @TruffleBoundary
    public static Object fifoWorkers(MezzeRecord args) {
        long asked = (Long) args.getField("workers");
        int n = asked > 0 ? (int) asked : defaultWorkers();
        TaskMachine m = machine();
        ThreadNatives.MezzeThread[] others = new ThreadNatives.MezzeThread[n - 1];
        for (int i = 0; i < others.length; i++) others[i] = ThreadNatives.startHere(() -> m.fifoLoop(false), true);
        Throwable first = null;
        try { m.fifoLoop(true); } catch (Throwable t) { first = t; }
        for (ThreadNatives.MezzeThread t : others) {
            try { ThreadNatives.joinThread(t); } catch (Throwable e) { if (first == null) first = e; }
        }
        m.joinExtraLoops();
        if (first != null) throw TaskNatives.<RuntimeException>rethrow(first);
        return MezzeRecord.empty();
    }

    private static int defaultWorkers() {
        String p = System.getProperty("jdk.virtualThreadScheduler.parallelism");
        return Math.max(1, p != null ? Integer.parseInt(p) : Runtime.getRuntime().availableProcessors());
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> T rethrow(Throwable t) throws T { throw (T) t; }
    @TruffleBoundary public static Object waitForReady(MezzeRecord args) { return machine().waitForReady(); }

}
