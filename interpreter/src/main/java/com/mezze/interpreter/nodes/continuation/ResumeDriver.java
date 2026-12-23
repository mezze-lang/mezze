package com.mezze.interpreter.nodes.continuation;

import com.mezze.interpreter.runtime.MezzeLanguage;
import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.bytecode.ContinuationResult;
import com.oracle.truffle.api.bytecode.ContinuationRootNode;
import com.oracle.truffle.api.dsl.Cached;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.frame.FrameDescriptor;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.DirectCallNode;
import com.oracle.truffle.api.nodes.IndirectCallNode;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.nodes.RootNode;

/**
 * Resumes a parked task's chain of BDSL continuations from COMPILED code (the default; off with MEZZE_BDSL_PARK=0).
 *
 * <p>The machine used to call {@code ContinuationResult.continueWith} from Java once per suspended
 * root, and each of those is an uncached host-to-guest call (argument profiling, no inlining). This
 * root takes {@code (task, leaf, value)}, resumes the leaf, and then hands each completed value to
 * the next suspended root up the task's stack, all inside one compilation unit, through an inline
 * cache on the continuation root so Graal can inline it. It returns at the first new suspension
 * (a {@link ContinuationResult} or {@link ParkRequest}), or with the task's own result. A root that
 * THROWS passes the exception up the same way, as a {@link ResumeThrow}; only the outermost root's
 * exception leaves the driver.
 */
final class ResumeDriver extends RootNode {
    @Child private Step step = ResumeDriverFactory.StepNodeGen.create();

    ResumeDriver(MezzeLanguage language) {
        super(language, FrameDescriptor.newBuilder().build());
    }

    @Override
    public Object execute(VirtualFrame frame) {
        Object[] a = frame.getArguments();
        TaskMachine.Task t = (TaskMachine.Task) a[0];
        Object r;
        try {
            r = resume((ContinuationResult) a[1], a[2]);
        } catch (Throwable e) {
            if (t.frameCount == 0) throw e;
            r = new ResumeThrow(e);
        }
        while (t.frameCount > 0 && !(r instanceof ContinuationResult) && !(r instanceof ParkRequest)) {
            ContinuationResult next = t.frameStack[--t.frameCount];
            t.frameStack[t.frameCount] = null;
            try {
                r = resume(next, r);
            } catch (Throwable e) {
                // A root that throws hands the exception to the root above it, which throws it at its
                // own call site (ResumeThrow): its blocks see it, as they would had nothing suspended.
                if (t.frameCount == 0) throw e;
                r = new ResumeThrow(e);
            }
        }
        return r;
    }

    private Object resume(ContinuationResult cr, Object value) {
        try {
            return step.execute(cr, value);
        } catch (com.mezze.interpreter.nodes.function.TailCallException tce) {
            return bounce(tce);   // a resumed root has no trampoline above it
        }
    }

    @TruffleBoundary
    private static Object bounce(com.mezze.interpreter.nodes.function.TailCallException tce) {
        return TaskMachine.bounceTail(tce);
    }

    @Override
    public String getName() { return "resume-driver"; }

    abstract static class Step extends Node {
        abstract Object execute(ContinuationResult cr, Object value);

        @Specialization(guards = "cr.getContinuationRootNode() == cachedRoot", limit = "4")
        static Object doCached(ContinuationResult cr, Object value,
                               @Cached("cr.getContinuationRootNode()") ContinuationRootNode cachedRoot,
                               @Cached("create(cr.getContinuationCallTarget())") DirectCallNode call) {
            return call.call(cr.getFrame(), value);
        }

        @Specialization(replaces = "doCached")
        static Object doGeneric(ContinuationResult cr, Object value,
                                @Cached IndirectCallNode call) {
            CallTarget target = cr.getContinuationCallTarget();
            return call.call(target, cr.getFrame(), value);
        }
    }
}
