package com.mezze.interpreter.nodes.builtin;

import com.mezze.interpreter.runtime.NativeTypeMismatchException;

import com.mezze.interpreter.nodes.MezzeNode;
import com.mezze.interpreter.nodes.MezzeRootNode;
import com.mezze.interpreter.nodes.continuation.OpCall;
import com.mezze.interpreter.runtime.MezzeContext;
import com.mezze.interpreter.runtime.MezzeLanguage;
import com.mezze.interpreter.values.MezzeFunction;
import com.mezze.interpreter.values.MezzeRecord;
import com.mezze.language.ast.ScopedEffectConstants;
import com.mezze.language.typedast.Hash;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.RootCallTarget;
import com.oracle.truffle.api.frame.FrameDescriptor;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.IndirectCallNode;

/**
 * Effect-handler support utilities used by the BDSL Yield dispatch path
 * (see {@code YieldDispatch}). The AST HandleNode was deleted with
 * the rest of the AST tree; every Handle now emits a BDSL {@code Handle}
 * @Operation which uses these helpers.
 *
 * <ul>
 *   <li>Control-flow sentinels: {@link AbortPerformException},
 *       {@link SuspensionRequested}, {@link TaskUnhandledOpException}.</li>
 *   <li>The cached {@code abort} function op-handlers can call
 *       ({@link #makeAbortFunction()}).</li>
 *   <li>Scope hook plumbing for handlers whose op impls need a
 *       {@code scope} var (Async installing a StructuredTaskScope, STM
 *       installing its transaction context, …).</li>
 *   <li>The {@code warnNullEffectHash} shared warning site used by
 *       chain-dispatch paths.</li>
 * </ul>
 */
public final class EffectHandlerDriver {

    // Sentinel thrown by an op handler's `abort` to skip body and return
    // a value as the perform's result. Caught by the BDSL Handle
    // @Operation's TryCatchOtherwise catch branch, and by
    // {@link com.mezze.interpreter.nodes.effect.OpCallNode} on spawned-
    // thread chain dispatch. Extends AbstractTruffleException so BDSL's
    // TryCatch catches it (BDSL filters out non-Truffle exceptions — a
    // plain RuntimeException would escape the catch branch entirely).
    public static final class AbortPerformException extends com.oracle.truffle.api.exception.AbstractTruffleException {
        public final Object value;
        /**
         * The chain slot of the handler whose operation aborted: the `perform` that pushed that slot
         * is the one this abort ends. Set where the abort first passes the operation's call
         * ({@code HandlerChainRegistry.routeAbort}); {@link #UNOWNED} until then.
         */
        public int owner = UNOWNED;
        public static final int UNOWNED = -1;
        public AbortPerformException(Object value) {
            // Suppress stack trace capture — never read, costs ~1-5µs per abort. #57.
            super(null, null, 0, null);
            this.value = value;
        }
    }

    /**
     * Path E (lazy-until-fully-discharged, task #336) sentinel: thrown by
     * {@link com.mezze.interpreter.nodes.effect.OpCallNode} when a perform
     * fires with no handler on the chain — signals "capture the enclosing
     * body as a MezzeSuspend and defer execution until a matching handler
     * is provided."
     *
     * <p>Caught either at a top-level BDSL Handle @Operation that chose the
     * lazy path (builds MezzeSuspend holding the enclosing frame + this
     * pending op) or inside {@code MezzeSuspend.force} when a resumed body
     * re-suspends (builds a fresh MezzeSuspend for the next suspend point).
     *
     * <p>Extends AbstractTruffleException so BDSL's TryCatchOtherwise catches
     * it, mirroring how AbortPerformException works.
     */
    public static final class SuspensionRequested extends com.oracle.truffle.api.exception.AbstractTruffleException {
        public final com.mezze.language.typedast.Hash effectHash;
        public final String opName;
        public final Object args;
        public SuspensionRequested(
                com.mezze.language.typedast.Hash effectHash,
                String opName,
                Object args) {
            super(null, null, 0, null);  // suppress stack trace — never read
            this.effectHash = effectHash;
            this.opName = opName;
            this.args = args;
        }
    }

