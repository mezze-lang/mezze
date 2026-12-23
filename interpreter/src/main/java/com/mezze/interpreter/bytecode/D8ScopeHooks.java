package com.mezze.interpreter.bytecode;

import com.mezze.interpreter.values.MezzeFunction;
import com.mezze.interpreter.values.MezzeRecord;
import com.mezze.language.ast.ScopedEffectConstants;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.nodes.IndirectCallNode;
import com.oracle.truffle.api.nodes.Node;

/**
 * Path D8 scope-hook plumbing for BDSL Handle. Mirrors the same helpers
 * in {@link com.mezze.interpreter.nodes.builtin.EffectHandlerDriver} so
 * handlers with {@code initialize_scope} / {@code finalize_scope} (e.g.
 * {@code SeededRandom}, {@code STM}) work identically under BDSL.
 *
 * <p>All methods are {@link TruffleBoundary}-safe — scope hooks fire once
 * per Handle enter/exit, not in the hot per-op path.
 */
final class D8ScopeHooks {
    private D8ScopeHooks() {}

    // PER-INSTALL COSTS A SCOPED HANDLER PAID BY NAME (2026-12-22, JFR of bench/cases/stmcore k2 — one
    // `OptimisticSTM` install per `atomically`): the finalize argument `{ scope }` was built with
    // `MezzeRecord.fromFields`, a shape lookup in a ConcurrentHashMap keyed by a List of names (~100 of 1 400
    // samples), and push / pop found `initialize_scope` / `finalize_scope` by name in the handler's ~13-field
    // shape, a HashMap lookup each (~80). The shape is built once; each hook's index is remembered for the
    // last handler shape seen (one handler re-installed is the common case; another shape just re-resolves).
    private static final com.mezze.interpreter.values.MezzeRecord.Shape SCOPE_ARG_SHAPE =
        com.mezze.interpreter.values.ShapeCache.getOrCreateAllObjects(new String[]{ScopedEffectConstants.SCOPE});

    private record HookIndex(com.mezze.interpreter.values.MezzeRecord.Shape shape, int index) {}
    private static volatile HookIndex initIndex;
    private static volatile HookIndex finIndex;

    /** {@code rec}'s {@code initialize_scope} field, or null. */
    static Object initializeHook(MezzeRecord rec) {
        HookIndex h = initIndex;
        if (h == null || h.shape() != rec.getShape()) {
            h = new HookIndex(rec.getShape(), rec.getFieldIndex(ScopedEffectConstants.INITIALIZE_SCOPE));
            initIndex = h;
        }
        return h.index() < 0 ? null : rec.getField(h.index());
    }

    /** {@code rec}'s {@code finalize_scope} field, or null. */
    static Object finalizeHook(MezzeRecord rec) {
        HookIndex h = finIndex;
        if (h == null || h.shape() != rec.getShape()) {
            h = new HookIndex(rec.getShape(), rec.getFieldIndex(ScopedEffectConstants.FINALIZE_SCOPE));
            finIndex = h;
        }
        return h.index() < 0 ? null : rec.getField(h.index());
    }

    @TruffleBoundary
    static Object invokeInitializeScope(MezzeFunction initFn) {
        Object[] cv = initFn.getClosureValues();
        Object[] args = new Object[cv.length + 1];
        System.arraycopy(cv, 0, args, 0, cv.length);
        args[cv.length] = MezzeRecord.empty();
        return IndirectCallNode.getUncached().call(initFn.getCallTarget(), args);
    }

    @TruffleBoundary
    static void invokeFinalizeScope(MezzeFunction finFn, Object scope) {
        Object[] cv = finFn.getClosureValues();
        Object[] args = new Object[cv.length + 1];
        System.arraycopy(cv, 0, args, 0, cv.length);
        args[cv.length] = MezzeRecord.ofShape(SCOPE_ARG_SHAPE,
            new Object[]{scope == null ? MezzeRecord.empty() : scope});
        try {
            IndirectCallNode.getUncached().call(finFn.getCallTarget(), args);
        } catch (Throwable ignored) {
            // finalize_scope failures must not mask the perform's result.
        }
    }

    @TruffleBoundary
    static Object installScope(Node dispatchNode, Object scope) {
        return com.mezze.interpreter.nodes.continuation.HandlerChainRegistry.installScopeVar(scope);
    }

    @TruffleBoundary
    static void restoreScope(Node dispatchNode, Object prev) {
        com.mezze.interpreter.nodes.continuation.HandlerChainRegistry.restoreScopeVar(
            prev != null ? prev : MezzeRecord.empty()
        );
    }
}
