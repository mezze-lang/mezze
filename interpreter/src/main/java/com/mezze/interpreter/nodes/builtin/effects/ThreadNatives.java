package com.mezze.interpreter.nodes.builtin.effects;

import com.mezze.interpreter.nodes.continuation.HandlerChainEntry;
import com.mezze.interpreter.nodes.continuation.HandlerChainRegistry;
import com.mezze.interpreter.nodes.continuation.TaskMachine;
import com.mezze.interpreter.runtime.MezzeContext;
import com.mezze.interpreter.values.MezzeFunction;
import com.mezze.interpreter.values.MezzeGuestException;
import com.mezze.interpreter.values.MezzeRecord;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.TruffleContext;
import com.oracle.truffle.api.interop.TruffleObject;
import com.oracle.truffle.api.nodes.IndirectCallNode;

/**
 * The `Threads` effect's natives (std::effects::threads): who creates the threads code runs on.
 * A started thread runs `f` under the handlers, scope and userland scheduler in force where it
 * was started; `join` waits for it and rethrows what it threw.
 *
 * <p>The thread enters the context itself, as the task machine's carriers do, instead of being
 * built by {@code env.newTruffleThreadBuilder}: building a polyglot thread walks every live thread
 * of the context, so the n-th one costs n steps.
 */
public final class ThreadNatives {
    private ThreadNatives() {}

    /** Opaque to Mezze: a `Thread`. */
    public static final class MezzeThread implements TruffleObject {
        Thread thread;
        volatile Throwable failure;
        @Override public String toString() { return "thread(" + (thread == null ? "?" : thread.getName()) + ")"; }
    }

    @TruffleBoundary
    public static Object start(MezzeRecord args) {
        if (!(args.getField("f") instanceof MezzeFunction f)) throw new MezzeGuestException("Threads.start: `f` must be a function");
        boolean virtual = Boolean.TRUE.equals(args.getField("virtual"));
        Object[] cv = f.getClosureValues();
        Object[] full = new Object[cv.length + 1];
        System.arraycopy(cv, 0, full, 0, cv.length);
        full[cv.length] = MezzeRecord.empty();
        var target = f.getCallTarget();
        return startHere(() -> IndirectCallNode.getUncached().call(target, full), virtual);
    }

    /** Start a thread that runs {@code work} under the handlers, scope and userland scheduler in force
     *  HERE, inside the context it enters itself. */
    @TruffleBoundary
    public static MezzeThread startHere(Runnable work, boolean virtual) {
        return startWith(work, virtual, HandlerChainRegistry.snapshotHandlerChainEntries(),
            HandlerChainRegistry.lookupScopeVar(), TaskMachine.currentScheduling());
    }

    /** Start a thread that runs {@code work} under the given handlers, scope and userland scheduler. */
    @TruffleBoundary
    public static MezzeThread startWith(Runnable work, boolean virtual, HandlerChainEntry[] chain, Object scope, Object scheduler) {
        TruffleContext context = MezzeContext.get(null).getEnv().getContext();
        MezzeThread handle = new MezzeThread();
        Runnable body = () -> {
            Object prevContext = context.enter(null);
            boolean installed = false;
            try {
                if (scope != null) HandlerChainRegistry.restoreScopeVar(scope);
                if (chain != null && chain.length > 0) { HandlerChainRegistry.installHandlerChainEntries(chain); installed = true; }
                if (scheduler != null) TaskMachine.installScheduling(scheduler);
                work.run();
            } catch (Throwable t) {
                handle.failure = t;
            } finally {
                if (installed) HandlerChainRegistry.clearHandlerChain();
                context.leave(null, prevContext);
            }
        };
        handle.thread = virtual ? Thread.ofVirtual().name("mezze-thread").unstarted(body)
                                : Thread.ofPlatform().name("mezze-thread").unstarted(body);
        handle.thread.start();
        return handle;
    }

    @TruffleBoundary
    public static Object join(MezzeRecord args) {
        if (!(args.getField("t") instanceof MezzeThread h)) throw new MezzeGuestException("Threads.join: expected a Thread, got " + args.getField("t"));
        return joinThread(h);
    }

    @TruffleBoundary
    public static Object joinThread(MezzeThread h) {
        boolean interrupted = false;
        while (true) {
            try { h.thread.join(); break; }
            catch (InterruptedException e) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
        if (h.failure != null) throw ThreadNatives.<RuntimeException>rethrow(h.failure);
        return MezzeRecord.empty();
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> T rethrow(Throwable t) throws T { throw (T) t; }
}