    private EffectHandlerDriver() {}

    /**
     * Thrown when a spawned task's op-call propagates past every inherited
     * handler on that thread's chain. {@code Async.spawn} catches this on
     * the spawned thread, stores the op-call on the promise, and
     * {@code Async.await} re-issues it on the parent thread.
     */
    public static final class TaskUnhandledOpException extends RuntimeException {
        public final OpCall opCall;
        public TaskUnhandledOpException(OpCall opCall) {
            super(null, null, false, false);
            this.opCall = opCall;
        }
    }

    // ----------------------------------------------------------------
    // Shared warning: null effect-hash on a chain-dispatch site.
    // ----------------------------------------------------------------

    private static final java.util.Set<String> WARNED_NULL_HASH_SITES =
        java.util.concurrent.ConcurrentHashMap.newKeySet();

    @TruffleBoundary
    public static void warnNullEffectHash(
            Hash handlerHash, Hash callHash, String opName, String site) {
        String key = site + ":" + opName
            + ":handlerNull=" + (handlerHash == null)
            + ":callNull=" + (callHash == null);
        if (WARNED_NULL_HASH_SITES.add(key)) {
            System.err.println(
                "[chain-dispatch WARN #246/#55] null effect hash at " + site
                + " for op '" + opName + "'"
                + " — handler side null=" + (handlerHash == null)
                + ", call side null=" + (callHash == null)
                + "; skipping entry to avoid silent misroute.");
        }
    }

    // ----------------------------------------------------------------
    // Cached `abort` function.
    //
    // The abort function is stateless — its body reads `val` out of the
    // argument record and throws AbortPerformException(val). No closure-
    // captured handler/fiber/etc, so one MezzeFunction can be shared
    // across all op-call dispatches forever. Saves ~1µs/op of per-call
    // allocation (FrameDescriptor + MezzeRootNode + CallTarget +
    // MezzeFunction). #88.
    // ----------------------------------------------------------------

    // Cached on the MezzeLanguage INSTANCE (see MezzeLanguage.fallThroughResumeFn):
    // a static handed one engine's root node to every engine.

    /**
     * Get the (cached) {@code abort} function for op handler bodies.
     * Calling {@code cont.abort {val = X}} terminates the surrounding perform
     * with X as its overall result, discarding body. Implemented by
     * throwing {@link AbortPerformException}, which the enclosing BDSL
     * {@code Handle} @Operation catches.
     */
    public static MezzeFunction makeAbortFunction() {
        Object cached = MezzeLanguage.get(null).abortFn;
        if (cached != null) return (MezzeFunction) cached;
        return buildAndCacheAbortFunction();
    }

    @TruffleBoundary
    private static synchronized MezzeFunction buildAndCacheAbortFunction() {
        MezzeLanguage language = MezzeLanguage.get(null);
        if (language.abortFn != null) return (MezzeFunction) language.abortFn;
        FrameDescriptor fd = FrameDescriptor.newBuilder().build();
        MezzeNode abortBody = new MezzeNode() {
            @Override
            public Object execute(VirtualFrame frame) {
                Object[] frameArgs = frame.getArguments();
                int recordIdx = frameArgs.length - 1;
                if (recordIdx < 0 || !(frameArgs[recordIdx] instanceof MezzeRecord rec)) {
                    throw new NativeTypeMismatchException(
                        "abort expects record argument {val = ...}");
                }
                Object val = rec.getField(ScopedEffectConstants.VAL_FIELD);
                // Abort is TAIL-POSITION-ONLY, so returning the sentinel here is
                // the same thing as the handler operation evaluating to it: the
                // value travels outward by ordinary return instead of unwinding
                // through a catch at every perform boundary.
                if (com.mezze.interpreter.nodes.continuation.AbortSignal.enabled()) {
                    return new com.mezze.interpreter.nodes.continuation.AbortSignal(val);
                }
                throw new AbortPerformException(val);
            }
        };
        RootCallTarget target = new MezzeRootNode(
            language,
            fd,
            abortBody,
            "effect-handler-abort",
            0,
            1,
            new int[0]
        ).getCallTarget();
        MezzeFunction fn = new MezzeFunction(target, ScopedEffectConstants.ABORT, new Object[0]);
        language.abortFn = fn;
        return fn;
    }

