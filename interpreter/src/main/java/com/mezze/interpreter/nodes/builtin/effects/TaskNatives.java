package com.mezze.interpreter.nodes.builtin.effects;

import com.mezze.interpreter.nodes.continuation.TaskMachine;
import com.mezze.interpreter.runtime.MezzeContext;
import com.mezze.interpreter.values.MezzeFunction;
import com.mezze.interpreter.values.MezzeGuestException;
import com.mezze.interpreter.values.MezzeRecord;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;

/**
 * Natives of the task machine (continuations-and-swappable-async). Stdlib-only
 * (#109): `std::effects::async` wraps them as the `CoopAsync` performer's `spawn`,
 * `promise_id`, and the `RunQueue` / `Task` handle methods a `drive` selector uses.
 */
public final class TaskNatives {
    private TaskNatives() {}

    private static TaskMachine machine() {
        return MezzeContext.get(null).taskMachine();
    }

    @TruffleBoundary
    public static Object spawn(MezzeRecord args) {
        Object f = args.getField("f");
        if (!(f instanceof MezzeFunction fn)) throw new MezzeGuestException("__native_task_spawn: `f` must be a function");
        return machine().spawn(fn);
    }

    @TruffleBoundary
    /** `PromiseId` IS the promise: an opaque reference, no registration, no map, nothing to forget. */
    public static Object promiseId(MezzeRecord args) {
        Object p = args.getField("p");
        if (!(p instanceof com.mezze.interpreter.nodes.builtin.effects.AsyncNatives.MezzePromise)) throw new MezzeGuestException("promise_id: expected a Promise, got " + p);
        return p;
    }

    private static TaskMachine.RunQueue queue(MezzeRecord args) {
        Object q = args.getField("q");
        if (!(q instanceof TaskMachine.RunQueue rq)) throw new MezzeGuestException("expected a RunQueue, got " + q);
        return rq;
    }

    @TruffleBoundary public static Object runqFirst(MezzeRecord args) { return nonNull(queue(args).first(), "first"); }
    @TruffleBoundary public static Object runqLast(MezzeRecord args) { return nonNull(queue(args).last(), "last"); }
    @TruffleBoundary public static Object runqLen(MezzeRecord args) { return queue(args).len(); }
    @TruffleBoundary public static Object runqAt(MezzeRecord args) {
        Object i = args.getField("i");
        if (!(i instanceof Long n)) throw new MezzeGuestException("RunQueue.at: `i` must be an Int");
        return queue(args).at(n);
    }

    // ---- userland schedulers: std::effects::async::fiber

    @TruffleBoundary
    public static Object runFibers(MezzeRecord args) {
        if (!(args.getField("body") instanceof MezzeFunction body)) throw new MezzeGuestException("run_fibers: `body` must be a function");
        if (!(args.getField("schedule") instanceof MezzeFunction schedule)) throw new MezzeGuestException("run_fibers: `schedule` must be a function");
        return machine().runFibers(body, schedule, com.mezze.interpreter.nodes.continuation.HandlerChainRegistry.topHandler());
    }

    @TruffleBoundary
    public static Object fiberStep(MezzeRecord args) {
        if (!(args.getField("fiber") instanceof TaskMachine.Task t)) throw new MezzeGuestException("step: expected a Fiber, got " + args.getField("fiber"));
        return machine().step(t);
    }

    @TruffleBoundary public static Object takeReady(MezzeRecord args) { return machine().takeReady(); }
    @TruffleBoundary public static Object waitForReady(MezzeRecord args) { return machine().waitForReady(); }

    @TruffleBoundary
    public static Object taskId(MezzeRecord args) {
        Object t = args.getField("t");
        if (!(t instanceof TaskMachine.Task task)) throw new MezzeGuestException("expected a Task, got " + t);
        return task.id;
    }

    private static Object nonNull(Object t, String what) {
        if (t == null) throw new MezzeGuestException("RunQueue." + what + ": the run queue is empty — drive is only called with at least one runnable task");
        return t;
    }
}
