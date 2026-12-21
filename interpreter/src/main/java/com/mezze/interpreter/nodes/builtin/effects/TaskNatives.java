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
    @TruffleBoundary public static Object fifoLoop(MezzeRecord args) { return machine().fifoLoop(); }
    @TruffleBoundary public static Object waitForReady(MezzeRecord args) { return machine().waitForReady(); }

}