    // ----------------------------------------------------------------
    // Scope hooks
    //
    // Handlers may declare initialize_scope / finalize_scope fields whose
    // return value becomes a `scope` var read by op impls via ReadScopeNode.
    // Exposed via the *Public shims so the BDSL Handle @Operation can run
    // the same setup/teardown sequence.
    // ----------------------------------------------------------------

    @TruffleBoundary
    private static Object invokeInitializeScope(MezzeRecord handler, IndirectCallNode callNode) {
        Object fn = handler.getField(ScopedEffectConstants.INITIALIZE_SCOPE);
        if (!(fn instanceof MezzeFunction initFn)) {
            return null;
        }
        return invokeHookWithEmptyArg(initFn, callNode);
    }

    public static Object initializeScopePublic(MezzeRecord handler, IndirectCallNode callNode) {
        return invokeInitializeScope(handler, callNode);
    }
    public static void finalizeScopePublic(MezzeRecord handler, Object scope, IndirectCallNode callNode) {
        invokeFinalizeScope(handler, scope, callNode);
    }
    public static Object installScopePublic(MezzeNode dispatchNode, Object scope) {
        return installScope(dispatchNode, scope);
    }
    public static void restoreScopePublic(MezzeNode dispatchNode, Object prev) {
        restoreScope(dispatchNode, prev);
    }

    @TruffleBoundary
    private static void invokeFinalizeScope(
            MezzeRecord handler, Object scope, IndirectCallNode callNode) {
        Object fn = handler.getField(ScopedEffectConstants.FINALIZE_SCOPE);
        if (!(fn instanceof MezzeFunction finFn)) {
            return;
        }
        try {
            MezzeRecord arg = MezzeRecord.fromFields(
                new String[]{ScopedEffectConstants.SCOPE},
                new Object[]{scope == null ? MezzeRecord.empty() : scope}
            );
            invokeHookWithArg(finFn, arg, callNode);
        } catch (Throwable ignored) {
            // finalize_scope failures must not mask the perform's result.
        }
    }

    @TruffleBoundary
    private static Object invokeHookWithArg(
            MezzeFunction fn, MezzeRecord arg, IndirectCallNode callNode) {
        Object[] cv = fn.getClosureValues();
        Object[] args = new Object[cv.length + 1];
        System.arraycopy(cv, 0, args, 0, cv.length);
        args[cv.length] = arg;
        return callNode.call(fn.getCallTarget(), args);
    }

    @TruffleBoundary
    private static Object invokeHookWithEmptyArg(MezzeFunction fn, IndirectCallNode callNode) {
        return invokeHookWithArg(fn, MezzeRecord.empty(), callNode);
    }

    /**
     * Install {@code scope} as the current scope value on the per-thread
     * EffectState, returning whatever was there before so the caller can
     * restore it on exit.
     */
    @TruffleBoundary
    private static Object installScope(MezzeNode dispatchNode, Object scope) {
        return com.mezze.interpreter.nodes.continuation.HandlerChainRegistry.installScopeVar(scope);
    }

    /**
     * Restore the outer perform's scope (if any) after this perform's body
     * completes. Only called when this perform installed a scope.
     */
    @TruffleBoundary
    private static void restoreScope(MezzeNode dispatchNode, Object prev) {
        com.mezze.interpreter.nodes.continuation.HandlerChainRegistry.restoreScopeVar(
            prev != null ? prev : MezzeRecord.empty()
        );
    }
}
